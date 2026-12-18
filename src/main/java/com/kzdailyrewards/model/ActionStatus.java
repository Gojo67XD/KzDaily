package com.kzdailyrewards.model;

/**
 * Persistent execution state for an individual reward action (item grant, Vault deposit, or console command).
 *
 * <p>Valid transitions:
 * <ul>
 *   <li>{@code PENDING -> COMPLETED, RETRY_PENDING, FAILED}</li>
 *   <li>{@code RETRY_PENDING -> COMPLETED, RETRY_PENDING, FAILED}</li>
 *   <li>{@code COMPLETED -> (terminal, never re-executed)}</li>
 *   <li>{@code FAILED -> RETRY_PENDING} only via explicit administrative recovery</li>
 * </ul>
 */
public enum ActionStatus {
    PENDING,
    COMPLETED,
    RETRY_PENDING,
    FAILED;

    public boolean canTransitionTo(ActionStatus target, boolean explicitRecovery) {
        if (target == null) {
            return false;
        }
        return switch (this) {
            case PENDING, RETRY_PENDING -> target == COMPLETED || target == RETRY_PENDING || target == FAILED;
            case COMPLETED -> false;
            case FAILED -> explicitRecovery && (target == RETRY_PENDING || target == PENDING);
        };
    }

    public static ActionStatus fromString(String raw, ActionStatus fallback) {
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
