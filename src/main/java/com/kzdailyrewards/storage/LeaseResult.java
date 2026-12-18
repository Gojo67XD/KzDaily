package com.kzdailyrewards.storage;

/**
 * Ownership and monotonic fencing result for distributed claim locks / leases.
 */
public record LeaseResult(
        boolean acquired,
        String lockKey,
        String ownerServer,
        String ownershipToken,
        long fencingToken,
        long acquiredAt,
        long heartbeatAt,
        long expiresAt,
        String status
) {

    public LeaseResult {
        lockKey = lockKey == null ? "" : lockKey;
        ownerServer = ownerServer == null ? "" : ownerServer;
        ownershipToken = ownershipToken == null ? "" : ownershipToken;
        status = status == null ? "NONE" : status;
    }

    public static LeaseResult failed(String lockKey) {
        return new LeaseResult(false, lockKey, "", "", 0L, 0L, 0L, 0L, "NOT_ACQUIRED");
    }

    public boolean isValidAt(long nowMillis) {
        return acquired && "ACTIVE".equals(status) && (expiresAt == 0L || expiresAt >= nowMillis);
    }
}
