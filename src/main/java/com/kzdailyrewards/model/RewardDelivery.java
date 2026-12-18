package com.kzdailyrewards.model;

import java.util.List;
import java.util.UUID;

/**
 * Persistent top-level reward delivery record with lease ownership and crash-recovery metadata.
 */
public record RewardDelivery(
        String deliveryId,
        UUID playerUuid,
        String playerName,
        String kind,
        int milestone,
        String rewardId,
        String rewardName,
        boolean requireOnline,
        boolean countAsSeasonalKey,
        String message,
        String broadcast,
        long createdAt,
        long updatedAt,
        int attemptCount,
        long nextRetryAt,
        DeliveryStatus status,
        String processingServer,
        long leaseExpiresAt,
        long fencingToken,
        String lastError,
        long completedAt,
        List<DeliveryAction> actions
) {

    public RewardDelivery {
        deliveryId = deliveryId == null ? "" : deliveryId;
        playerName = (playerName == null || playerName.isBlank()) ? "Unknown" : playerName;
        kind = (kind == null || kind.isBlank()) ? "streak" : kind;
        rewardId = (rewardId == null || rewardId.isBlank()) ? (kind + ":" + milestone) : rewardId;
        rewardName = rewardName == null ? "" : rewardName;
        message = message == null ? "" : message;
        broadcast = broadcast == null ? "" : broadcast;
        attemptCount = Math.max(0, attemptCount);
        status = status == null ? DeliveryStatus.PENDING : status;
        processingServer = processingServer == null ? "" : processingServer;
        fencingToken = Math.max(0L, fencingToken);
        lastError = lastError == null ? "" : lastError;
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    public static RewardDelivery fromQueuedReward(UUID uuid, String playerName, QueuedReward qr) {
        long now = qr.createdAt() > 0L ? qr.createdAt() : System.currentTimeMillis();
        String id = qr.claimId();
        List<String> cmds = qr.commands();
        List<DeliveryAction> actions = new java.util.ArrayList<>(cmds.size());
        for (int i = 0; i < cmds.size(); i++) {
            actions.add(DeliveryAction.create(id, i, cmds.get(i)));
        }
        return new RewardDelivery(
                id,
                uuid,
                playerName,
                qr.kind(),
                qr.milestone(),
                qr.kind() + ":" + qr.milestone(),
                qr.rewardName(),
                true,
                qr.countAsSeasonalKey(),
                qr.message(),
                qr.broadcast(),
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
    }

    public QueuedReward toQueuedReward() {
        List<String> cmds = actions.stream().map(DeliveryAction::commandOrDefinition).toList();
        return new QueuedReward(
                deliveryId,
                kind,
                milestone,
                rewardName,
                cmds,
                message,
                broadcast,
                countAsSeasonalKey,
                createdAt
        );
    }

    public boolean isReferral() {
        return "referral".equalsIgnoreCase(kind);
    }

    public boolean isGuild() {
        return "guild".equalsIgnoreCase(kind);
    }

    public RewardDelivery withActions(List<DeliveryAction> updatedActions) {
        return new RewardDelivery(
                deliveryId,
                playerUuid,
                playerName,
                kind,
                milestone,
                rewardId,
                rewardName,
                requireOnline,
                countAsSeasonalKey,
                message,
                broadcast,
                createdAt,
                updatedAt,
                attemptCount,
                nextRetryAt,
                status,
                processingServer,
                leaseExpiresAt,
                fencingToken,
                lastError,
                completedAt,
                updatedActions
        );
    }
}
