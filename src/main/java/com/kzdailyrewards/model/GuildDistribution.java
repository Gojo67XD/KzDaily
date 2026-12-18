package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.List;

/**
 * Persistent guild reward distribution ledger capturing snapshotted recipients and global actions.
 */
public record GuildDistribution(
        String distributionId,
        long guildId,
        String guildName,
        String rewardId,
        String rewardName,
        LocalDate rewardDate,
        int milestone,
        int guildStreak,
        int guildSize,
        int qualifiedMembersCount,
        int goalCount,
        String leaderName,
        String broadcast,
        String webhookEventKey,
        long createdAt,
        long updatedAt,
        DistributionStatus status,
        int totalRecipients,
        int successfulRecipients,
        int failedRecipients,
        int pendingRecipients,
        ActionStatus globalCommandStatus,
        boolean rewardsGrantedAccounted,
        boolean broadcastSent,
        boolean webhookSent,
        String lastError,
        long completedAt,
        List<GuildRecipientDelivery> recipients,
        List<GuildGlobalAction> globalActions
) {

    public GuildDistribution {
        distributionId = distributionId == null ? "" : distributionId;
        guildName = (guildName == null || guildName.isBlank()) ? ("Guild#" + guildId) : guildName;
        rewardId = rewardId == null ? "" : rewardId;
        rewardName = rewardName == null ? "" : rewardName;
        leaderName = leaderName == null ? "Unknown" : leaderName;
        broadcast = broadcast == null ? "" : broadcast;
        webhookEventKey = webhookEventKey == null ? "" : webhookEventKey;
        status = status == null ? DistributionStatus.PENDING : status;
        globalCommandStatus = globalCommandStatus == null ? ActionStatus.PENDING : globalCommandStatus;
        lastError = lastError == null ? "" : lastError;
        recipients = recipients == null ? List.of() : List.copyOf(recipients);
        globalActions = globalActions == null ? List.of() : List.copyOf(globalActions);
    }

    public GuildDistribution withChildren(
            List<GuildRecipientDelivery> newRecipients,
            List<GuildGlobalAction> newGlobalActions
    ) {
        return new GuildDistribution(
                distributionId,
                guildId,
                guildName,
                rewardId,
                rewardName,
                rewardDate,
                milestone,
                guildStreak,
                guildSize,
                qualifiedMembersCount,
                goalCount,
                leaderName,
                broadcast,
                webhookEventKey,
                createdAt,
                updatedAt,
                status,
                totalRecipients,
                successfulRecipients,
                failedRecipients,
                pendingRecipients,
                globalCommandStatus,
                rewardsGrantedAccounted,
                broadcastSent,
                webhookSent,
                lastError,
                completedAt,
                newRecipients,
                newGlobalActions
        );
    }
}
