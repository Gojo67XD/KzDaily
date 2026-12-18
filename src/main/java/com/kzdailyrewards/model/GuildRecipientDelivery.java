package com.kzdailyrewards.model;

import java.util.List;
import java.util.UUID;

/**
 * Snapshot and delivery record for one recipient inside a persistent {@link GuildDistribution}.
 * Holds pre-rendered actions and notification strings so retries do not re-snapshot or re-roll randomness.
 */
public record GuildRecipientDelivery(
        String recipientId,
        String distributionId,
        UUID playerUuid,
        String playerName,
        String roleName,
        RecipientDeliveryStatus status,
        String deliveryId,
        List<String> actions,
        String message,
        boolean requireOnline,
        boolean countAsSeasonalKey,
        String bonusNotice,
        int attemptCount,
        String lastError,
        long updatedAt,
        long completedAt
) {

    public GuildRecipientDelivery {
        recipientId = recipientId == null ? "" : recipientId;
        distributionId = distributionId == null ? "" : distributionId;
        playerName = (playerName == null || playerName.isBlank()) ? "Unknown" : playerName;
        roleName = roleName == null ? "MEMBER" : roleName;
        status = status == null ? RecipientDeliveryStatus.PENDING : status;
        deliveryId = deliveryId == null ? "" : deliveryId;
        actions = actions == null ? List.of() : List.copyOf(actions);
        message = message == null ? "" : message;
        bonusNotice = bonusNotice == null ? "" : bonusNotice;
        attemptCount = Math.max(0, attemptCount);
        lastError = lastError == null ? "" : lastError;
    }
}
