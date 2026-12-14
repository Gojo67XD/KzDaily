package com.kzdailyrewards.model;

import java.util.List;

public record QueuedReward(
        String claimId,
        String kind,
        int milestone,
        String rewardName,
        List<String> commands,
        String message,
        String broadcast,
        boolean countAsSeasonalKey,
        long createdAt
) {

    public QueuedReward {
        commands = commands == null ? List.of() : List.copyOf(commands);
        rewardName = rewardName == null ? "" : rewardName;
        message = message == null ? "" : message;
        broadcast = broadcast == null ? "" : broadcast;
    }

    public boolean isReferral() {
        return "referral".equalsIgnoreCase(kind);
    }

    public boolean isGuild() {
        return "guild".equalsIgnoreCase(kind);
    }
}
