package com.kzdailyrewards.model;

/**
 * Persistent global command execution record for a {@link GuildDistribution}.
 */
public record GuildGlobalAction(
        String actionId,
        String distributionId,
        int actionIndex,
        String command,
        ActionStatus status,
        int attemptCount,
        long lastAttemptAt,
        long completedAt,
        String lastError
) {

    public GuildGlobalAction {
        actionId = actionId == null ? "" : actionId;
        distributionId = distributionId == null ? "" : distributionId;
        command = command == null ? "" : command;
        status = status == null ? ActionStatus.PENDING : status;
        attemptCount = Math.max(0, attemptCount);
        lastError = lastError == null ? "" : lastError;
    }

    public static GuildGlobalAction create(String distributionId, int index, String command) {
        return new GuildGlobalAction(
                distributionId + ":g" + index,
                distributionId,
                index,
                command,
                ActionStatus.PENDING,
                0,
                0L,
                0L,
                ""
        );
    }
}
