package com.kzdailyrewards.storage;

/**
 * Explicit distributed coordination and transactional guarantees provided by a storage backend.
 */
public enum LockingCapability {

    /**
     * ACID atomic transactions and cross-server row/document locking (MySQL, MariaDB, PostgreSQL, Replica-Set MongoDB).
     */
    DISTRIBUTED_ATOMIC(true, true, "ACID cross-server atomic claim locks, fenced leases, and delivery ownership"),

    /**
     * ACID atomic locking within a single host filesystem (SQLite WAL). Not safe across separate hosts/NFS.
     */
    LOCAL_HOST_SQLITE(true, false, "ACID atomic locks/leases within a single host filesystem (SQLite WAL); not safe across remote hosts"),

    /**
     * Single-JVM memory-backed locking with local YAML file snapshots. Never multi-server safe.
     */
    SINGLE_PROCESS_ONLY(false, false, "Single-JVM process only (YAML); concurrent servers will cause data loss or duplication"),

    /**
     * Append-only/ReplacingMergeTree analytics engine lacking ACID row locks, transactions, or CAS (ClickHouse).
     */
    UNSUPPORTED_MULTI_SERVER(false, false, "ClickHouse lacks ACID transactions and atomic row locks; multi-server coordination is unsupported");

    private final boolean supportsAtomicLeases;
    private final boolean supportsMultiServerCluster;
    private final String description;

    LockingCapability(boolean supportsAtomicLeases, boolean supportsMultiServerCluster, String description) {
        this.supportsAtomicLeases = supportsAtomicLeases;
        this.supportsMultiServerCluster = supportsMultiServerCluster;
        this.description = description;
    }

    public boolean supportsAtomicLeases() {
        return supportsAtomicLeases;
    }

    public boolean supportsMultiServerCluster() {
        return supportsMultiServerCluster;
    }

    public String getDescription() {
        return description;
    }
}
