package com.kzdailyrewards.model;

/**
 * Persistent delivery status for a single recipient inside a {@link GuildDistribution}.
 */
public enum RecipientDeliveryStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    RETRY_PENDING,
    FAILED,
    SKIPPED;

    public boolean isFinished() {
        return this == COMPLETED || this == SKIPPED;
    }

    public static RecipientDeliveryStatus fromString(String raw, RecipientDeliveryStatus fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
