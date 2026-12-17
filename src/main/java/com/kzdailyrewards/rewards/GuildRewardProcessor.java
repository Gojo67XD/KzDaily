package com.kzdailyrewards.rewards;

import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Evaluates and dispatches daily guild activity goals, guild streaks, and one-time size milestones.
 * All guild tracking is keyed strictly by BMCGuilds' unique guild_id.
 */
public final class GuildRewardProcessor {

    private static final long FETCH_TIMEOUT_MILLIS = 10_000L;

    private final JavaPlugin plugin;
    private final PlayerSessionTracker tracker;
    private final DailyRewardsStore store;
    private final RewardService rewardService;
    private final BMCGuildsHook guildsHook;
    private final DiscordWebhookClient discordWebhook;
    private final Supplier<RewardConfig> rewardConfigSupplier;
    private final Supplier<GuildRewardConfig> guildConfigSupplier;
    private final BooleanSupplier runningCheck;

    public GuildRewardProcessor(
            JavaPlugin plugin,
            PlayerSessionTracker tracker,
            DailyRewardsStore store,
            RewardService rewardService,
            BMCGuildsHook guildsHook,
            DiscordWebhookClient discordWebhook,
            Supplier<RewardConfig> rewardConfigSupplier,
            Supplier<GuildRewardConfig> guildConfigSupplier,
            BooleanSupplier runningCheck
    ) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.store = store;
        this.rewardService = rewardService;
        this.guildsHook = guildsHook;
        this.discordWebhook = discordWebhook;
        this.rewardConfigSupplier = rewardConfigSupplier;
        this.guildConfigSupplier = guildConfigSupplier;
        this.runningCheck = runningCheck;
    }

    public void processDate(LocalDate date) {
        GuildRewardConfig guildConfig = guildConfigSupplier.get();
        if (guildConfig == null || !guildConfig.isEnabled() || guildsHook == null || !guildsHook.isAvailable()) {
            return;
        }

        List<BMCGuildsHook.GuildSnapshot> guilds;
        try {
            guilds = guildsHook.fetchAllActiveOrReviewGuilds().get(FETCH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return;
        } catch (ExecutionException | TimeoutException exception) {
            plugin.getLogger().log(Level.WARNING, "Timed out or failed fetching guilds for rollover date " + date, exception);
            return;
        }

        long requiredSeconds = tracker.getRequiredDailySeconds();
        Instant dateEnd = date.plusDays(1).atStartOfDay(tracker.getZoneId()).toInstant();
        GuildMultiplierSettings multSettings = guildConfig.resolveMultipliers(rewardConfigSupplier.get());

        for (BMCGuildsHook.GuildSnapshot guild : guilds) {
            if (!runningCheck.getAsBoolean()) {
                return;
            }
            if (!guild.isEligible(guildConfig.isRequireActiveStatus(), guildConfig.isRequireTaxNotDue())) {
                continue;
            }

            GuildRecord record = store.getOrCreateGuild(guild.guildId(), guild.name());
            if (store.isSyncOnJoinQuit()) {
                store.reloadGuild(guild.guildId());
                record = store.getOrCreateGuild(guild.guildId(), guild.name());
            }
            LocalDate lastProcessed = record.getLastProcessedDate();
            if (lastProcessed != null && !date.isAfter(lastProcessed)) {
                continue;
            }
            if (!store.tryClaimLock("guild_rollover:" + guild.guildId() + ":" + date)) {
                store.reloadGuild(guild.guildId());
                continue;
            }

            List<GuildMember> eligibleMembers = new ArrayList<>();
            List<GuildMember> qualifiedMembers = new ArrayList<>();
            for (GuildMember member : guild.members()) {
                if (guildConfig.isKnownPlayersOnly() && !isKnownServerPlayer(member.uuid())) {
                    continue;
                }
                if (!BMCGuildsHook.meetsMembershipAge(member.joinedAt(), guildConfig.getMinMembershipHours(), dateEnd)) {
                    continue;
                }
                eligibleMembers.add(member);
                if (tracker.getSeconds(member.uuid(), date) >= requiredSeconds) {
                    qualifiedMembers.add(member);
                }
            }

            int goal = guildConfig.computeEffectiveDailyGoal(guild.memberCount());
            boolean meetsMinSize = guild.memberCount() >= guildConfig.getMinGuildSize();
            boolean goalMet = guildConfig.isDailyGoalEnabled()
                    && meetsMinSize
                    && qualifiedMembers.size() >= goal;

            int newStreak;
            synchronized (record) {
                record.setName(guild.name());
                record.setLastQualifiedMembers(qualifiedMembers.size());
                if (goalMet) {
                    record.incrementTotalQualifiedDays();
                    newStreak = record.getCurrentStreak() + 1;
                    record.setCurrentStreak(newStreak);
                    record.setLastQualifiedDate(date);
                    if (newStreak > record.getLongestStreak()) {
                        record.setLongestStreak(newStreak);
                    }
                } else {
                    newStreak = 0;
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }
                record.setLastProcessedDate(date);
            }

            if (!goalMet) {
                continue;
            }

            plugin.getLogger().info(
                    "Guild #" + guild.guildId() + " (" + guild.name() + ") completed daily goal on "
                            + date + " (" + qualifiedMembers.size() + "/" + goal + "). Streak: " + newStreak
            );

            GuildRewardConfig.GuildRewardEntry dailyEntry = guildConfig.getDailyGoalReward();
            String dailyLockKey = "guild_daily:" + guild.guildId() + ":" + date;
            if (dailyEntry != null
                    && (!dailyEntry.commands().isEmpty() || !dailyEntry.globalCommands().isEmpty()
                            || !dailyEntry.items().isEmpty() || dailyEntry.money() > 0.0)
                    && store.tryClaimLock(dailyLockKey)) {
                dispatchGuildReward(
                        "guild-daily",
                        guild,
                        record,
                        dailyLockKey,
                        newStreak,
                        qualifiedMembers.size(),
                        goal,
                        dailyEntry,
                        eligibleMembers,
                        qualifiedMembers,
                        guildConfig.getRecipientMode(),
                        multSettings
                );
            }

            GuildRewardConfig.GuildRewardEntry streakEntry = guildConfig.getGuildStreakRewards().get(newStreak);
            String streakLockKey = "guild_streak:" + guild.guildId() + ":" + date + ":d" + newStreak;
            if (streakEntry != null
                    && !record.hasClaimedStreakMilestone(newStreak)
                    && store.tryClaimLock(streakLockKey)) {
                record.markStreakMilestoneClaimed(newStreak);
                store.saveGuildNow(guild.guildId());
                dispatchGuildReward(
                        "guild-streak",
                        guild,
                        record,
                        streakLockKey,
                        newStreak,
                        qualifiedMembers.size(),
                        goal,
                        streakEntry,
                        eligibleMembers,
                        qualifiedMembers,
                        guildConfig.getRecipientMode(),
                        multSettings
                );
            }

            if (guildConfig.isResetAfterCycle() && newStreak >= guildConfig.getCycleDays()) {
                synchronized (record) {
                    record.incrementCompletedStreakCycles();
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }
            }
            store.saveGuildNow(guild.guildId());
        }
    }

    public int checkSizeMilestones() {
        GuildRewardConfig guildConfig = guildConfigSupplier.get();
        if (guildConfig == null
                || !guildConfig.isEnabled()
                || !guildConfig.isSizeMilestonesEnabled()
                || guildConfig.getSizeMilestones().isEmpty()
                || guildsHook == null
                || !guildsHook.isAvailable()) {
            return 0;
        }

        List<BMCGuildsHook.GuildSnapshot> guilds;
        try {
            guilds = guildsHook.fetchAllActiveOrReviewGuilds().get(FETCH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (ExecutionException | TimeoutException exception) {
            plugin.getLogger().log(Level.WARNING, "Failed fetching guilds for size milestones.", exception);
            return 0;
        }

        if (!store.tryAcquireLease("guild_size_scan", 30_000L)) {
            return 0;
        }

        GuildMultiplierSettings multSettings = guildConfig.resolveMultipliers(rewardConfigSupplier.get());
        Instant now = Instant.now();
        int unlockedCount = 0;

        try {
            for (BMCGuildsHook.GuildSnapshot guild : guilds) {
                if (!runningCheck.getAsBoolean()) {
                    break;
                }
                if (!guild.isEligible(guildConfig.isRequireActiveStatus(), guildConfig.isRequireTaxNotDue())) {
                    continue;
                }

                GuildRecord record = store.getOrCreateGuild(guild.guildId(), guild.name());
                if (store.isSyncOnJoinQuit()) {
                    store.reloadGuild(guild.guildId());
                    record = store.getOrCreateGuild(guild.guildId(), guild.name());
                }
                record.setName(guild.name());

                List<GuildRewardConfig.GuildRewardEntry> newlyUnlocked = new ArrayList<>();
                synchronized (record) {
                    for (GuildRewardConfig.GuildRewardEntry tier : guildConfig.getSizeMilestones().values()) {
                        if (guild.memberCount() >= tier.milestone()
                                && !record.hasClaimedSizeMilestone(tier.milestone())) {
                            record.markSizeMilestoneClaimed(tier.milestone());
                            newlyUnlocked.add(tier);
                        }
                    }
                }

                if (newlyUnlocked.isEmpty()) {
                    continue;
                }

                if (!store.saveGuildNow(guild.guildId())) {
                    plugin.getLogger().severe(
                            "Failed saving guild size milestone claim for guild #" + guild.guildId() + "; aborting dispatch."
                    );
                    continue;
                }

                List<GuildMember> eligibleMembers = new ArrayList<>();
                for (GuildMember m : guild.members()) {
                    if (guildConfig.isKnownPlayersOnly() && !isKnownServerPlayer(m.uuid())) {
                        continue;
                    }
                    if (BMCGuildsHook.meetsMembershipAge(m.joinedAt(), guildConfig.getMinMembershipHours(), now)) {
                        eligibleMembers.add(m);
                    }
                }

                List<GuildRewardConfig.GuildRewardEntry> tiersToDispatch =
                        (guildConfig.isOnlyHighestTierPerCheck() && newlyUnlocked.size() > 1)
                                ? List.of(newlyUnlocked.get(newlyUnlocked.size() - 1))
                                : newlyUnlocked;

                int streak = record.getCurrentStreak();
                int goal = guildConfig.computeEffectiveDailyGoal(guild.memberCount());
                for (GuildRewardConfig.GuildRewardEntry tier : tiersToDispatch) {
                    String sizeLockKey = "guild_size:" + guild.guildId() + ":m" + tier.milestone();
                    if (!store.tryClaimLock(sizeLockKey)) {
                        continue;
                    }
                    unlockedCount++;
                    dispatchGuildReward(
                            "guild-size",
                            guild,
                            record,
                            sizeLockKey,
                            streak,
                            record.getLastQualifiedMembers(),
                            goal,
                            tier,
                            eligibleMembers,
                            eligibleMembers,
                            guildConfig.getRecipientMode(),
                            multSettings
                    );
                    plugin.getLogger().info(
                            "Guild #" + guild.guildId() + " (" + guild.name()
                                    + ") unlocked size milestone " + tier.milestone() + " members."
                    );
                }
            }
        } finally {
            store.releaseLease("guild_size_scan");
        }

        return unlockedCount;
    }

    public int countTodayQualifiedMembers(BMCGuildsHook.GuildSnapshot guild) {
        if (guild == null) {
            return 0;
        }
        GuildRewardConfig guildConfig = guildConfigSupplier.get();
        int minHours = guildConfig == null ? 0 : guildConfig.getMinMembershipHours();
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(tracker.getZoneId());
        long required = tracker.getRequiredDailySeconds();

        int count = 0;
        for (GuildMember member : guild.members()) {
            if (!BMCGuildsHook.meetsMembershipAge(member.joinedAt(), minHours, now)) {
                continue;
            }
            if (tracker.getSeconds(member.uuid(), today) >= required) {
                count++;
            }
        }
        return count;
    }

    private void dispatchGuildReward(
            String webhookEventKey,
            BMCGuildsHook.GuildSnapshot guild,
            GuildRecord record,
            String claimPrefix,
            int guildStreak,
            int qualifiedMembersCount,
            int goalCount,
            GuildRewardConfig.GuildRewardEntry entry,
            List<GuildMember> eligibleMembers,
            List<GuildMember> qualifiedMembers,
            GuildRewardConfig.RecipientMode mode,
            GuildMultiplierSettings multSettings
    ) {
        String leaderName = resolvePlayerName(guild.ownerUuid());
        String leaderUuidStr = guild.ownerUuid() == null ? "" : guild.ownerUuid().toString();

        GuildMultiplierSettings.MultiplierBreakdown guildBaseline = new GuildMultiplierSettings.MultiplierBreakdown(
                guild.guildId(),
                guild.name(),
                guild.status().name(),
                "OWNER",
                guild.memberCount(),
                guild.onlineMemberCount(),
                1.0,
                1.0,
                0.0,
                0.0
        );

        GuildMultiplierSettings.TemplateVars globalVars = text -> text
                .replace("{player}", leaderName)
                .replace("{uuid}", leaderUuidStr)
                .replace("{leader}", leaderName)
                .replace("{leader_uuid}", leaderUuidStr)
                .replace("{guild_streak}", Integer.toString(guildStreak))
                .replace("{guild_qualified}", Integer.toString(qualifiedMembersCount))
                .replace("{guild_goal}", Integer.toString(goalCount))
                .replace("{milestone}", Integer.toString(entry.milestone()))
                .replace("{reward}", entry.name());

        for (String cmd : entry.globalCommands()) {
            String rendered = GuildMultiplierSettings.applyVars(cmd, globalVars, guildBaseline, 0);
            AtomicBoolean started = new AtomicBoolean(false);
            rewardService.dispatchConsoleCommand(rendered, started);
        }

        List<GuildMember> recipients = switch (mode) {
            case QUALIFIED_ONLY -> qualifiedMembers;
            case ONLINE_ONLY -> eligibleMembers.stream()
                    .filter(m -> {
                        Player p = plugin.getServer().getPlayer(m.uuid());
                        return p != null && p.isOnline();
                    })
                    .toList();
            case ALL_ELIGIBLE -> eligibleMembers;
        };

        boolean broadcasted = false;
        for (GuildMember member : recipients) {
            if (!runningCheck.getAsBoolean()) {
                return;
            }
            String memberName = resolvePlayerName(member.uuid());
            BMCGuildsHook.PlayerGuildSnapshot pgSnap =
                    new BMCGuildsHook.PlayerGuildSnapshot(guild, member.role(), member.joinedAt());
            GuildMultiplierSettings.MultiplierBreakdown breakdown =
                    multSettings == null ? guildBaseline : multSettings.evaluate(pgSnap);

            GuildMultiplierSettings.TemplateVars memberVars = text -> text
                    .replace("{player}", memberName)
                    .replace("{uuid}", member.uuid().toString())
                    .replace("{leader}", leaderName)
                    .replace("{leader_uuid}", leaderUuidStr)
                    .replace("{guild_streak}", Integer.toString(guildStreak))
                    .replace("{guild_qualified}", Integer.toString(qualifiedMembersCount))
                    .replace("{guild_goal}", Integer.toString(goalCount))
                    .replace("{milestone}", Integer.toString(entry.milestone()))
                    .replace("{reward}", entry.name());

            boolean ok = rewardService.deliverOrQueueGuildMemberReward(
                    member.uuid(),
                    memberName,
                    claimPrefix + ":" + member.uuid(),
                    entry.milestone(),
                    entry.name(),
                    entry.commands(),
                    entry.bonusCommands(),
                    entry.items(),
                    entry.money(),
                    entry.message(),
                    "",
                    entry.requireOnline(),
                    entry.countAsSeasonalKey(),
                    entry.applyGuildMultiplier(),
                    entry.bonusChanceMultiplier(),
                    multSettings,
                    breakdown,
                    memberVars
            );

            if (ok && !broadcasted && !entry.broadcast().isBlank()) {
                rewardService.broadcastMessage(GuildMultiplierSettings.applyVars(entry.broadcast(), memberVars, breakdown, 0));
                broadcasted = true;
            }
        }

        if (!broadcasted && !entry.broadcast().isBlank()) {
            rewardService.broadcastMessage(GuildMultiplierSettings.applyVars(entry.broadcast(), globalVars, guildBaseline, 0));
        }

        record.incrementRewardsGranted();
        store.saveAsync();

        if (discordWebhook != null && webhookEventKey != null) {
            discordWebhook.sendEvent(webhookEventKey, Map.of(
                    "guild_id", Long.toString(guild.guildId()),
                    "guild_name", guild.name(),
                    "guild_size", Integer.toString(guild.memberCount()),
                    "guild_streak", Integer.toString(guildStreak),
                    "guild_qualified", Integer.toString(qualifiedMembersCount),
                    "guild_goal", Integer.toString(goalCount),
                    "milestone", Integer.toString(entry.milestone()),
                    "reward", entry.name(),
                    "leader", leaderName
            ));
        }
    }

    private boolean isKnownServerPlayer(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        Player online = plugin.getServer().getPlayer(uuid);
        if (online != null) {
            return true;
        }
        if (store.get(uuid) != null) {
            return true;
        }
        return plugin.getServer().getOfflinePlayer(uuid).hasPlayedBefore();
    }

    private String resolvePlayerName(UUID uuid) {
        if (uuid == null) {
            return "Unknown";
        }
        Player online = plugin.getServer().getPlayer(uuid);
        if (online != null) {
            return online.getName();
        }
        String stored = store.getLastKnownName(uuid);
        if (stored != null && !stored.isBlank()) {
            return stored;
        }
        PlayerRecord pr = store.get(uuid);
        if (pr != null && !pr.getName().isBlank()) {
            return pr.getName();
        }
        OfflinePlayer offline = plugin.getServer().getOfflinePlayer(uuid);
        if (offline.getName() != null && !offline.getName().isBlank()) {
            return offline.getName();
        }
        return uuid.toString();
    }
}
