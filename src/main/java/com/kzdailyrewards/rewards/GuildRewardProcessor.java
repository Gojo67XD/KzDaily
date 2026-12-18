package com.kzdailyrewards.rewards;

import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.RecipientDeliveryStatus;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.LeaseResult;
import com.kzdailyrewards.storage.QueueResult;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Evaluates and dispatches daily guild activity goals, guild streaks, and one-time size milestones
 * using recoverable fenced rollover leases and per-recipient / global-action distribution ledgers.
 */
public final class GuildRewardProcessor {

    private static final long FETCH_TIMEOUT_MILLIS = 10_000L;
    private static final long ROLLOVER_LEASE_TTL_MILLIS = 120_000L;

    private final Plugin plugin;
    private final PlayerSessionTracker tracker;
    private final DailyRewardsStore store;
    private final RewardService rewardService;
    private final BMCGuildsHook guildsHook;
    private final DiscordWebhookClient discordWebhook;
    private final Supplier<RewardConfig> rewardConfigSupplier;
    private final Supplier<GuildRewardConfig> guildConfigSupplier;
    private final BooleanSupplier runningCheck;

    public GuildRewardProcessor(
            Plugin plugin,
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

        for (BMCGuildsHook.GuildSnapshot guild : guilds) {
            if (!runningCheck.getAsBoolean()) {
                return;
            }
            if (!guild.isEligible(guildConfig.isRequireActiveStatus(), guildConfig.isRequireTaxNotDue())) {
                continue;
            }
            processGuildRollover(guild, date, guildConfig);
        }
    }

    /**
     * Executes recoverable, lease-fenced rollover evaluation for a single guild and date.
     */
    public boolean processGuildRollover(BMCGuildsHook.GuildSnapshot guild, LocalDate date, GuildRewardConfig guildConfig) {
        if (guild == null || date == null || guildConfig == null || !guildConfig.isEnabled()) {
            return false;
        }

        String leaseKey = "guild_rollover:" + guild.guildId() + ":" + date;
        LeaseResult lease = store.tryAcquireLeaseResult(leaseKey, ROLLOVER_LEASE_TTL_MILLIS);
        if (!lease.acquired()) {
            store.reloadGuild(guild.guildId());
            return false;
        }

        boolean completedCleanly = false;
        try {
            store.reloadGuild(guild.guildId());
            GuildRecord record = store.getOrCreateGuild(guild.guildId(), guild.name());
            LocalDate lastProcessed = record.getLastProcessedDate();

            if (lastProcessed != null && !date.isAfter(lastProcessed)) {
                // Crash recovery path: rollover date already saved; resume any incomplete distributions for this date!
                List<GuildDistribution> existing = store.findGuildDistributions(guild.guildId(), null);
                for (GuildDistribution dist : existing) {
                    if (date.equals(dist.rewardDate()) && !dist.status().isTerminal()) {
                        processDistribution(dist, record);
                    }
                }
                store.completeLease(lease);
                completedCleanly = true;
                return true;
            }

            long requiredSeconds = tracker.getRequiredDailySeconds();
            Instant dateEnd = date.plusDays(1).atStartOfDay(tracker.getZoneId()).toInstant();
            GuildMultiplierSettings multSettings = guildConfig.resolveMultipliers(rewardConfigSupplier.get());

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

            // Always persist guild state immediately with fencing protection (even on failed goal)!
            if (!store.saveGuildWithFencing(guild.guildId(), lease)) {
                plugin.getLogger().warning(
                        "Aborted guild rollover write due to stale lease fencing token guild_id=" + guild.guildId()
                                + " date=" + date + " server_id=" + store.getServerId()
                );
                return false;
            }

            if (!goalMet) {
                plugin.getLogger().info(
                        "Guild rollover completed (goal not met) guild_id=" + guild.guildId()
                                + " date=" + date
                                + " qualified=" + qualifiedMembers.size() + "/" + goal
                                + " server_id=" + store.getServerId()
                );
                store.completeLease(lease);
                completedCleanly = true;
                return true;
            }

            plugin.getLogger().info(
                    "Guild #" + guild.guildId() + " (" + guild.name() + ") completed daily goal on "
                            + date + " (" + qualifiedMembers.size() + "/" + goal + "). Streak: " + newStreak
            );

            GuildRewardConfig.GuildRewardEntry dailyEntry = guildConfig.getDailyGoalReward();
            if (dailyEntry != null && hasAnyRewardPayload(dailyEntry)) {
                String distId = "guild_daily:" + guild.guildId() + ":" + date;
                GuildDistribution dailyDist = buildOrLoadDistribution(
                        distId, "guild-daily", guild, date, newStreak, qualifiedMembers.size(),
                        goal, dailyEntry, eligibleMembers, qualifiedMembers,
                        guildConfig.getRecipientMode(), multSettings
                );
                if (dailyDist != null) {
                    processDistribution(dailyDist, record);
                }
            }

            GuildRewardConfig.GuildRewardEntry streakEntry = guildConfig.getGuildStreakRewards().get(newStreak);
            if (streakEntry != null && !record.hasClaimedStreakMilestone(newStreak)) {
                record.markStreakMilestoneClaimed(newStreak);
                if (!store.saveGuildWithFencing(guild.guildId(), lease)) {
                    plugin.getLogger().warning(
                            "Lost lease fencing token before guild streak distribution guild_id=" + guild.guildId()
                                    + " date=" + date
                    );
                    return false;
                }
                if (hasAnyRewardPayload(streakEntry)) {
                    String distId = "guild_streak:" + guild.guildId() + ":" + date + ":d" + newStreak;
                    GuildDistribution streakDist = buildOrLoadDistribution(
                            distId, "guild-streak", guild, date, newStreak, qualifiedMembers.size(),
                            goal, streakEntry, eligibleMembers, qualifiedMembers,
                            guildConfig.getRecipientMode(), multSettings
                    );
                    if (streakDist != null) {
                        processDistribution(streakDist, record);
                    }
                }
            }

            if (guildConfig.isResetAfterCycle() && newStreak >= guildConfig.getCycleDays()) {
                synchronized (record) {
                    record.incrementCompletedStreakCycles();
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }
                store.saveGuildWithFencing(guild.guildId(), lease);
            }

            store.completeLease(lease);
            completedCleanly = true;
            plugin.getLogger().info(
                    "Rollover completed guild_id=" + guild.guildId()
                            + " date=" + date + " server_id=" + store.getServerId()
            );
            return true;
        } finally {
            if (!completedCleanly) {
                store.releaseLease(lease);
            }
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

        LeaseResult scanLease = store.tryAcquireLeaseResult("guild_size_scan", 30_000L);
        if (!scanLease.acquired()) {
            return 0;
        }

        GuildMultiplierSettings multSettings = guildConfig.resolveMultipliers(rewardConfigSupplier.get());
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(tracker.getZoneId());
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
                            "Failed saving guild size milestone claim for guild_id=" + guild.guildId() + "; aborting dispatch."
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
                    String sizeDistId = "guild_size:" + guild.guildId() + ":m" + tier.milestone();
                    unlockedCount++;
                    GuildDistribution sizeDist = buildOrLoadDistribution(
                            sizeDistId, "guild-size", guild, today, streak, record.getLastQualifiedMembers(),
                            goal, tier, eligibleMembers, eligibleMembers, guildConfig.getRecipientMode(), multSettings
                    );
                    if (sizeDist != null) {
                        processDistribution(sizeDist, record);
                    }
                    plugin.getLogger().info(
                            "Guild #" + guild.guildId() + " (" + guild.name()
                                    + ") unlocked size milestone " + tier.milestone() + " members."
                    );
                }
            }
        } finally {
            store.releaseLease(scanLease);
        }

        return unlockedCount;
    }

    /**
     * Resumes any incomplete guild distributions after crash/restart or temporary recipient/global failure.
     */
    public int resumeIncompleteDistributions() {
        if (!runningCheck.getAsBoolean()) {
            return 0;
        }
        List<GuildDistribution> incomplete = store.findIncompleteGuildDistributions(15);
        int completedCount = 0;
        for (GuildDistribution dist : incomplete) {
            if (!runningCheck.getAsBoolean()) {
                break;
            }
            LeaseResult distLease = store.tryAcquireLeaseResult("guild_dist:" + dist.distributionId(), 60_000L);
            if (!distLease.acquired()) {
                continue;
            }
            boolean finished = false;
            try {
                Optional<GuildDistribution> freshOpt = store.loadGuildDistribution(dist.distributionId());
                if (freshOpt.isEmpty() || freshOpt.get().status().isTerminal()) {
                    store.completeLease(distLease);
                    finished = true;
                    continue;
                }
                GuildRecord gRecord = store.reloadGuild(dist.guildId());
                if (gRecord == null) {
                    gRecord = store.getOrCreateGuild(dist.guildId(), dist.guildName());
                }
                if (processDistribution(freshOpt.get(), gRecord)) {
                    completedCount++;
                    store.completeLease(distLease);
                    finished = true;
                }
            } finally {
                if (!finished) {
                    store.releaseLease(distLease);
                }
            }
        }
        return completedCount;
    }

    /**
     * Creates a stable snapshotted distribution ledger once (or reloads the existing snapshot on retry).
     */
    public GuildDistribution buildOrLoadDistribution(
            String distributionId,
            String webhookEventKey,
            BMCGuildsHook.GuildSnapshot guild,
            LocalDate rewardDate,
            int guildStreak,
            int qualifiedMembersCount,
            int goalCount,
            GuildRewardConfig.GuildRewardEntry entry,
            List<GuildMember> eligibleMembers,
            List<GuildMember> qualifiedMembers,
            GuildRewardConfig.RecipientMode mode,
            GuildMultiplierSettings multSettings
    ) {
        Optional<GuildDistribution> existing = store.loadGuildDistribution(distributionId);
        if (existing.isPresent()) {
            return existing.get();
        }

        String leaderName = resolvePlayerName(guild.ownerUuid());
        String leaderUuidStr = guild.ownerUuid() == null ? "" : guild.ownerUuid().toString();
        long now = System.currentTimeMillis();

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

        List<GuildGlobalAction> globalActions = new ArrayList<>(entry.globalCommands().size());
        for (int i = 0; i < entry.globalCommands().size(); i++) {
            String cmd = entry.globalCommands().get(i);
            String rendered = GuildMultiplierSettings.applyVars(cmd, globalVars, guildBaseline, 0);
            globalActions.add(GuildGlobalAction.create(distributionId, i, rendered));
        }

        List<GuildMember> snapshotTargets = switch (mode) {
            case QUALIFIED_ONLY -> qualifiedMembers;
            case ONLINE_ONLY -> eligibleMembers.stream()
                    .filter(m -> {
                        Player p = plugin.getServer().getPlayer(m.uuid());
                        return p != null && p.isOnline();
                    })
                    .toList();
            case ALL_ELIGIBLE -> eligibleMembers;
        };

        List<GuildRecipientDelivery> recipients = new ArrayList<>(snapshotTargets.size());
        for (GuildMember member : snapshotTargets) {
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

            RewardService.RenderedGuildReward rendered = rewardService.renderGuildMemberReward(
                    member.uuid(),
                    memberName,
                    entry.commands(),
                    entry.bonusCommands(),
                    entry.items(),
                    entry.money(),
                    entry.message(),
                    "",
                    entry.requireOnline(),
                    entry.applyGuildMultiplier(),
                    entry.bonusChanceMultiplier(),
                    multSettings,
                    breakdown,
                    memberVars
            );

            String recipientId = distributionId + ":" + member.uuid();
            RecipientDeliveryStatus initialStatus = rendered.actions().isEmpty()
                    ? RecipientDeliveryStatus.SKIPPED
                    : RecipientDeliveryStatus.PENDING;

            recipients.add(new GuildRecipientDelivery(
                    recipientId,
                    distributionId,
                    member.uuid(),
                    rendered.safeName(),
                    member.role().name(),
                    initialStatus,
                    recipientId,
                    rendered.actions(),
                    rendered.combinedMessage(),
                    rendered.mustQueueOnline(),
                    entry.countAsSeasonalKey(),
                    rendered.bonusNotice(),
                    0,
                    "",
                    now,
                    initialStatus == RecipientDeliveryStatus.SKIPPED ? now : 0L
            ));
        }

        String renderedBroadcast = entry.broadcast().isBlank()
                ? ""
                : GuildMultiplierSettings.applyVars(entry.broadcast(), globalVars, guildBaseline, 0);

        GuildDistribution dist = new GuildDistribution(
                distributionId,
                guild.guildId(),
                guild.name(),
                webhookEventKey + ":" + entry.milestone(),
                entry.name(),
                rewardDate,
                entry.milestone(),
                guildStreak,
                guild.memberCount(),
                qualifiedMembersCount,
                goalCount,
                leaderName,
                renderedBroadcast,
                webhookEventKey,
                now,
                now,
                DistributionStatus.PENDING,
                recipients.size(),
                0,
                0,
                recipients.size(),
                globalActions.isEmpty() ? ActionStatus.COMPLETED : ActionStatus.PENDING,
                false,
                false,
                false,
                "",
                0L,
                recipients,
                globalActions
        );

        QueueResult qr = store.createGuildDistribution(dist);
        if (qr.isError()) {
            plugin.getLogger().severe(
                    "Failed persisting guild distribution distribution_id=" + distributionId
                            + " guild_id=" + guild.guildId()
                            + " error=" + qr.errorMessage()
            );
            return null;
        }
        return store.loadGuildDistribution(distributionId).orElse(dist);
    }

    /**
     * Executes unfinished global commands and unfinished recipients of a persistent GuildDistribution,
     * recalculates accurate DB-backed outcomes, and updates guild rewardsGranted ONLY on full completion.
     */
    public boolean processDistribution(GuildDistribution distribution, GuildRecord record) {
        if (distribution == null) {
            return false;
        }

        StringBuilder errorSummary = new StringBuilder();
        long now = System.currentTimeMillis();

        // 1. Execute global commands independently; never skip or duplicate completed global commands.
        for (GuildGlobalAction ga : distribution.globalActions()) {
            if (!runningCheck.getAsBoolean()) {
                break;
            }
            if (ga.status() == ActionStatus.COMPLETED) {
                continue;
            }
            boolean ok;
            String err = "";
            try {
                RewardService.ActionExecutionResult res = rewardService.executeGlobalConsoleAction(ga.command());
                ok = res.status() == RewardService.ActionOutcomeStatus.SUCCESS;
                if (!ok) {
                    err = res.error() == null || res.error().isBlank()
                            ? ("Global command returned false: " + ga.command())
                            : res.error();
                }
            } catch (RuntimeException ex) {
                ok = false;
                err = "Global command exception: " + ex.getMessage();
            }

            long attemptAt = System.currentTimeMillis();
            GuildGlobalAction updatedGa = new GuildGlobalAction(
                    ga.actionId(),
                    ga.distributionId(),
                    ga.actionIndex(),
                    ga.command(),
                    ok ? ActionStatus.COMPLETED : ActionStatus.RETRY_PENDING,
                    ga.attemptCount() + 1,
                    attemptAt,
                    ok ? attemptAt : 0L,
                    err
            );
            store.updateGuildGlobalAction(updatedGa);
            if (!ok) {
                if (!errorSummary.isEmpty()) errorSummary.append("; ");
                errorSummary.append(err);
                plugin.getLogger().warning(
                        "Guild global action failed distribution_id=" + distribution.distributionId()
                                + " action_id=" + ga.actionId()
                                + " guild_id=" + distribution.guildId()
                                + " error=" + err
                );
            }
        }

        // 2. Dispatch each pending/failed recipient independently; never repeat COMPLETED or SKIPPED recipients.
        boolean anySucceeded = false;
        for (GuildRecipientDelivery recipient : distribution.recipients()) {
            if (!runningCheck.getAsBoolean()) {
                break;
            }
            if (recipient.status() == RecipientDeliveryStatus.COMPLETED
                    || recipient.status() == RecipientDeliveryStatus.SKIPPED) {
                anySucceeded = true;
                continue;
            }

            RewardService.DeliveryOutcome outcome = rewardService.enqueueAndDeliverTracked(
                    recipient.deliveryId(),
                    recipient.playerUuid(),
                    recipient.playerName(),
                    "guild",
                    distribution.milestone(),
                    distribution.rewardId(),
                    distribution.rewardName(),
                    recipient.actions(),
                    recipient.message(),
                    "",
                    recipient.requireOnline(),
                    recipient.countAsSeasonalKey()
            );

            long attemptNow = System.currentTimeMillis();
            RecipientDeliveryStatus nextRecipientStatus;
            String recError = "";
            switch (outcome) {
                case COMPLETED, ALREADY_COMPLETED, PAUSED_OFFLINE -> {
                    nextRecipientStatus = RecipientDeliveryStatus.COMPLETED;
                    anySucceeded = true;
                }
                case RETRY_SCHEDULED, NOT_CLAIMED -> {
                    nextRecipientStatus = RecipientDeliveryStatus.RETRY_PENDING;
                    recError = "Delivery outcome: " + outcome;
                }
                case FAILED_PERMANENT, STORAGE_ERROR -> {
                    nextRecipientStatus = RecipientDeliveryStatus.FAILED;
                    recError = "Delivery failed: " + outcome;
                    if (!errorSummary.isEmpty()) errorSummary.append("; ");
                    errorSummary.append(recipient.playerName()).append(": ").append(recError);
                }
                default -> {
                    nextRecipientStatus = RecipientDeliveryStatus.FAILED;
                    recError = "Unexpected outcome: " + outcome;
                }
            }

            GuildRecipientDelivery updatedRecipient = new GuildRecipientDelivery(
                    recipient.recipientId(),
                    recipient.distributionId(),
                    recipient.playerUuid(),
                    recipient.playerName(),
                    recipient.roleName(),
                    nextRecipientStatus,
                    recipient.deliveryId(),
                    recipient.actions(),
                    recipient.message(),
                    recipient.requireOnline(),
                    recipient.countAsSeasonalKey(),
                    recipient.bonusNotice(),
                    recipient.attemptCount() + 1,
                    recError,
                    attemptNow,
                    nextRecipientStatus == RecipientDeliveryStatus.COMPLETED ? attemptNow : 0L
            );
            store.updateGuildRecipient(updatedRecipient);
        }

        // 3. Broadcast & webhook once when permitted.
        boolean bcSent = distribution.broadcastSent();
        if (!bcSent && !distribution.broadcast().isBlank() && (anySucceeded || distribution.recipients().isEmpty())) {
            if (store.tryRecordIdempotencyKey("guild_bc:" + distribution.distributionId(), "GUILD_BROADCAST")) {
                rewardService.broadcastMessage(distribution.broadcast());
                bcSent = true;
            }
        }

        boolean whSent = distribution.webhookSent();
        if (!whSent && discordWebhook != null && !distribution.webhookEventKey().isBlank()) {
            if (store.tryClaimLock("webhook:" + distribution.distributionId())) {
                discordWebhook.sendEvent(distribution.webhookEventKey(), Map.of(
                        "guild_id", Long.toString(distribution.guildId()),
                        "guild_name", distribution.guildName(),
                        "guild_size", Integer.toString(distribution.guildSize()),
                        "guild_streak", Integer.toString(distribution.guildStreak()),
                        "guild_qualified", Integer.toString(distribution.qualifiedMembersCount()),
                        "guild_goal", Integer.toString(distribution.goalCount()),
                        "milestone", Integer.toString(distribution.milestone()),
                        "reward", distribution.rewardName(),
                        "leader", distribution.leaderName()
                ));
                whSent = true;
            }
        }

        // 4. Recalculate outcomes in DB transaction and credit GuildRecord.totalRewardsGranted ONLY on full COMPLETED.
        GuildDistribution updatedFlagHolder = new GuildDistribution(
                distribution.distributionId(), distribution.guildId(), distribution.guildName(),
                distribution.rewardId(), distribution.rewardName(), distribution.rewardDate(),
                distribution.milestone(), distribution.guildStreak(), distribution.guildSize(),
                distribution.qualifiedMembersCount(), distribution.goalCount(), distribution.leaderName(),
                distribution.broadcast(), distribution.webhookEventKey(), distribution.createdAt(),
                now, distribution.status(), distribution.totalRecipients(), distribution.successfulRecipients(),
                distribution.failedRecipients(), distribution.pendingRecipients(), distribution.globalCommandStatus(),
                distribution.rewardsGrantedAccounted(), bcSent, whSent, errorSummary.toString(),
                distribution.completedAt(), distribution.recipients(), distribution.globalActions()
        );
        store.finalizeGuildDistribution(updatedFlagHolder, record, true);

        Optional<GuildDistribution> finalStateOpt = store.loadGuildDistribution(distribution.distributionId());
        boolean fullyCompleted = finalStateOpt.isPresent()
                && finalStateOpt.get().status() == DistributionStatus.COMPLETED;
        if (fullyCompleted) {
            store.getMetrics().recordGuildDistributionCompleted();
            plugin.getLogger().info(
                    "Distribution COMPLETED distribution_id=" + distribution.distributionId()
                            + " guild_id=" + distribution.guildId()
                            + " reward_id=" + distribution.rewardId()
                            + " recipients=" + finalStateOpt.get().successfulRecipients() + "/" + finalStateOpt.get().totalRecipients()
                            + " server_id=" + store.getServerId()
            );
        } else if (finalStateOpt.isPresent()) {
            store.getMetrics().recordGuildDistributionPartialFailure();
            GuildDistribution partial = finalStateOpt.get();
            plugin.getLogger().warning(
                    "Distribution incomplete distribution_id=" + partial.distributionId()
                            + " status=" + partial.status()
                            + " guild_id=" + partial.guildId()
                            + " ok=" + partial.successfulRecipients()
                            + " pending=" + partial.pendingRecipients()
                            + " failed=" + partial.failedRecipients()
                            + " global=" + partial.globalCommandStatus()
                            + " server_id=" + store.getServerId()
            );
        }
        return fullyCompleted;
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

    private static boolean hasAnyRewardPayload(GuildRewardConfig.GuildRewardEntry entry) {
        return !entry.commands().isEmpty()
                || !entry.globalCommands().isEmpty()
                || !entry.items().isEmpty()
                || entry.money() > 0.0;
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
        OfflinePlayer offline = plugin.getServer().getOfflinePlayer(uuid);
        return offline != null && offline.hasPlayedBefore();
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
        if (offline != null && offline.getName() != null && !offline.getName().isBlank()) {
            return offline.getName();
        }
        return uuid.toString();
    }
}
