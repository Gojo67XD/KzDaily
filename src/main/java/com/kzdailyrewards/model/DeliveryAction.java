package com.kzdailyrewards.model;

import com.kzdailyrewards.config.GuildMultiplierSettings;

/**
 * Persistent action record belonging to a {@link RewardDelivery}.
 */
public record DeliveryAction(
        String actionId,
        String deliveryId,
        int actionIndex,
        String commandOrDefinition,
        ActionType actionType,
        String idempotencyKey,
        ActionStatus status,
        int attemptCount,
        long lastAttemptAt,
        long completedAt,
        String lastError
) {

    public enum ActionType {
        NATIVE_ITEM,
        VAULT_MONEY,
        CONSOLE_COMMAND;

        public static ActionType classify(String commandOrDefinition) {
            if (commandOrDefinition != null) {
                if (commandOrDefinition.startsWith(GuildMultiplierSettings.ITEM_ACTION_PREFIX)) {
                    return NATIVE_ITEM;
                }
                if (commandOrDefinition.startsWith(GuildMultiplierSettings.MONEY_ACTION_PREFIX)) {
                    return VAULT_MONEY;
                }
            }
            return CONSOLE_COMMAND;
        }
    }

    public DeliveryAction {
        actionId = actionId == null ? "" : actionId;
        deliveryId = deliveryId == null ? "" : deliveryId;
        commandOrDefinition = commandOrDefinition == null ? "" : commandOrDefinition;
        actionType = actionType == null ? ActionType.classify(commandOrDefinition) : actionType;
        idempotencyKey = (idempotencyKey == null || idempotencyKey.isBlank()) ? actionId : idempotencyKey;
        status = status == null ? ActionStatus.PENDING : status;
        attemptCount = Math.max(0, attemptCount);
        lastError = lastError == null ? "" : lastError;
    }

    public static DeliveryAction create(String deliveryId, int index, String definition) {
        String actionId = deliveryId + "#a" + index;
        return new DeliveryAction(
                actionId,
                deliveryId,
                index,
                definition,
                ActionType.classify(definition),
                actionId,
                ActionStatus.PENDING,
                0,
                0L,
                0L,
                ""
        );
    }

    public DeliveryAction withOutcome(
            ActionStatus newStatus,
            int newAttemptCount,
            long attemptAt,
            long newCompletedAt,
            String error
    ) {
        return new DeliveryAction(
                actionId,
                deliveryId,
                actionIndex,
                commandOrDefinition,
                actionType,
                idempotencyKey,
                newStatus,
                newAttemptCount,
                attemptAt,
                newCompletedAt,
                error == null ? "" : error
        );
    }
}
