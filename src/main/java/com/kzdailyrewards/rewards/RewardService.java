package com.kzdailyrewards.rewards;

import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.integration.EconomyHook;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.storage.DailyRewardsStore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class RewardService {

    private static final long COMMAND_DISPATCH_TIMEOUT_MILLIS = 15_000L;
    private static final long GUILD_FETCH_TIMEOUT_MILLIS = 5_000L;

    private final Plugin plugin;
    private final DailyRewardsStore store;
    private final PluginState state;
    private final BMCGuildsHook guildsHook;
    private final EconomyHook economyHook;
    private final DiscordWebhookClient discordWebhook;
    private final Supplier<RewardConfig> rewardConfigSupplier;
    private final BooleanSupplier runningCheck;
    private final Set<String> deliveringClaims = ConcurrentHashMap.newKeySet();

    public RewardService(
            Plugin plugin,
            DailyRewardsStore store,
            BMCGuildsHook guildsHook,
            EconomyHook economyHook,
            DiscordWebhookClient discordWebhook,
            Supplier<RewardConfig> rewardConfigSupplier,
            BooleanSupplier runningCheck
    ) {
        this.plugin = plugin;
        this.store = store;
        this.state = store.getState();
        this.guildsHook = guildsHook;
        this.economyHook = economyHook;
        this.discordWebhook = discordWebhook;
        this.rewardConfigSupplier = rewardConfigSupplier;
        this.runningCheck = runningCheck;
    }

    public boolean attemptReward(
            UUID uuid,
            PlayerRecord record,
            LocalDate date,
            RewardDefinition reward,
            int cycleDays,
            boolean resetAfterCycle
    ) {
        RewardConfig rewardConfig = rewardConfigSupplier.get();
        GuildMultiplierSettings multSettings = rewardConfig == null
                ? GuildMultiplierSettings.disabled()
                : rewardConfig.getGuildMultipliers();
        GuildMultiplierSettings.MultiplierBreakdown breakdown =
                resolvePlayerBreakdown(uuid, multSettings, reward.applyGuildMultiplier());
        GuildMultiplierSettings.MultiplierBreakdown effective =
                reward.applyGuildMultiplier() ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none();

        String playerName;
        int currentStreak;
        List<String> commands;
        String renderedMsg;
        String renderedBroadcast;
        int bonusRolls = 0;
        String bonusNotice = "";
        String claimId = uuid + ":" + date + ":day" + reward.milestone();
        String streakLockKey = "streak:" + claimId;

        synchronized (record) {
            if (record.getPendingRewardId() != null && record.isRewardAttempted()) {
                plugin.getLogger().severe(
                        "Reward claim " + record.getPendingRewardId()
                                + " for " + record.getName()
                                + " requires manual review. Not retrying."
                );
                return false;
            }
            if (record.hasClaimedStreakMilestone(reward.milestone())) {
                return true;
            }
        }

        if (!store.tryClaimLock(streakLockKey)) {
            if (store.isSyncOnJoinQuit()) {
                store.reloadPlayer(uuid);
            }
            return true;
        }

        synchronized (record) {
            playerName = record.getName();
            currentStreak = record.getCurrentStreak();

            GuildMultiplierSettings.TemplateVars vars = reward.varsFor(uuid, playerName, currentStreak, false);

            if (reward.applyGuildMultiplier()) {
                bonusRolls = multSettings.rollBonusCount(effective.totalMultiplier(), reward.bonusChanceMultiplier());
            }

            List<String> baseCmds = reward.renderCommands(uuid, playerName, currentStreak, false, effective, bonusRolls);
            List<String> extraCmds = (bonusRolls > 0 && !reward.bonusCommands().isEmpty())
                    ? renderRepeated(reward.bonusCommands(), vars, effective, bonusRolls)
                    : List.of();

            commands = combineCommands(baseCmds, extraCmds);
            if (commands.isEmpty()) {
                record.incrementTotalStreakRewardsClaimed();
                record.markStreakMilestoneClaimed(reward.milestone());
                if (resetAfterCycle && currentStreak >= cycleDays) {
                    record.incrementCompletedStreakCycles();
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }
                store.save();
                return true;
            }

            String defaultMsg = plugin.getConfig().getString(
                    "notifications.streak-reward.message",
                    "&6&lStreak Reward! &7You've received &e1 Seasonal Key!"
            );
            renderedMsg = reward.renderMessage(uuid, playerName, currentStreak, false, defaultMsg, effective, bonusRolls);
            renderedBroadcast = reward.renderBroadcast(uuid, playerName, currentStreak, false, effective, bonusRolls);
            if (bonusRolls > 0) {
                bonusNotice = multSettings.renderBonusNotification(effective, bonusRolls);
            }

            boolean needsOnline = reward.requireOnline() || containsItemAction(commands);
            if (needsOnline && !isPlayerOnline(uuid)) {
                String queuedMsg = combineMessages(renderedMsg, bonusNotice);
                record.addQueuedReward(new QueuedReward(
                        claimId,
                        "streak",
                        reward.milestone(),
                        reward.name(),
                        commands,
                        queuedMsg,
                        renderedBroadcast,
                        reward.countAsSeasonalKey(),
                        System.currentTimeMillis()
                ));
                record.incrementTotalStreakRewardsClaimed();
                record.markStreakMilestoneClaimed(reward.milestone());
                if (resetAfterCycle && currentStreak >= cycleDays) {
                    record.incrementCompletedStreakCycles();
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }
                if (!store.save()) {
                    plugin.getLogger().severe("Could not save queued streak reward for " + playerName + ".");
                    return false;
                }
                plugin.getLogger().info(
                        "Queued Day " + reward.milestone() + " reward for " + playerName + " until next login."
                );
                sendDailyStreakWebhook(playerName, reward, currentStreak, bonusRolls, effective);
                return true;
            }

            if (record.getPendingRewardId() == null) {
                record.setPendingRewardId(claimId);
            }
            record.setRewardAttempted(true);
        }

        if (!store.save()) {
            synchronized (record) {
                record.setRewardAttempted(false);
            }
            plugin.getLogger().severe(
                    "Could not persist reward attempt for " + playerName + ". Command was not dispatched."
            );
            return false;
        }

        if (!dispatchActionsSafely(uuid, record, playerName, commands)) {
            return false;
        }

        notifyPlayer(uuid, "notifications.streak-reward.enabled", renderedMsg);
        if (!bonusNotice.isBlank()) {
            notifyPlayer(uuid, "notifications.guild-bonus.enabled", bonusNotice);
        }
        broadcastMessage(renderedBroadcast);

        synchronized (record) {
            record.incrementTotalStreakRewardsClaimed();
            if (reward.countAsSeasonalKey()) {
                record.setStreakSeasonalKeys(record.getStreakSeasonalKeys() + 1);
            }
            record.markStreakMilestoneClaimed(reward.milestone());
            if (resetAfterCycle && record.getCurrentStreak() >= cycleDays) {
                record.incrementCompletedStreakCycles();
                record.setCurrentStreak(0);
                record.clearClaimedStreakMilestones();
            }
        }

        if (!store.save()) {
            plugin.getLogger().severe(
                    "Reward accepted for " + playerName
                            + ", but updated streak could not be saved. Pending claim retained."
            );
            return true;
        }

        String completedId;
        synchronized (record) {
            completedId = record.getPendingRewardId();
            record.setPendingRewardId(null);
            record.setRewardAttempted(false);
        }

        if (!store.save()) {
            synchronized (record) {
                record.setPendingRewardId(completedId);
                record.setRewardAttempted(true);
            }
            plugin.getLogger().severe(
                    "Reward accepted for " + playerName
                            + ", but clearing claim " + completedId + " failed."
            );
            return true;
        }

        plugin.getLogger().info(
                "Day " + reward.milestone() + " reward (" + reward.name()
                        + ") accepted for " + playerName + " on " + date
                        + (bonusRolls > 0 ? " [+" + bonusRolls + " guild bonus roll(s)]" : "") + "."
        );
        sendDailyStreakWebhook(playerName, reward, currentStreak, bonusRolls, effective);
        return true;
    }

    private void sendDailyStreakWebhook(
            String playerName,
            RewardDefinition reward,
            int currentStreak,
            int bonusRolls,
            GuildMultiplierSettings.MultiplierBreakdown effective
    ) {
        if (discordWebhook == null) {
            return;
        }
        discordWebhook.sendEvent("daily-streak", Map.of(
                "player", playerName == null ? "Unknown" : playerName,
                "day", Integer.toString(reward.milestone()),
                "reward", reward.name(),
                "streak", Integer.toString(currentStreak),
                "bonus_rolls", Integer.toString(bonusRolls),
                "multiplier", String.format(java.util.Locale.ROOT, "%.2f", effective.totalMultiplier())
        ));
    }

    public boolean grantManualReward(Player target, RewardDefinition reward) {
        UUID uuid = target.getUniqueId();
        String name = target.getName();
        PlayerRecord record = store.getOrCreate(uuid, name);
        int streak = Math.max(reward.milestone(), record.getCurrentStreak());

        RewardConfig rewardConfig = rewardConfigSupplier.get();
        GuildMultiplierSettings multSettings = rewardConfig == null
                ? GuildMultiplierSettings.disabled()
                : rewardConfig.getGuildMultipliers();
        GuildMultiplierSettings.MultiplierBreakdown breakdown =
                resolvePlayerBreakdown(uuid, multSettings, reward.applyGuildMultiplier());
        GuildMultiplierSettings.MultiplierBreakdown effective =
                reward.applyGuildMultiplier() ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none();
        GuildMultiplierSettings.TemplateVars vars = reward.varsFor(uuid, name, streak, false);

        int bonusRolls = reward.applyGuildMultiplier()
                ? multSettings.rollBonusCount(effective.totalMultiplier(), reward.bonusChanceMultiplier())
                : 0;

        List<String> baseCmds = reward.renderCommands(uuid, name, streak, false, effective, bonusRolls);
        List<String> extraCmds = (bonusRolls > 0 && !reward.bonusCommands().isEmpty())
                ? renderRepeated(reward.bonusCommands(), vars, effective, bonusRolls)
                : List.of();
        List<String> commands = combineCommands(baseCmds, extraCmds);
        if (commands.isEmpty()) {
            return false;
        }

        for (String cmd : commands) {
            AtomicBoolean started = new AtomicBoolean(false);
            if (!dispatchAction(uuid, cmd, started)) {
                return false;
            }
        }

        String defaultMsg = plugin.getConfig().getString(
                "notifications.streak-reward.message",
                "&6&lStreak Reward! &7You've received &e1 Seasonal Key!"
        );
        notifyPlayer(uuid, "notifications.streak-reward.enabled",
                reward.renderMessage(uuid, name, streak, false, defaultMsg, effective, bonusRolls));
        if (bonusRolls > 0) {
            notifyPlayer(uuid, "notifications.guild-bonus.enabled",
                    multSettings.renderBonusNotification(effective, bonusRolls));
        }
        broadcastMessage(reward.renderBroadcast(uuid, name, streak, false, effective, bonusRolls));
        if (reward.countAsSeasonalKey()) {
            synchronized (record) {
                record.setStreakSeasonalKeys(record.getStreakSeasonalKeys() + 1);
            }
            store.saveAsync();
        }
        return true;
    }

    /**
     * Dispatches or queues a reward targeted at an individual member as part of a guild reward.
     */
    public boolean deliverOrQueueGuildMemberReward(
            UUID targetUuid,
            String targetName,
            String claimId,
            int milestone,
            String rewardName,
            List<String> commandTemplates,
            List<String> bonusTemplates,
            List<String> itemSpecs,
            double money,
            String messageTemplate,
            String broadcastTemplate,
            boolean requireOnline,
            boolean countAsSeasonalKey,
            boolean applyMultiplier,
            double bonusChanceMultiplier,
            GuildMultiplierSettings multSettings,
            GuildMultiplierSettings.MultiplierBreakdown breakdown,
            GuildMultiplierSettings.TemplateVars vars
    ) {
        GuildMultiplierSettings.MultiplierBreakdown effective =
                applyMultiplier && breakdown != null
                        ? breakdown
                        : GuildMultiplierSettings.MultiplierBreakdown.none();

        int bonusRolls = (applyMultiplier && multSettings != null)
                ? multSettings.rollBonusCount(effective.totalMultiplier(), bonusChanceMultiplier)
                : 0;

        boolean online = isPlayerOnline(targetUuid);
        List<String> baseCmds = new ArrayList<>();
        baseCmds.addAll(GuildMultiplierSettings.buildNativeActions(itemSpecs, money, effective.totalMultiplier()));
        for (String tpl : commandTemplates) {
            if (tpl != null && !tpl.isBlank()) {
                baseCmds.add(online
                        ? GuildMultiplierSettings.applyVars(tpl, vars, effective, bonusRolls)
                        : applyVarsPreservingPlayerPlaceholder(tpl, vars, effective, bonusRolls));
            }
        }

        List<String> extraCmds = (bonusRolls > 0 && bonusTemplates != null && !bonusTemplates.isEmpty())
                ? (online
                        ? renderRepeated(bonusTemplates, vars, effective, bonusRolls)
                        : renderRepeatedPreservingPlayer(bonusTemplates, vars, effective, bonusRolls))
                : List.of();

        List<String> commands = combineCommands(baseCmds, extraCmds);
        if (commands.isEmpty()) {
            return true;
        }

        String defaultMsg = plugin.getConfig().getString(
                "notifications.guild-reward.message",
                "&d&lGuild Reward! &7Your guild unlocked a reward!"
        );
        String chosenMsg = (messageTemplate == null || messageTemplate.isBlank()) ? defaultMsg : messageTemplate;
        String renderedMsg = GuildMultiplierSettings.applyVars(chosenMsg, vars, effective, bonusRolls);
        String renderedBroadcast = (broadcastTemplate == null || broadcastTemplate.isBlank())
                ? ""
                : GuildMultiplierSettings.applyVars(broadcastTemplate, vars, effective, bonusRolls);
        String bonusNotice = (bonusRolls > 0 && multSettings != null)
                ? multSettings.renderBonusNotification(effective, bonusRolls)
                : "";

        boolean unresolvableName = targetName == null || targetName.isBlank() || targetName.equals(targetUuid.toString());
        boolean mustQueue = !online && (requireOnline || containsItemAction(commands) || unresolvableName);

        String safeName = unresolvableName ? "Unknown" : targetName;
        if (mustQueue) {
            QueuedReward queued = new QueuedReward(
                    claimId,
                    "guild",
                    milestone,
                    rewardName,
                    commands,
                    combineMessages(renderedMsg, bonusNotice),
                    renderedBroadcast,
                    countAsSeasonalKey,
                    System.currentTimeMillis()
            );
            store.enqueueQueuedReward(targetUuid, safeName, queued);
            PlayerRecord local = state.getPlayers().get(targetUuid);
            if (local != null) {
                local.loadQueuedRewards(mergeQueuedLocal(local.getQueuedRewards(), queued));
            }
            return true;
        }

        for (String cmd : commands) {
            AtomicBoolean started = new AtomicBoolean(false);
            if (!dispatchAction(targetUuid, cmd, started)) {
                plugin.getLogger().severe(
                        "Guild reward action failed for " + targetName + ": " + cmd
                );
                return false;
            }
        }

        notifyPlayer(targetUuid, "notifications.guild-reward.enabled", renderedMsg);
        if (!bonusNotice.isBlank()) {
            notifyPlayer(targetUuid, "notifications.guild-bonus.enabled", bonusNotice);
        }
        return true;
    }

    private static String applyVarsPreservingPlayerPlaceholder(
            String template,
            GuildMultiplierSettings.TemplateVars vars,
            GuildMultiplierSettings.MultiplierBreakdown effective,
            int bonusRolls
    ) {
        String sentinel = "__KZ_PLAYER_TOKEN__";
        String preserved = template.replace("{player}", sentinel);
        String rendered = GuildMultiplierSettings.applyVars(preserved, vars, effective, bonusRolls);
        return rendered.replace(sentinel, "{player}");
    }

    private static List<String> renderRepeatedPreservingPlayer(
            List<String> templates,
            GuildMultiplierSettings.TemplateVars vars,
            GuildMultiplierSettings.MultiplierBreakdown effective,
            int rolls
    ) {
        List<String> out = new ArrayList<>(templates.size() * rolls);
        for (int i = 0; i < rolls; i++) {
            for (String tpl : templates) {
                if (tpl != null && !tpl.isBlank()) {
                    out.add(applyVarsPreservingPlayerPlaceholder(tpl, vars, effective, rolls));
                }
            }
        }
        return out;
    }

    public GuildMultiplierSettings.MultiplierBreakdown resolvePlayerBreakdown(
            UUID uuid,
            GuildMultiplierSettings settings,
            boolean applyMultiplier
    ) {
        if (!applyMultiplier || settings == null || !settings.isEnabled() || guildsHook == null || !guildsHook.isAvailable()) {
            return GuildMultiplierSettings.MultiplierBreakdown.none();
        }

        Optional<BMCGuildsHook.PlayerGuildSnapshot> opt = Optional.empty();
        if (plugin.getServer().isGlobalTickThread()) {
            opt = guildsHook.getCachedPlayerGuild(uuid);
        } else {
            try {
                opt = guildsHook.fetchPlayerGuild(uuid).get(GUILD_FETCH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException exception) {
                opt = guildsHook.getCachedPlayerGuild(uuid);
            }
        }
        return settings.evaluate(opt.orElse(null));
    }

    private static List<String> renderRepeated(
            List<String> templates,
            GuildMultiplierSettings.TemplateVars vars,
            GuildMultiplierSettings.MultiplierBreakdown effective,
            int rolls
    ) {
        List<String> out = new ArrayList<>(templates.size() * rolls);
        for (int i = 0; i < rolls; i++) {
            for (String tpl : templates) {
                if (tpl != null && !tpl.isBlank()) {
                    out.add(GuildMultiplierSettings.applyVars(tpl, vars, effective, rolls));
                }
            }
        }
        return out;
    }

    private static List<String> combineCommands(List<String> baseCmds, List<String> extraCmds) {
        if (extraCmds.isEmpty()) {
            return baseCmds;
        }
        List<String> combined = new ArrayList<>(baseCmds.size() + extraCmds.size());
        combined.addAll(baseCmds);
        combined.addAll(extraCmds);
        return combined;
    }

    public static boolean containsItemAction(List<String> actions) {
        for (String action : actions) {
            if (action != null && action.startsWith(GuildMultiplierSettings.ITEM_ACTION_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    private static String combineMessages(String primary, String secondary) {
        if (secondary == null || secondary.isBlank()) {
            return primary == null ? "" : primary;
        }
        if (primary == null || primary.isBlank()) {
            return secondary;
        }
        return primary + "\n" + secondary;
    }

    private static List<QueuedReward> mergeQueuedLocal(List<QueuedReward> existing, QueuedReward added) {
        for (QueuedReward qr : existing) {
            if (qr.claimId().equals(added.claimId())) {
                return existing;
            }
        }
        List<QueuedReward> merged = new ArrayList<>(existing.size() + 1);
        merged.addAll(existing);
        merged.add(added);
        return merged;
    }

    public void pollOnlineQueuedRewards() {
        if (!runningCheck.getAsBoolean()) {
            return;
        }
        for (Player player : List.copyOf(plugin.getServer().getOnlinePlayers())) {
            if (!runningCheck.getAsBoolean()) {
                break;
            }
            if (!player.isOnline()) {
                continue;
            }
            UUID uuid = player.getUniqueId();
            PlayerRecord reloaded = store.reloadPlayer(uuid);
            if (reloaded != null && !reloaded.getQueuedRewards().isEmpty()) {
                deliverQueuedRewards(player);
            }
        }
    }

    public void deliverQueuedRewards(Player player) {
        deliverQueuedRewards(player, null);
    }

    public void deliverQueuedRewards(Player player, java.util.function.IntConsumer callback) {
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            if (!runningCheck.getAsBoolean() || !isPlayerOnline(uuid)) {
                if (callback != null) {
                    callback.accept(0);
                }
                return;
            }

            PlayerRecord record = (callback != null || store.isSyncOnJoinQuit())
                    ? store.reloadPlayer(uuid)
                    : state.getPlayers().get(uuid);
            if (record == null) {
                if (callback != null) {
                    callback.accept(0);
                }
                return;
            }

            List<QueuedReward> pending = record.getQueuedRewards();
            if (pending.isEmpty()) {
                if (callback != null) {
                    callback.accept(0);
                }
                return;
            }

            boolean keyUpdated = false;
            int delivered = 0;
            for (QueuedReward queued : pending) {
                if (!runningCheck.getAsBoolean() || !isPlayerOnline(uuid)) {
                    break;
                }
                if (!deliveringClaims.add(queued.claimId())) {
                    continue;
                }

                try {
                    if (!store.tryConsumeQueuedReward(uuid, queued.claimId())) {
                        continue;
                    }

                    boolean ok = true;
                    for (String cmd : queued.commands()) {
                        String rendered = cmd.replace("{player}", playerName);
                        AtomicBoolean started = new AtomicBoolean(false);
                        try {
                            if (!dispatchAction(uuid, rendered, started)) {
                                ok = false;
                                plugin.getLogger().severe(
                                        "Queued reward action failed for " + playerName + ": " + rendered
                                );
                                break;
                            }
                        } catch (RuntimeException exception) {
                            ok = false;
                            plugin.getLogger().log(
                                    Level.SEVERE,
                                    "Failed dispatching queued reward " + queued.claimId() + " for " + playerName,
                                    exception
                            );
                            break;
                        }
                    }

                    if (!ok) {
                        store.enqueueQueuedReward(uuid, playerName, queued);
                        continue;
                    }

                    delivered++;
                    synchronized (record) {
                        record.removeQueuedReward(queued.claimId());
                        if (queued.countAsSeasonalKey()) {
                            if (queued.isReferral()) {
                                record.setReferralSeasonalKeys(record.getReferralSeasonalKeys() + 1);
                            } else {
                                record.setStreakSeasonalKeys(record.getStreakSeasonalKeys() + 1);
                            }
                            keyUpdated = true;
                        }
                    }

                    String notifyKey = queued.isReferral()
                            ? "notifications.referral-reward.enabled"
                            : (queued.isGuild()
                                    ? "notifications.guild-reward.enabled"
                                    : "notifications.streak-reward.enabled");
                    if (queued.message() != null && !queued.message().isBlank()) {
                        for (String line : queued.message().split("\n")) {
                            notifyPlayer(uuid, notifyKey, line);
                        }
                    }
                    if (!queued.isGuild()) {
                        broadcastMessage(queued.broadcast());
                    }
                } finally {
                    deliveringClaims.remove(queued.claimId());
                }
            }

            if (keyUpdated) {
                store.savePlayerNow(uuid);
            }
            if (callback != null) {
                callback.accept(delivered);
            }
        });
    }

    public boolean dispatchActionsSafely(UUID uuid, PlayerRecord record, String playerName, List<String> commands) {
        for (String command : commands) {
            AtomicBoolean dispatchStarted = new AtomicBoolean(false);
            boolean dispatched;
            try {
                dispatched = dispatchAction(uuid, command, dispatchStarted);
            } catch (RuntimeException exception) {
                if (!dispatchStarted.get()) {
                    synchronized (record) {
                        record.setRewardAttempted(false);
                    }
                    store.save();
                    plugin.getLogger().warning(
                            "Cancelled reward dispatch for " + playerName
                                    + " before execution: " + exception.getMessage()
                    );
                    return false;
                }

                plugin.getLogger().severe(
                        "Exception while dispatching reward for " + playerName
                                + ". Claim " + record.getPendingRewardId() + " requires manual review."
                );
                return false;
            }

            if (!dispatched) {
                plugin.getLogger().severe(
                        "Reward action failed for " + playerName
                                + ". Claim " + record.getPendingRewardId() + " requires manual review."
                );
                return false;
            }
        }
        return true;
    }

    public boolean dispatchAction(UUID uuid, String action, AtomicBoolean dispatchStarted) {
        if (action == null || action.isBlank()) {
            return true;
        }
        if (action.startsWith(GuildMultiplierSettings.ITEM_ACTION_PREFIX)) {
            return grantNativeItem(uuid, action.substring(GuildMultiplierSettings.ITEM_ACTION_PREFIX.length()), dispatchStarted);
        }
        if (action.startsWith(GuildMultiplierSettings.MONEY_ACTION_PREFIX)) {
            return grantNativeMoney(uuid, action.substring(GuildMultiplierSettings.MONEY_ACTION_PREFIX.length()), dispatchStarted);
        }
        return dispatchConsoleCommand(action, dispatchStarted);
    }

    private boolean grantNativeItem(UUID uuid, String payload, AtomicBoolean dispatchStarted) {
        String[] parts = payload.split(":", 2);
        Material material = Material.matchMaterial(parts[0]);
        if (material == null || !material.isItem()) {
            plugin.getLogger().warning("Invalid reward item material '" + parts[0] + "'.");
            return false;
        }
        int totalAmount = 1;
        if (parts.length == 2) {
            try {
                totalAmount = Math.max(1, Integer.parseInt(parts[1]));
            } catch (NumberFormatException ignored) {
            }
        }

        Player player = plugin.getServer().getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            return false;
        }

        int finalAmount = totalAmount;
        if (plugin.getServer().isOwnedByCurrentRegion(player)) {
            dispatchStarted.set(true);
            return giveItemsOnEntityThread(player, material, finalAmount);
        }

        CompletableFuture<Boolean> future = new CompletableFuture<>();
        boolean scheduled = player.getScheduler().run(plugin, task -> {
            if (!dispatchStarted.compareAndSet(false, true)) {
                return;
            }
            if (!player.isOnline()) {
                future.complete(false);
                return;
            }
            try {
                future.complete(giveItemsOnEntityThread(player, material, finalAmount));
            } catch (RuntimeException exception) {
                future.completeExceptionally(exception);
            }
        }, () -> future.complete(false)) != null;

        if (!scheduled) {
            return false;
        }

        return awaitFuture(future, dispatchStarted, "entity scheduler for item grant");
    }

    private static boolean giveItemsOnEntityThread(Player player, Material material, int amount) {
        int remaining = amount;
        int maxStack = Math.max(1, material.getMaxStackSize());
        List<ItemStack> stacks = new ArrayList<>();
        while (remaining > 0) {
            int batch = Math.min(remaining, maxStack);
            stacks.add(new ItemStack(material, batch));
            remaining -= batch;
        }

        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(stacks.toArray(ItemStack[]::new));
        for (ItemStack extra : leftovers.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), extra);
        }
        return true;
    }

    private boolean grantNativeMoney(UUID uuid, String rawAmount, AtomicBoolean dispatchStarted) {
        if (economyHook == null || !economyHook.isEnabled()) {
            plugin.getLogger().warning("Vault economy is unavailable; skipping money reward.");
            return true;
        }
        double amount;
        try {
            amount = Double.parseDouble(rawAmount.trim());
        } catch (NumberFormatException exception) {
            return false;
        }
        if (amount <= 0.0) {
            return true;
        }

        var offlinePlayer = plugin.getServer().getOfflinePlayer(uuid);
        return dispatchOnGlobalRegion(
                () -> economyHook.deposit(offlinePlayer, amount),
                dispatchStarted,
                "global scheduler for Vault deposit"
        );
    }

    public boolean dispatchConsoleCommand(String command, AtomicBoolean dispatchStarted) {
        return dispatchOnGlobalRegion(
                () -> plugin.getServer().dispatchCommand(resolveCommandSender(), command),
                dispatchStarted,
                "global region scheduler to dispatch command"
        );
    }

    private boolean dispatchOnGlobalRegion(
            BooleanSupplier action,
            AtomicBoolean dispatchStarted,
            String description
    ) {
        if (plugin.getServer().isGlobalTickThread()) {
            dispatchStarted.set(true);
            return action.getAsBoolean();
        }

        CompletableFuture<Boolean> future = new CompletableFuture<>();
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            if (!dispatchStarted.compareAndSet(false, true)) {
                return;
            }
            try {
                future.complete(action.getAsBoolean());
            } catch (RuntimeException exception) {
                future.completeExceptionally(exception);
            }
        });

        return awaitFuture(future, dispatchStarted, description);
    }

    private CommandSender resolveCommandSender() {
        if (plugin.getConfig().getBoolean("processing.silent-command-dispatch", false)) {
            return plugin.getServer().createCommandSender(ignored -> {});
        }
        return plugin.getServer().getConsoleSender();
    }

    private boolean awaitFuture(
            CompletableFuture<Boolean> future,
            AtomicBoolean dispatchStarted,
            String description
    ) {
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(COMMAND_DISPATCH_TIMEOUT_MILLIS);

        while (runningCheck.getAsBoolean()) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMillis <= 0L) {
                dispatchStarted.compareAndSet(false, true);
                throw new IllegalStateException("Timed out waiting for the " + description + ".");
            }

            try {
                return future.get(Math.min(100L, remainingMillis), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                dispatchStarted.compareAndSet(false, true);
                throw new IllegalStateException("Interrupted while waiting for " + description + ".", exception);
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("Reward dispatch failed.", cause);
            }
        }

        if (dispatchStarted.compareAndSet(false, true)) {
            throw new IllegalStateException("Server shutdown stopped reward dispatch before execution.");
        }

        throw new IllegalStateException("Server shutdown stopped reward dispatch before completion.");
    }

    public void notifyPlayer(UUID uuid, String configEnabledPath, String message) {
        if (!plugin.getConfig().getBoolean(configEnabledPath, true)) {
            return;
        }
        if (message == null || message.isBlank()) {
            return;
        }

        Player player = plugin.getServer().getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            return;
        }

        Component formatted = LegacyComponentSerializer.legacyAmpersand().deserialize(message);
        player.getScheduler().run(
                plugin,
                task -> {
                    if (player.isOnline()) {
                        player.sendMessage(formatted);
                    }
                },
                () -> {}
        );
    }

    public void broadcastMessage(String broadcast) {
        if (broadcast == null || broadcast.isBlank()) {
            return;
        }
        Component formatted = LegacyComponentSerializer.legacyAmpersand().deserialize(broadcast);
        if (plugin.getServer().isGlobalTickThread()) {
            plugin.getServer().broadcast(formatted);
        } else {
            plugin.getServer().getGlobalRegionScheduler().execute(
                    plugin,
                    () -> plugin.getServer().broadcast(formatted)
            );
        }
    }

    private boolean isPlayerOnline(UUID uuid) {
        Player player = plugin.getServer().getPlayer(uuid);
        return player != null && player.isOnline();
    }
}
