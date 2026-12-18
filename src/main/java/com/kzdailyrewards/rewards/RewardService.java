package com.kzdailyrewards.rewards;

import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.integration.EconomyHook;
import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.model.RewardDelivery;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.QueueResult;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Reliable, restart-recoverable reward delivery engine backed by persistent delivery and per-action records.
 *
 * <p>Idempotency notes:
 * <ul>
 *   <li>{@link DeliveryAction.ActionType#VAULT_MONEY}: protected by per-action persistent {@code idempotency_keys}
 *       checks before invoking Vault and recorded immediately on success.</li>
 *   <li>{@link DeliveryAction.ActionType#NATIVE_ITEM}: executed on the owning entity region thread after acquiring
 *       a delivery lease; action completion is recorded immediately so subsequent retries skip completed grants.</li>
 *   <li>{@link DeliveryAction.ActionType#CONSOLE_COMMAND}: third-party console commands are not inherently idempotent.
 *       An unavoidable crash window exists between {@code Server#dispatchCommand} completing and committing
 *       {@link ActionStatus#COMPLETED} to storage; completed commands are never re-executed on retry or recovery.</li>
 * </ul>
 */
public final class RewardService {

    private static final long COMMAND_DISPATCH_TIMEOUT_MILLIS = 15_000L;
    private static final long GUILD_FETCH_TIMEOUT_MILLIS = 5_000L;

    public enum DeliveryOutcome {
        COMPLETED,
        ALREADY_COMPLETED,
        PAUSED_OFFLINE,
        RETRY_SCHEDULED,
        FAILED_PERMANENT,
        NOT_CLAIMED,
        STORAGE_ERROR;

        public boolean isDeliveredOrQueued() {
            return this == COMPLETED || this == ALREADY_COMPLETED || this == PAUSED_OFFLINE;
        }
    }

    public enum ActionOutcomeStatus {
        SUCCESS,
        TEMPORARY_FAILURE,
        PERMANENT_FAILURE
    }

    public record ActionExecutionResult(ActionOutcomeStatus status, String error) {
        public static ActionExecutionResult ok() {
            return new ActionExecutionResult(ActionOutcomeStatus.SUCCESS, "");
        }

        public static ActionExecutionResult temporaryFailure(String error) {
            return new ActionExecutionResult(ActionOutcomeStatus.TEMPORARY_FAILURE, error == null ? "Temporary failure" : error);
        }

        public static ActionExecutionResult permanentFailure(String error) {
            return new ActionExecutionResult(ActionOutcomeStatus.PERMANENT_FAILURE, error == null ? "Permanent failure" : error);
        }
    }

    public interface ActionExecutor {
        ActionExecutionResult execute(UUID playerUuid, String resolvedPlayerName, DeliveryAction action, String renderedCommand);

        boolean isPlayerOnline(UUID playerUuid);

        String resolveOnlineName(UUID playerUuid);

        void notifyPlayer(UUID playerUuid, String configEnabledPath, String message);

        void broadcastMessage(String broadcast);
    }

    private final Plugin plugin;
    private final DailyRewardsStore store;
    private final PluginState state;
    private final BMCGuildsHook guildsHook;
    private final EconomyHook economyHook;
    private final DiscordWebhookClient discordWebhook;
    private final Supplier<RewardConfig> rewardConfigSupplier;
    private final BooleanSupplier runningCheck;
    private final ActionExecutor actionExecutor;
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
        this(plugin, store, guildsHook, economyHook, discordWebhook, rewardConfigSupplier, runningCheck, null);
    }

    public RewardService(
            Plugin plugin,
            DailyRewardsStore store,
            BMCGuildsHook guildsHook,
            EconomyHook economyHook,
            DiscordWebhookClient discordWebhook,
            Supplier<RewardConfig> rewardConfigSupplier,
            BooleanSupplier runningCheck,
            ActionExecutor customExecutor
    ) {
        this.plugin = plugin;
        this.store = store;
        this.state = store.getState();
        this.guildsHook = guildsHook;
        this.economyHook = economyHook;
        this.discordWebhook = discordWebhook;
        this.rewardConfigSupplier = rewardConfigSupplier;
        this.runningCheck = runningCheck;
        this.actionExecutor = customExecutor != null ? customExecutor : new CanvasActionExecutor();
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

        synchronized (record) {
            if (record.hasClaimedStreakMilestone(reward.milestone())) {
                return true;
            }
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
                store.savePlayerNow(uuid);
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
        }

        boolean needsOnline = reward.requireOnline() || containsItemAction(commands);
        String combinedMessage = combineMessages(renderedMsg, bonusNotice);
        long now = System.currentTimeMillis();
        List<DeliveryAction> actions = buildActions(claimId, commands);

        RewardDelivery delivery = new RewardDelivery(
                claimId,
                uuid,
                playerName,
                "streak",
                reward.milestone(),
                "streak:day" + reward.milestone(),
                reward.name(),
                needsOnline,
                reward.countAsSeasonalKey(),
                combinedMessage,
                renderedBroadcast,
                now,
                now,
                0,
                0L,
                DeliveryStatus.PENDING,
                "",
                0L,
                0L,
                "",
                0L,
                actions
        );

        QueueResult queueResult = store.enqueueDelivery(delivery);
        if (queueResult.isError()) {
            plugin.getLogger().severe(
                    "Failed persisting streak delivery delivery_id=" + claimId
                            + " player_uuid=" + uuid
                            + " reward_id=" + delivery.rewardId()
                            + " server_id=" + store.getServerId()
                            + " error=" + queueResult.errorMessage()
            );
            return false;
        }

        if (queueResult.isAlreadyExists()) {
            RewardDelivery existing = queueResult.existingDelivery();
            synchronized (record) {
                record.markStreakMilestoneClaimed(reward.milestone());
            }
            if (existing != null && existing.status() == DeliveryStatus.COMPLETED) {
                return true;
            }
            return deliverDeliveryById(claimId).isDeliveredOrQueued();
        }

        // Persist milestone claim metadata ONLY AFTER persistent delivery record exists in DB.
        synchronized (record) {
            record.incrementTotalStreakRewardsClaimed();
            record.markStreakMilestoneClaimed(reward.milestone());
            if (resetAfterCycle && currentStreak >= cycleDays) {
                record.incrementCompletedStreakCycles();
                record.setCurrentStreak(0);
                record.clearClaimedStreakMilestones();
            }
        }
        store.savePlayerNow(uuid);

        plugin.getLogger().info(
                "Delivery created delivery_id=" + claimId
                        + " player_uuid=" + uuid
                        + " reward_id=" + delivery.rewardId()
                        + " server_id=" + store.getServerId()
                        + (bonusRolls > 0 ? " bonus_rolls=" + bonusRolls : "")
        );

        if (needsOnline && !isPlayerOnline(uuid)) {
            sendDailyStreakWebhook(claimId, playerName, reward, currentStreak, bonusRolls, effective);
            return true;
        }

        DeliveryOutcome outcome = deliverDeliveryById(claimId);
        if (outcome == DeliveryOutcome.COMPLETED || outcome == DeliveryOutcome.PAUSED_OFFLINE || outcome == DeliveryOutcome.RETRY_SCHEDULED) {
            sendDailyStreakWebhook(claimId, playerName, reward, currentStreak, bonusRolls, effective);
        }
        return outcome.isDeliveredOrQueued();
    }

    private void sendDailyStreakWebhook(
            String deliveryId,
            String playerName,
            RewardDefinition reward,
            int currentStreak,
            int bonusRolls,
            GuildMultiplierSettings.MultiplierBreakdown effective
    ) {
        if (discordWebhook == null || !store.tryClaimLock("webhook:" + deliveryId)) {
            return;
        }
        discordWebhook.sendEvent("daily-streak", Map.of(
                "player", playerName == null ? "Unknown" : playerName,
                "day", Integer.toString(reward.milestone()),
                "reward", reward.name(),
                "streak", Integer.toString(currentStreak),
                "bonus_rolls", Integer.toString(bonusRolls),
                "multiplier", String.format(Locale.ROOT, "%.2f", effective.totalMultiplier())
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

        String deliveryId = "manual:" + uuid + ":day" + reward.milestone() + ":" + System.currentTimeMillis() + ":" + UUID.randomUUID().toString().substring(0, 6);
        String defaultMsg = plugin.getConfig().getString(
                "notifications.streak-reward.message",
                "&6&lStreak Reward! &7You've received &e1 Seasonal Key!"
        );
        String renderedMsg = reward.renderMessage(uuid, name, streak, false, defaultMsg, effective, bonusRolls);
        String bonusNotice = bonusRolls > 0 ? multSettings.renderBonusNotification(effective, bonusRolls) : "";
        String renderedBroadcast = reward.renderBroadcast(uuid, name, streak, false, effective, bonusRolls);

        long now = System.currentTimeMillis();
        RewardDelivery delivery = new RewardDelivery(
                deliveryId,
                uuid,
                name,
                "manual",
                reward.milestone(),
                "manual:day" + reward.milestone(),
                reward.name(),
                true,
                reward.countAsSeasonalKey(),
                combineMessages(renderedMsg, bonusNotice),
                renderedBroadcast,
                now,
                now,
                0,
                0L,
                DeliveryStatus.PENDING,
                "",
                0L,
                0L,
                "",
                0L,
                buildActions(deliveryId, commands)
        );

        QueueResult qr = store.enqueueDelivery(delivery);
        if (qr.isError()) {
            plugin.getLogger().severe("Failed creating manual delivery delivery_id=" + deliveryId + " error=" + qr.errorMessage());
            return false;
        }
        return deliverDeliveryById(deliveryId) == DeliveryOutcome.COMPLETED;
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
        RenderedGuildReward rendered = renderGuildMemberReward(
                targetUuid, targetName, commandTemplates, bonusTemplates, itemSpecs, money,
                messageTemplate, broadcastTemplate, requireOnline, applyMultiplier,
                bonusChanceMultiplier, multSettings, breakdown, vars
        );
        if (rendered.actions().isEmpty()) {
            return true;
        }

        DeliveryOutcome outcome = enqueueAndDeliverTracked(
                claimId,
                targetUuid,
                rendered.safeName(),
                "guild",
                milestone,
                "guild:" + milestone,
                rewardName,
                rendered.actions(),
                rendered.combinedMessage(),
                "",
                rendered.mustQueueOnline(),
                countAsSeasonalKey
        );
        return outcome == DeliveryOutcome.COMPLETED || outcome == DeliveryOutcome.ALREADY_COMPLETED || outcome == DeliveryOutcome.PAUSED_OFFLINE;
    }

    public record RenderedGuildReward(
            String safeName,
            List<String> actions,
            String combinedMessage,
            String renderedBroadcast,
            String bonusNotice,
            boolean mustQueueOnline
    ) {
    }

    public RenderedGuildReward renderGuildMemberReward(
            UUID targetUuid,
            String targetName,
            List<String> commandTemplates,
            List<String> bonusTemplates,
            List<String> itemSpecs,
            double money,
            String messageTemplate,
            String broadcastTemplate,
            boolean requireOnline,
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
        boolean mustQueueOnline = requireOnline || containsItemAction(commands) || unresolvableName;
        String safeName = unresolvableName ? "Unknown" : targetName;
        return new RenderedGuildReward(
                safeName,
                commands,
                combineMessages(renderedMsg, bonusNotice),
                renderedBroadcast,
                bonusNotice,
                mustQueueOnline
        );
    }

    public DeliveryOutcome enqueueAndDeliverTracked(
            String deliveryId,
            UUID targetUuid,
            String targetName,
            String kind,
            int milestone,
            String rewardId,
            String rewardName,
            List<String> actions,
            String message,
            String broadcast,
            boolean requireOnline,
            boolean countAsSeasonalKey
    ) {
        if (actions == null || actions.isEmpty()) {
            return DeliveryOutcome.COMPLETED;
        }
        long now = System.currentTimeMillis();
        RewardDelivery delivery = new RewardDelivery(
                deliveryId,
                targetUuid,
                targetName,
                kind,
                milestone,
                rewardId,
                rewardName,
                requireOnline,
                countAsSeasonalKey,
                message,
                broadcast,
                now,
                now,
                0,
                0L,
                DeliveryStatus.PENDING,
                "",
                0L,
                0L,
                "",
                0L,
                buildActions(deliveryId, actions)
        );
        QueueResult qr = store.enqueueDelivery(delivery);
        if (qr.isError()) {
            plugin.getLogger().severe(
                    "Failed persisting delivery delivery_id=" + deliveryId
                            + " player_uuid=" + targetUuid
                            + " reward_id=" + rewardId
                            + " server_id=" + store.getServerId()
                            + " error=" + qr.errorMessage()
            );
            return DeliveryOutcome.STORAGE_ERROR;
        }
        if (qr.isAlreadyExists() && qr.existingDelivery() != null
                && qr.existingDelivery().status() == DeliveryStatus.COMPLETED) {
            return DeliveryOutcome.ALREADY_COMPLETED;
        }
        if (requireOnline && !isPlayerOnline(targetUuid)) {
            return DeliveryOutcome.PAUSED_OFFLINE;
        }
        return deliverDeliveryById(deliveryId);
    }

    /**
     * Claims and executes a single delivery record step-by-step, never repeating COMPLETED actions.
     */
    public DeliveryOutcome deliverDeliveryById(String deliveryId) {
        if (deliveryId == null || deliveryId.isBlank() || !runningCheck.getAsBoolean()) {
            return DeliveryOutcome.NOT_CLAIMED;
        }
        if (!deliveringClaims.add(deliveryId)) {
            return DeliveryOutcome.NOT_CLAIMED;
        }

        try {
            Optional<RewardDelivery> preCheck = store.loadDelivery(deliveryId);
            if (preCheck.isPresent()) {
                RewardDelivery existing = preCheck.get();
                if (existing.status() == DeliveryStatus.COMPLETED) {
                    return DeliveryOutcome.ALREADY_COMPLETED;
                }
                if (existing.status() == DeliveryStatus.FAILED) {
                    return DeliveryOutcome.FAILED_PERMANENT;
                }
                if (existing.status() == DeliveryStatus.PROCESSING && existing.leaseExpiresAt() < System.currentTimeMillis()) {
                    store.getMetrics().recordExpiredLeaseRecovered();
                    plugin.getLogger().info(
                            "Recovering expired delivery lease delivery_id=" + deliveryId
                                    + " previous_server=" + existing.processingServer()
                                    + " player_uuid=" + existing.playerUuid()
                                    + " reward_id=" + existing.rewardId()
                                    + " server_id=" + store.getServerId()
                    );
                }
            }

            Optional<RewardDelivery> claimedOpt = store.tryClaimDelivery(deliveryId, getDeliveryLeaseMillis());
            if (claimedOpt.isEmpty()) {
                return DeliveryOutcome.NOT_CLAIMED;
            }

            RewardDelivery claimed = claimedOpt.get();
            plugin.getLogger().fine(
                    "Lease acquired delivery_id=" + claimed.deliveryId()
                            + " player_uuid=" + claimed.playerUuid()
                            + " reward_id=" + claimed.rewardId()
                            + " server_id=" + store.getServerId()
                            + " fencing_token=" + claimed.fencingToken()
            );

            List<DeliveryAction> sortedActions = claimed.actions().stream()
                    .sorted(Comparator.comparingInt(DeliveryAction::actionIndex))
                    .toList();

            boolean anyCompleted = sortedActions.stream().anyMatch(a -> a.status() == ActionStatus.COMPLETED);
            int maxAttempts = getMaxRetryAttempts();

            for (DeliveryAction action : sortedActions) {
                if (!runningCheck.getAsBoolean()) {
                    store.releaseDeliveryLease(
                            claimed.deliveryId(),
                            claimed.fencingToken(),
                            anyCompleted ? DeliveryStatus.PARTIALLY_DELIVERED : DeliveryStatus.PENDING,
                            claimed.attemptCount(),
                            0L,
                            "Paused on server shutdown"
                    );
                    return DeliveryOutcome.NOT_CLAIMED;
                }

                if (action.status() == ActionStatus.COMPLETED) {
                    continue;
                }
                if (action.status() == ActionStatus.FAILED) {
                    store.releaseDeliveryLease(
                            claimed.deliveryId(),
                            claimed.fencingToken(),
                            DeliveryStatus.FAILED,
                            claimed.attemptCount(),
                            0L,
                            action.lastError()
                    );
                    return DeliveryOutcome.FAILED_PERMANENT;
                }

                boolean needsOnlineForAction = claimed.requireOnline()
                        || action.actionType() == DeliveryAction.ActionType.NATIVE_ITEM
                        || action.commandOrDefinition().contains("{player}");
                if (needsOnlineForAction && !isPlayerOnline(claimed.playerUuid())) {
                    store.releaseDeliveryLease(
                            claimed.deliveryId(),
                            claimed.fencingToken(),
                            anyCompleted ? DeliveryStatus.PARTIALLY_DELIVERED : DeliveryStatus.PENDING,
                            claimed.attemptCount(),
                            0L,
                            "Awaiting player online"
                    );
                    return DeliveryOutcome.PAUSED_OFFLINE;
                }

                String resolvedName = resolveTargetName(claimed);
                String rendered = action.commandOrDefinition().replace("{player}", resolvedName);
                long now = System.currentTimeMillis();

                ActionExecutionResult result;
                if (action.actionType() == DeliveryAction.ActionType.VAULT_MONEY
                        && store.hasIdempotencyKey(action.idempotencyKey())) {
                    result = ActionExecutionResult.ok();
                } else {
                    result = actionExecutor.execute(claimed.playerUuid(), resolvedName, action, rendered);
                }

                if (result.status() == ActionOutcomeStatus.SUCCESS) {
                    DeliveryAction doneAction = action.withOutcome(
                            ActionStatus.COMPLETED,
                            action.attemptCount() + 1,
                            now,
                            now,
                            ""
                    );
                    if (!store.updateDeliveryAction(claimed.deliveryId(), claimed.fencingToken(), doneAction)) {
                        plugin.getLogger().warning(
                                "Lost lease fencing token while recording completed action action_id=" + action.actionId()
                                        + " delivery_id=" + claimed.deliveryId()
                                        + " server_id=" + store.getServerId()
                        );
                        return DeliveryOutcome.NOT_CLAIMED;
                    }
                    anyCompleted = true;
                    plugin.getLogger().fine(
                            "Action executed action_id=" + action.actionId()
                                    + " delivery_id=" + claimed.deliveryId()
                                    + " player_uuid=" + claimed.playerUuid()
                                    + " reward_id=" + claimed.rewardId()
                                    + " server_id=" + store.getServerId()
                    );
                    continue;
                }

                int nextDeliveryAttempts = claimed.attemptCount() + 1;
                boolean permanent = result.status() == ActionOutcomeStatus.PERMANENT_FAILURE
                        || nextDeliveryAttempts >= maxAttempts;

                DeliveryAction failedAction = action.withOutcome(
                        permanent ? ActionStatus.FAILED : ActionStatus.RETRY_PENDING,
                        action.attemptCount() + 1,
                        now,
                        0L,
                        result.error()
                );
                store.updateDeliveryAction(claimed.deliveryId(), claimed.fencingToken(), failedAction);

                DeliveryStatus nextStatus = permanent
                        ? DeliveryStatus.FAILED
                        : (anyCompleted ? DeliveryStatus.PARTIALLY_DELIVERED : DeliveryStatus.RETRY_PENDING);
                long backoffMs = permanent ? 0L : computeBackoffMillis(nextDeliveryAttempts);
                long nextRetryAt = permanent ? 0L : (now + backoffMs);

                store.releaseDeliveryLease(
                        claimed.deliveryId(),
                        claimed.fencingToken(),
                        nextStatus,
                        nextDeliveryAttempts,
                        nextRetryAt,
                        result.error()
                );

                if (permanent) {
                    store.getMetrics().recordDeliveryFailed();
                    plugin.getLogger().severe(
                            "Delivery permanently FAILED delivery_id=" + claimed.deliveryId()
                                    + " action_id=" + action.actionId()
                                    + " player_uuid=" + claimed.playerUuid()
                                    + " reward_id=" + claimed.rewardId()
                                    + " server_id=" + store.getServerId()
                                    + " attempts=" + nextDeliveryAttempts
                                    + " error=" + result.error()
                    );
                    return DeliveryOutcome.FAILED_PERMANENT;
                } else {
                    store.getMetrics().recordDeliveryRetry();
                    plugin.getLogger().warning(
                            "Action failed; retry scheduled delivery_id=" + claimed.deliveryId()
                                    + " action_id=" + action.actionId()
                                    + " player_uuid=" + claimed.playerUuid()
                                    + " reward_id=" + claimed.rewardId()
                                    + " server_id=" + store.getServerId()
                                    + " attempt=" + nextDeliveryAttempts + "/" + maxAttempts
                                    + " retry_in_ms=" + backoffMs
                                    + " error=" + result.error()
                    );
                    return DeliveryOutcome.RETRY_SCHEDULED;
                }
            }

            long finishedAt = System.currentTimeMillis();
            boolean completed = store.updateDeliveryState(
                    claimed.deliveryId(),
                    claimed.fencingToken(),
                    DeliveryStatus.PROCESSING,
                    DeliveryStatus.COMPLETED,
                    claimed.attemptCount(),
                    0L,
                    "",
                    0L,
                    "",
                    finishedAt
            );
            if (!completed) {
                return DeliveryOutcome.NOT_CLAIMED;
            }

            store.getMetrics().recordDeliveryCompleted(Math.max(0L, finishedAt - claimed.createdAt()));
            applyCompletionEffectsOnce(claimed);

            plugin.getLogger().info(
                    "Delivery COMPLETED delivery_id=" + claimed.deliveryId()
                            + " player_uuid=" + claimed.playerUuid()
                            + " reward_id=" + claimed.rewardId()
                            + " server_id=" + store.getServerId()
            );
            return DeliveryOutcome.COMPLETED;
        } finally {
            deliveringClaims.remove(deliveryId);
        }
    }

    private void applyCompletionEffectsOnce(RewardDelivery claimed) {
        if (!store.tryRecordIdempotencyKey("effects:" + claimed.deliveryId(), "DELIVERY_EFFECTS")) {
            return;
        }

        String notifyKey = claimed.isReferral()
                ? "notifications.referral-reward.enabled"
                : (claimed.isGuild()
                        ? "notifications.guild-reward.enabled"
                        : "notifications.streak-reward.enabled");
        if (claimed.message() != null && !claimed.message().isBlank()) {
            for (String line : claimed.message().split("\n")) {
                actionExecutor.notifyPlayer(claimed.playerUuid(), notifyKey, line);
            }
        }
        if (!claimed.isGuild()) {
            actionExecutor.broadcastMessage(claimed.broadcast());
        }

        if (claimed.countAsSeasonalKey()) {
            PlayerRecord record = store.getOrCreate(claimed.playerUuid(), claimed.playerName());
            synchronized (record) {
                if (claimed.isReferral()) {
                    record.setReferralSeasonalKeys(record.getReferralSeasonalKeys() + 1);
                } else {
                    record.setStreakSeasonalKeys(record.getStreakSeasonalKeys() + 1);
                }
            }
            store.savePlayerNow(claimed.playerUuid());
        }
    }

    /**
     * Recovers expired PROCESSING leases and retries due RETRY_PENDING / PARTIALLY_DELIVERED records.
     */
    public int recoverPendingDeliveries() {
        if (!runningCheck.getAsBoolean()) {
            return 0;
        }
        int batchSize = getRecoveryBatchSize();
        long now = System.currentTimeMillis();
        List<RewardDelivery> recoverable = store.findRecoverableDeliveries(now, batchSize);
        int processed = 0;
        for (RewardDelivery delivery : recoverable) {
            if (!runningCheck.getAsBoolean()) {
                break;
            }
            if (delivery.requireOnline() && !isPlayerOnline(delivery.playerUuid())) {
                continue;
            }
            if (deliverDeliveryById(delivery.deliveryId()) == DeliveryOutcome.COMPLETED) {
                processed++;
            }
        }
        return processed;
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
            if (store.isSyncOnJoinQuit()) {
                store.reloadPlayer(uuid);
            }
            List<RewardDelivery> pending = store.findDeliveriesForPlayer(uuid, Set.of(
                    DeliveryStatus.PENDING, DeliveryStatus.PARTIALLY_DELIVERED, DeliveryStatus.RETRY_PENDING
            ));
            if (!pending.isEmpty()) {
                deliverQueuedRewards(player);
            }
        }
    }

    public void deliverQueuedRewards(Player player) {
        deliverQueuedRewards(player, null);
    }

    public void deliverQueuedRewards(Player player, IntConsumer callback) {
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

            // Ensure any unmigrated legacy queued items are persisted into the delivery state machine.
            if (record != null) {
                for (QueuedReward qr : record.getQueuedRewards()) {
                    store.enqueueDelivery(RewardDelivery.fromQueuedReward(uuid, playerName, qr));
                }
            }

            List<RewardDelivery> pending = store.findDeliveriesForPlayer(uuid, Set.of(
                    DeliveryStatus.PENDING, DeliveryStatus.PARTIALLY_DELIVERED, DeliveryStatus.RETRY_PENDING
            ));
            long now = System.currentTimeMillis();
            int delivered = 0;
            for (RewardDelivery delivery : pending) {
                if (!runningCheck.getAsBoolean() || !isPlayerOnline(uuid)) {
                    break;
                }
                if ((delivery.status() == DeliveryStatus.RETRY_PENDING
                        || delivery.status() == DeliveryStatus.PARTIALLY_DELIVERED)
                        && delivery.nextRetryAt() > now) {
                    continue;
                }
                if (deliverDeliveryById(delivery.deliveryId()) == DeliveryOutcome.COMPLETED) {
                    delivered++;
                }
            }

            if (callback != null) {
                callback.accept(delivered);
            }
        });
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

    public boolean dispatchAction(UUID uuid, String action, AtomicBoolean dispatchStarted) {
        if (action == null || action.isBlank()) {
            return true;
        }
        DeliveryAction synthetic = DeliveryAction.create("direct", 0, action);
        ActionExecutionResult res = actionExecutor.execute(uuid, resolveOnlineNameFallback(uuid), synthetic, action);
        dispatchStarted.set(true);
        return res.status() == ActionOutcomeStatus.SUCCESS;
    }

    public ActionExecutionResult executeGlobalConsoleAction(String command) {
        if (command == null || command.isBlank()) {
            return ActionExecutionResult.ok();
        }
        return actionExecutor.execute(null, "CONSOLE", DeliveryAction.create("guild_global", 0, command), command);
    }

    public boolean dispatchConsoleCommand(String command, AtomicBoolean dispatchStarted) {
        return dispatchOnGlobalRegion(
                () -> plugin.getServer().dispatchCommand(resolveCommandSender(), command),
                dispatchStarted,
                "global region scheduler to dispatch command"
        );
    }

    public void notifyPlayer(UUID uuid, String configEnabledPath, String message) {
        actionExecutor.notifyPlayer(uuid, configEnabledPath, message);
    }

    public void broadcastMessage(String broadcast) {
        actionExecutor.broadcastMessage(broadcast);
    }

    public static boolean containsItemAction(List<String> actions) {
        for (String action : actions) {
            if (action != null && action.startsWith(GuildMultiplierSettings.ITEM_ACTION_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    private String resolveTargetName(RewardDelivery delivery) {
        String onlineName = actionExecutor.resolveOnlineName(delivery.playerUuid());
        if (onlineName != null && !onlineName.isBlank()) {
            return onlineName;
        }
        if (delivery.playerName() != null && !delivery.playerName().isBlank() && !delivery.playerName().equals("Unknown")) {
            return delivery.playerName();
        }
        String stored = store.getLastKnownName(delivery.playerUuid());
        return (stored != null && !stored.isBlank()) ? stored : delivery.playerUuid().toString();
    }

    private String resolveOnlineNameFallback(UUID uuid) {
        String name = actionExecutor.resolveOnlineName(uuid);
        return name == null ? "Unknown" : name;
    }

    private boolean isPlayerOnline(UUID uuid) {
        return actionExecutor.isPlayerOnline(uuid);
    }

    private static List<DeliveryAction> buildActions(String deliveryId, List<String> commands) {
        List<DeliveryAction> out = new ArrayList<>(commands.size());
        for (int i = 0; i < commands.size(); i++) {
            out.add(DeliveryAction.create(deliveryId, i, commands.get(i)));
        }
        return out;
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

    private static String combineMessages(String primary, String secondary) {
        if (secondary == null || secondary.isBlank()) {
            return primary == null ? "" : primary;
        }
        if (primary == null || primary.isBlank()) {
            return secondary;
        }
        return primary + "\n" + secondary;
    }

    private long getDeliveryLeaseMillis() {
        return Math.max(10L, plugin.getConfig().getLong("processing.delivery.lease-seconds", 60L)) * 1000L;
    }

    private int getMaxRetryAttempts() {
        return Math.max(1, plugin.getConfig().getInt("processing.delivery.max-retry-attempts", 5));
    }

    private long computeBackoffMillis(int attemptNumber) {
        long baseMs = Math.max(1L, plugin.getConfig().getLong("processing.delivery.initial-retry-delay-seconds", 15L)) * 1000L;
        long maxMs = Math.max(baseMs, plugin.getConfig().getLong("processing.delivery.max-retry-delay-seconds", 300L) * 1000L);
        long shift = Math.max(0, Math.min(10, attemptNumber - 1));
        return Math.min(maxMs, baseMs * (1L << shift));
    }

    private int getRecoveryBatchSize() {
        return Math.max(1, plugin.getConfig().getInt("processing.delivery.recovery-batch-size", 25));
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

    private final class CanvasActionExecutor implements ActionExecutor {

        @Override
        public ActionExecutionResult execute(UUID uuid, String resolvedPlayerName, DeliveryAction action, String renderedCommand) {
            if (renderedCommand == null || renderedCommand.isBlank()) {
                return ActionExecutionResult.ok();
            }
            return switch (action.actionType()) {
                case NATIVE_ITEM -> grantNativeItem(uuid, renderedCommand.substring(GuildMultiplierSettings.ITEM_ACTION_PREFIX.length()));
                case VAULT_MONEY -> grantNativeMoney(uuid, renderedCommand.substring(GuildMultiplierSettings.MONEY_ACTION_PREFIX.length()), action.idempotencyKey());
                case CONSOLE_COMMAND -> executeConsoleCommand(renderedCommand);
            };
        }

        @Override
        public boolean isPlayerOnline(UUID playerUuid) {
            Player player = plugin.getServer().getPlayer(playerUuid);
            return player != null && player.isOnline();
        }

        @Override
        public String resolveOnlineName(UUID playerUuid) {
            Player player = plugin.getServer().getPlayer(playerUuid);
            return player != null ? player.getName() : null;
        }

        @Override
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

        @Override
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

        private ActionExecutionResult grantNativeItem(UUID uuid, String payload) {
            String[] parts = payload.split(":", 2);
            Material material = Material.matchMaterial(parts[0]);
            if (material == null || !material.isItem()) {
                return ActionExecutionResult.permanentFailure("Invalid item material '" + parts[0] + "'");
            }
            int totalAmount = 1;
            if (parts.length == 2) {
                try {
                    totalAmount = Math.max(1, Integer.parseInt(parts[1]));
                } catch (NumberFormatException exception) {
                    return ActionExecutionResult.permanentFailure("Invalid item amount '" + parts[1] + "'");
                }
            }

            Player player = plugin.getServer().getPlayer(uuid);
            if (player == null || !player.isOnline()) {
                return ActionExecutionResult.temporaryFailure("Player offline during item grant");
            }

            int finalAmount = totalAmount;
            if (plugin.getServer().isOwnedByCurrentRegion(player)) {
                boolean ok = giveItemsOnEntityThread(player, material, finalAmount);
                return ok ? ActionExecutionResult.ok() : ActionExecutionResult.temporaryFailure("Item grant failed");
            }

            AtomicBoolean dispatchStarted = new AtomicBoolean(false);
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
                return ActionExecutionResult.temporaryFailure("Entity scheduler retired before item grant");
            }
            try {
                boolean ok = awaitFuture(future, dispatchStarted, "entity scheduler for item grant");
                return ok ? ActionExecutionResult.ok() : ActionExecutionResult.temporaryFailure("Entity offline or grant returned false");
            } catch (RuntimeException exception) {
                return ActionExecutionResult.temporaryFailure(exception.getMessage());
            }
        }

        private ActionExecutionResult grantNativeMoney(UUID uuid, String rawAmount, String idempotencyKey) {
            if (economyHook == null || !economyHook.isEnabled()) {
                return ActionExecutionResult.temporaryFailure("Vault economy unavailable");
            }
            double amount;
            try {
                amount = Double.parseDouble(rawAmount.trim());
            } catch (NumberFormatException exception) {
                return ActionExecutionResult.permanentFailure("Invalid money amount '" + rawAmount + "'");
            }
            if (amount <= 0.0) {
                return ActionExecutionResult.ok();
            }

            var offlinePlayer = plugin.getServer().getOfflinePlayer(uuid);
            AtomicBoolean started = new AtomicBoolean(false);
            try {
                boolean ok = dispatchOnGlobalRegion(
                        () -> economyHook.deposit(offlinePlayer, amount, idempotencyKey),
                        started,
                        "global scheduler for Vault deposit"
                );
                return ok ? ActionExecutionResult.ok() : ActionExecutionResult.temporaryFailure("Vault deposit failed");
            } catch (RuntimeException exception) {
                return ActionExecutionResult.temporaryFailure(exception.getMessage());
            }
        }

        private ActionExecutionResult executeConsoleCommand(String command) {
            AtomicBoolean started = new AtomicBoolean(false);
            try {
                boolean ok = dispatchConsoleCommand(command, started);
                return ok ? ActionExecutionResult.ok()
                        : ActionExecutionResult.temporaryFailure("Console command returned false: " + command);
            } catch (RuntimeException exception) {
                return ActionExecutionResult.temporaryFailure("Command exception: " + exception.getMessage());
            }
        }

        private boolean giveItemsOnEntityThread(Player player, Material material, int amount) {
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
    }
}
