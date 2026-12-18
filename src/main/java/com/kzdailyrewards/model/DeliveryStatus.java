package com.kzdailyrewards.model;

/**
 * Persistent lifecycle states for a queued/tracked reward delivery.
 *
 * <p>Valid transitions:
 * <ul>
 *   <li>{@code PENDING -> PROCESSING, RETRY_PENDING, COMPLETED, FAILED}</li>
 *   <li>{@code PROCESSING -> PARTIALLY_DELIVERED, RETRY_PENDING, COMPLETED, FAILED}</li>
 *   <li>{@code PARTIALLY_DELIVERED -> PROCESSING, RETRY_PENDING, COMPLETED, FAILED}</li>
 *   <li>{@code RETRY_PENDING -> PROCESSING, FAILED} (or {@code RETRY_PENDING} on explicit recovery reset)</li>
 *   <li>{@code COMPLETED -> (terminal, no transitions permitted)}</li>
 *   <li>{@code FAILED -> RETRY_PENDING} only when {@code explicitRecovery == true} (never directly to {@code COMPLETED})</li>
 * </ul>
 */
public enum DeliveryStatus {
    PENDING,
    PROCESSING,
    PARTIALLY_DELIVERED,
    RETRY_PENDING,
    COMPLETED,
    FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }

    public boolean isPendingForPlayer() {
        return this == PENDING || this == PROCESSING || this == PARTIALLY_DELIVERED || this == RETRY_PENDING;
    }

    public boolean canTransitionTo(DeliveryStatus target, boolean explicitRecovery) {
        if (target == null) {
            return false;
        }
        return switch (this) {
            case PENDING -> target == PROCESSING || target == RETRY_PENDING || target == COMPLETED || target == FAILED
                    || (explicitRecovery && target == PENDING);
            case PROCESSING -> target == PARTIALLY_DELIVERED || target == RETRY_PENDING || target == COMPLETED || target == FAILED
                    || (explicitRecovery && target == PROCESSING);
            case PARTIALLY_DELIVERED -> target == PROCESSING || target == RETRY_PENDING || target == COMPLETED || target == FAILED;
            case RETRY_PENDING -> target == PROCESSING || target == COMPLETED || target == FAILED
                    || (explicitRecovery && target == RETRY_PENDING);
            case COMPLETED -> false;
            case FAILED -> explicitRecovery && (target == RETRY_PENDING || target == PENDING);
        };
    }

    public static DeliveryStatus fromString(String raw, DeliveryStatus fallback) {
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
