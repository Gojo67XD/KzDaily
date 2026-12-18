package com.kzdailyrewards.model;

/**
 * Persistent lifecycle status for an overall guild reward distribution.
 */
public enum DistributionStatus {
    PENDING,
    PROCESSING,
    PARTIALLY_FAILED,
    RETRY_PENDING,
    COMPLETED,
    FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }

    public static DistributionStatus fromString(String raw, DistributionStatus fallback) {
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
