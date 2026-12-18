package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.RewardDelivery;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Relational persistence helper for tracked reward deliveries, per-action statuses, and idempotency keys.
 */
final class SqlDeliveryRepository {

    private final StorageType type;
    private final String deliveriesTable;
    private final String actionsTable;
    private final String idempotencyTable;
    private final String playersTable;
    private final String queuedTable;

    SqlDeliveryRepository(StorageType type, String prefix) {
        this.type = type;
        this.deliveriesTable = prefix + "deliveries";
        this.actionsTable = prefix + "delivery_actions";
        this.idempotencyTable = prefix + "idempotency_keys";
        this.playersTable = prefix + "players";
        this.queuedTable = prefix + "queued_rewards";
    }

    void createTables(Connection conn, Statement stmt) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            stmt.execute("CREATE TABLE IF NOT EXISTS " + deliveriesTable + " ("
                    + "delivery_id String, player_uuid String, player_name String, kind String, "
                    + "milestone Int32, reward_id String, reward_name String, require_online UInt8, "
                    + "count_as_key UInt8, message String, broadcast String, created_at Int64, "
                    + "updated_at Int64, attempt_count Int32, next_retry_at Int64, status String, "
                    + "processing_server String, lease_expires_at Int64, fencing_token Int64, "
                    + "last_error String, completed_at Int64"
                    + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY delivery_id");
            stmt.execute("CREATE TABLE IF NOT EXISTS " + actionsTable + " ("
                    + "action_id String, delivery_id String, action_index Int32, command_def String, "
                    + "action_type String, idempotency_key String, status String, attempt_count Int32, "
                    + "last_attempt_at Int64, completed_at Int64, last_error String, updated_at Int64"
                    + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (delivery_id, action_index, action_id)");
            stmt.execute("CREATE TABLE IF NOT EXISTS " + idempotencyTable + " ("
                    + "idem_key String, category String, created_at Int64"
                    + ") ENGINE = ReplacingMergeTree(created_at) ORDER BY idem_key");
            return;
        }

        stmt.execute("CREATE TABLE IF NOT EXISTS " + deliveriesTable + " ("
                + "delivery_id VARCHAR(160) PRIMARY KEY, "
                + "player_uuid VARCHAR(36) NOT NULL, "
                + "player_name VARCHAR(64) NOT NULL, "
                + "kind VARCHAR(32) NOT NULL, "
                + "milestone INT NOT NULL DEFAULT 0, "
                + "reward_id VARCHAR(160) NOT NULL, "
                + "reward_name VARCHAR(160) NOT NULL, "
                + "require_online BOOLEAN NOT NULL, "
                + "count_as_key BOOLEAN NOT NULL, "
                + "message TEXT NOT NULL, "
                + "broadcast TEXT NOT NULL, "
                + "created_at BIGINT NOT NULL, "
                + "updated_at BIGINT NOT NULL, "
                + "attempt_count INT NOT NULL DEFAULT 0, "
                + "next_retry_at BIGINT NOT NULL DEFAULT 0, "
                + "status VARCHAR(32) NOT NULL DEFAULT 'PENDING', "
                + "processing_server VARCHAR(64) NOT NULL DEFAULT '', "
                + "lease_expires_at BIGINT NOT NULL DEFAULT 0, "
                + "fencing_token BIGINT NOT NULL DEFAULT 0, "
                + "last_error TEXT NOT NULL, "
                + "completed_at BIGINT NOT NULL DEFAULT 0)");

        stmt.execute("CREATE TABLE IF NOT EXISTS " + actionsTable + " ("
                + "action_id VARCHAR(192) PRIMARY KEY, "
                + "delivery_id VARCHAR(160) NOT NULL, "
                + "action_index INT NOT NULL, "
                + "command_def TEXT NOT NULL, "
                + "action_type VARCHAR(24) NOT NULL, "
                + "idempotency_key VARCHAR(192) NOT NULL, "
                + "status VARCHAR(24) NOT NULL DEFAULT 'PENDING', "
                + "attempt_count INT NOT NULL DEFAULT 0, "
                + "last_attempt_at BIGINT NOT NULL DEFAULT 0, "
                + "completed_at BIGINT NOT NULL DEFAULT 0, "
                + "last_error TEXT NOT NULL)");

        stmt.execute("CREATE TABLE IF NOT EXISTS " + idempotencyTable + " ("
                + "idem_key VARCHAR(192) PRIMARY KEY, "
                + "category VARCHAR(32) NOT NULL, "
                + "created_at BIGINT NOT NULL)");

        SqlDialectHelper.ensureIndex(conn, stmt, type, deliveriesTable,
                "idx_" + deliveriesTable + "_player_status", "player_uuid, status", false);
        SqlDialectHelper.ensureIndex(conn, stmt, type, deliveriesTable,
                "idx_" + deliveriesTable + "_status_lease", "status, lease_expires_at", false);
        SqlDialectHelper.ensureIndex(conn, stmt, type, deliveriesTable,
                "idx_" + deliveriesTable + "_status_retry", "status, next_retry_at", false);
        SqlDialectHelper.ensureIndex(conn, stmt, type, actionsTable,
                "uq_" + actionsTable + "_del_idx", "delivery_id, action_index", true);
    }

    QueueResult enqueueDelivery(DataSource ds, RewardDelivery delivery) throws SQLException {
        if (delivery == null || delivery.deliveryId().isBlank() || delivery.playerUuid() == null) {
            return QueueResult.storageError("", "Invalid delivery payload (missing id or player UUID)");
        }
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<RewardDelivery> existing = loadDelivery(conn, delivery.deliveryId());
                if (existing.isPresent()) {
                    return QueueResult.alreadyExists(delivery.deliveryId(), existing.get());
                }
                insertDeliveryAndActions(conn, delivery, false);
                return QueueResult.success(delivery.deliveryId());
            }

            final QueueResult[] outcome = new QueueResult[1];
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                ensurePlayerStubExists(conn, delivery.playerUuid(), delivery.playerName(), delivery.createdAt());
                boolean inserted = insertDeliveryIgnore(conn, delivery);
                if (!inserted) {
                    RewardDelivery existing = loadDelivery(conn, delivery.deliveryId()).orElse(null);
                    outcome[0] = QueueResult.alreadyExists(delivery.deliveryId(), existing);
                    return;
                }
                insertActionsIgnore(conn, delivery.actions(), delivery.updatedAt());
                outcome[0] = QueueResult.success(delivery.deliveryId());
            });
            return outcome[0];
        }
    }

    Optional<RewardDelivery> loadDelivery(DataSource ds, String deliveryId) throws SQLException {
        if (deliveryId == null || deliveryId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = ds.getConnection()) {
            return loadDelivery(conn, deliveryId);
        }
    }

    private Optional<RewardDelivery> loadDelivery(Connection conn, String deliveryId) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT * FROM " + deliveriesTable + mod + " WHERE delivery_id = ?")) {
            stmt.setString(1, deliveryId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                RewardDelivery base = readDeliveryRow(rs);
                if (base == null) {
                    return Optional.empty();
                }
                List<DeliveryAction> actions = loadActions(conn, deliveryId);
                return Optional.of(base.withActions(actions));
            }
        }
    }

    List<RewardDelivery> findDeliveriesForPlayer(DataSource ds, UUID playerUuid, Set<DeliveryStatus> statuses) throws SQLException {
        if (playerUuid == null) {
            return List.of();
        }
        String mod = SqlDialectHelper.finalMod(type);
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT * FROM " + deliveriesTable + mod + " WHERE player_uuid = ? ORDER BY created_at ASC")) {
            stmt.setString(1, playerUuid.toString());
            List<RewardDelivery> out = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    RewardDelivery row = readDeliveryRow(rs);
                    if (row != null && (statuses == null || statuses.isEmpty() || statuses.contains(row.status()))) {
                        out.add(row.withActions(loadActions(conn, row.deliveryId())));
                    }
                }
            }
            return out;
        }
    }

    List<RewardDelivery> findRecoverableDeliveries(DataSource ds, long nowMillis, int limit) throws SQLException {
        int maxRows = Math.max(1, limit);
        String mod = SqlDialectHelper.finalMod(type);
        String sql = "SELECT * FROM " + deliveriesTable + mod
                + " WHERE status IN ('PENDING', 'PARTIALLY_DELIVERED', 'RETRY_PENDING', 'PROCESSING') "
                + "ORDER BY created_at ASC";
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            List<RewardDelivery> out = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next() && out.size() < maxRows) {
                    RewardDelivery row = readDeliveryRow(rs);
                    if (row == null) {
                        continue;
                    }
                    boolean eligible = switch (row.status()) {
                        case PENDING -> true;
                        case PARTIALLY_DELIVERED, RETRY_PENDING -> row.nextRetryAt() <= nowMillis;
                        case PROCESSING -> row.leaseExpiresAt() < nowMillis;
                        default -> false;
                    };
                    if (eligible) {
                        out.add(row.withActions(loadActions(conn, row.deliveryId())));
                    }
                }
            }
            return out;
        }
    }

    Optional<RewardDelivery> tryClaimDelivery(
            DataSource ds,
            String deliveryId,
            String serverId,
            long leaseDurationMillis
    ) throws SQLException {
        if (deliveryId == null || deliveryId.isBlank() || serverId == null || serverId.isBlank()) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        long expiresAt = now + Math.max(5_000L, leaseDurationMillis);

        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<RewardDelivery> existingOpt = loadDelivery(conn, deliveryId);
                if (existingOpt.isEmpty()) {
                    return Optional.empty();
                }
                RewardDelivery existing = existingOpt.get();
                if (!existing.status().canTransitionTo(DeliveryStatus.PROCESSING, false)
                        && !(existing.status() == DeliveryStatus.PROCESSING && existing.leaseExpiresAt() < now)) {
                    return Optional.empty();
                }
                if ((existing.status() == DeliveryStatus.RETRY_PENDING || existing.status() == DeliveryStatus.PARTIALLY_DELIVERED)
                        && existing.nextRetryAt() > now) {
                    return Optional.empty();
                }
                long nextFence = existing.fencingToken() + 1L;
                RewardDelivery claimed = new RewardDelivery(
                        existing.deliveryId(), existing.playerUuid(), existing.playerName(), existing.kind(),
                        existing.milestone(), existing.rewardId(), existing.rewardName(), existing.requireOnline(),
                        existing.countAsSeasonalKey(), existing.message(), existing.broadcast(), existing.createdAt(),
                        now, existing.attemptCount(), existing.nextRetryAt(), DeliveryStatus.PROCESSING,
                        serverId, expiresAt, nextFence, existing.lastError(), existing.completedAt(), existing.actions()
                );
                insertDeliveryRowClickHouse(conn, claimed);
                return Optional.of(claimed);
            }

            AtomicReference<Optional<RewardDelivery>> result = new AtomicReference<>(Optional.empty());
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                String claimSql = "UPDATE " + deliveriesTable
                        + " SET status = 'PROCESSING', processing_server = ?, lease_expires_at = ?, "
                        + "fencing_token = fencing_token + 1, updated_at = ? "
                        + "WHERE delivery_id = ? AND ("
                        + "status = 'PENDING' "
                        + "OR (status IN ('PARTIALLY_DELIVERED', 'RETRY_PENDING') AND next_retry_at <= ?) "
                        + "OR (status = 'PROCESSING' AND lease_expires_at < ?)"
                        + ")";
                int updated;
                try (PreparedStatement stmt = conn.prepareStatement(claimSql)) {
                    stmt.setString(1, serverId);
                    stmt.setLong(2, expiresAt);
                    stmt.setLong(3, now);
                    stmt.setString(4, deliveryId);
                    stmt.setLong(5, now);
                    stmt.setLong(6, now);
                    updated = stmt.executeUpdate();
                }
                if (updated == 1) {
                    Optional<RewardDelivery> loaded = loadDelivery(conn, deliveryId);
                    if (loaded.isPresent() && serverId.equals(loaded.get().processingServer())) {
                        result.set(loaded);
                    }
                }
            });
            return result.get();
        }
    }

    boolean updateDeliveryAction(
            DataSource ds,
            String deliveryId,
            long expectedFencingToken,
            DeliveryAction action
    ) throws SQLException {
        if (deliveryId == null || action == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                insertActionRowClickHouse(conn, action, now);
                return true;
            }
            final boolean[] ok = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                // Verify delivery lease is still held at expected fencing token.
                try (PreparedStatement check = conn.prepareStatement(
                        "SELECT status, fencing_token FROM " + deliveriesTable + " WHERE delivery_id = ?")) {
                    check.setString(1, deliveryId);
                    try (ResultSet rs = check.executeQuery()) {
                        if (!rs.next()) {
                            return;
                        }
                        if (!"PROCESSING".equals(rs.getString("status"))
                                || rs.getLong("fencing_token") != expectedFencingToken) {
                            return;
                        }
                    }
                }
                // Never revert an already COMPLETED action.
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE " + actionsTable
                                + " SET status = ?, attempt_count = ?, last_attempt_at = ?, completed_at = ?, last_error = ? "
                                + "WHERE action_id = ? AND delivery_id = ? AND status <> 'COMPLETED'")) {
                    stmt.setString(1, action.status().name());
                    stmt.setInt(2, action.attemptCount());
                    stmt.setLong(3, action.lastAttemptAt());
                    stmt.setLong(4, action.completedAt());
                    stmt.setString(5, truncateError(action.lastError()));
                    stmt.setString(6, action.actionId());
                    stmt.setString(7, deliveryId);
                    ok[0] = stmt.executeUpdate() == 1;
                }
                if (ok[0] && action.status() == ActionStatus.COMPLETED) {
                    insertIdempotencyIgnore(conn, action.idempotencyKey(), "ACTION", now);
                }
            });
            return ok[0];
        }
    }

    boolean updateDeliveryState(
            DataSource ds,
            String deliveryId,
            long expectedFencingToken,
            DeliveryStatus expectedCurrent,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String processingServer,
            long leaseExpiresAt,
            String lastError,
            long completedAt
    ) throws SQLException {
        if (deliveryId == null || expectedCurrent == null || nextStatus == null) {
            return false;
        }
        if (!expectedCurrent.canTransitionTo(nextStatus, false)) {
            return false;
        }
        long now = System.currentTimeMillis();
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<RewardDelivery> curOpt = loadDelivery(conn, deliveryId);
                if (curOpt.isEmpty() || curOpt.get().status() != expectedCurrent
                        || curOpt.get().fencingToken() != expectedFencingToken) {
                    return false;
                }
                RewardDelivery cur = curOpt.get();
                RewardDelivery next = new RewardDelivery(
                        cur.deliveryId(), cur.playerUuid(), cur.playerName(), cur.kind(), cur.milestone(),
                        cur.rewardId(), cur.rewardName(), cur.requireOnline(), cur.countAsSeasonalKey(),
                        cur.message(), cur.broadcast(), cur.createdAt(), now, attemptCount, nextRetryAt,
                        nextStatus, processingServer, leaseExpiresAt, expectedFencingToken,
                        truncateError(lastError), completedAt, cur.actions()
                );
                insertDeliveryRowClickHouse(conn, next);
                return true;
            }

            final boolean[] ok = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                String sql = "UPDATE " + deliveriesTable
                        + " SET status = ?, attempt_count = ?, next_retry_at = ?, processing_server = ?, "
                        + "lease_expires_at = ?, last_error = ?, completed_at = ?, updated_at = ? "
                        + "WHERE delivery_id = ? AND status = ? AND fencing_token = ?";
                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    stmt.setString(1, nextStatus.name());
                    stmt.setInt(2, attemptCount);
                    stmt.setLong(3, nextRetryAt);
                    stmt.setString(4, processingServer == null ? "" : processingServer);
                    stmt.setLong(5, leaseExpiresAt);
                    stmt.setString(6, truncateError(lastError));
                    stmt.setLong(7, completedAt);
                    stmt.setLong(8, now);
                    stmt.setString(9, deliveryId);
                    stmt.setString(10, expectedCurrent.name());
                    stmt.setLong(11, expectedFencingToken);
                    ok[0] = stmt.executeUpdate() == 1;
                }
                if (ok[0] && nextStatus == DeliveryStatus.COMPLETED) {
                    try (PreparedStatement delLegacy = conn.prepareStatement(
                            "DELETE FROM " + queuedTable + " WHERE claim_id = ?")) {
                        delLegacy.setString(1, deliveryId);
                        delLegacy.executeUpdate();
                    }
                }
            });
            return ok[0];
        }
    }

    boolean releaseDeliveryLease(
            DataSource ds,
            String deliveryId,
            String serverId,
            long expectedFencingToken,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String lastError
    ) throws SQLException {
        return updateDeliveryState(
                ds,
                deliveryId,
                expectedFencingToken,
                DeliveryStatus.PROCESSING,
                nextStatus,
                attemptCount,
                nextRetryAt,
                "",
                0L,
                lastError,
                nextStatus == DeliveryStatus.COMPLETED ? System.currentTimeMillis() : 0L
        );
    }

    boolean adminRecoverDelivery(DataSource ds, String deliveryId, String operator) throws SQLException {
        if (deliveryId == null || deliveryId.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        String auditNote = "Manual recovery queued by " + (operator == null ? "CONSOLE" : operator);
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<RewardDelivery> opt = loadDelivery(conn, deliveryId);
                if (opt.isEmpty() || opt.get().status() == DeliveryStatus.COMPLETED) {
                    return false;
                }
                RewardDelivery d = opt.get();
                if (!d.status().canTransitionTo(DeliveryStatus.RETRY_PENDING, true)) {
                    return false;
                }
                List<DeliveryAction> resetActions = new ArrayList<>(d.actions().size());
                for (DeliveryAction a : d.actions()) {
                    if (a.status() == ActionStatus.FAILED || a.status() == ActionStatus.RETRY_PENDING) {
                        DeliveryAction ra = a.withOutcome(ActionStatus.RETRY_PENDING, a.attemptCount(), a.lastAttemptAt(), 0L, auditNote);
                        insertActionRowClickHouse(conn, ra, now);
                        resetActions.add(ra);
                    } else {
                        resetActions.add(a);
                    }
                }
                RewardDelivery updated = new RewardDelivery(
                        d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                        d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                        d.message(), d.broadcast(), d.createdAt(), now, 0, now,
                        DeliveryStatus.RETRY_PENDING, "", 0L, d.fencingToken() + 1L, auditNote, 0L, resetActions
                );
                insertDeliveryRowClickHouse(conn, updated);
                return true;
            }

            final boolean[] ok = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                Optional<RewardDelivery> opt = loadDelivery(conn, deliveryId);
                if (opt.isEmpty()) {
                    return;
                }
                DeliveryStatus curStatus = opt.get().status();
                if (curStatus == DeliveryStatus.COMPLETED || !curStatus.canTransitionTo(DeliveryStatus.RETRY_PENDING, true)) {
                    return;
                }
                // Never reset already COMPLETED actions!
                try (PreparedStatement act = conn.prepareStatement(
                        "UPDATE " + actionsTable
                                + " SET status = 'RETRY_PENDING', last_error = ? "
                                + "WHERE delivery_id = ? AND status = 'FAILED'")) {
                    act.setString(1, auditNote);
                    act.setString(2, deliveryId);
                    act.executeUpdate();
                }
                try (PreparedStatement del = conn.prepareStatement(
                        "UPDATE " + deliveriesTable
                                + " SET status = 'RETRY_PENDING', attempt_count = 0, next_retry_at = ?, "
                                + "processing_server = '', lease_expires_at = 0, fencing_token = fencing_token + 1, "
                                + "last_error = ?, updated_at = ? "
                                + "WHERE delivery_id = ? AND status <> 'COMPLETED'")) {
                    del.setLong(1, now);
                    del.setString(2, auditNote);
                    del.setLong(3, now);
                    del.setString(4, deliveryId);
                    ok[0] = del.executeUpdate() == 1;
                }
            });
            return ok[0];
        }
    }

    boolean adminCancelDelivery(DataSource ds, String deliveryId, String operator, String reason) throws SQLException {
        if (deliveryId == null || deliveryId.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        String auditNote = "CANCELLED by " + (operator == null ? "CONSOLE" : operator)
                + (reason == null || reason.isBlank() ? "" : ": " + reason);
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<RewardDelivery> opt = loadDelivery(conn, deliveryId);
                if (opt.isEmpty() || opt.get().status() == DeliveryStatus.COMPLETED || opt.get().status() == DeliveryStatus.FAILED) {
                    return false;
                }
                RewardDelivery d = opt.get();
                RewardDelivery updated = new RewardDelivery(
                        d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                        d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                        d.message(), d.broadcast(), d.createdAt(), now, d.attemptCount(), 0L,
                        DeliveryStatus.FAILED, "", 0L, d.fencingToken() + 1L, auditNote, 0L, d.actions()
                );
                insertDeliveryRowClickHouse(conn, updated);
                return true;
            }

            final boolean[] ok = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                try (PreparedStatement act = conn.prepareStatement(
                        "UPDATE " + actionsTable
                                + " SET status = 'FAILED', last_error = ? "
                                + "WHERE delivery_id = ? AND status <> 'COMPLETED'")) {
                    act.setString(1, truncateError(auditNote));
                    act.setString(2, deliveryId);
                    act.executeUpdate();
                }
                try (PreparedStatement del = conn.prepareStatement(
                        "UPDATE " + deliveriesTable
                                + " SET status = 'FAILED', processing_server = '', lease_expires_at = 0, "
                                + "fencing_token = fencing_token + 1, last_error = ?, updated_at = ? "
                                + "WHERE delivery_id = ? AND status NOT IN ('COMPLETED', 'FAILED')")) {
                    del.setString(1, truncateError(auditNote));
                    del.setLong(2, now);
                    del.setString(3, deliveryId);
                    ok[0] = del.executeUpdate() == 1;
                }
            });
            return ok[0];
        }
    }

    Map<DeliveryStatus, Long> countDeliveriesByStatus(DataSource ds) throws SQLException {
        Map<DeliveryStatus, Long> counts = new EnumMap<>(DeliveryStatus.class);
        for (DeliveryStatus s : DeliveryStatus.values()) {
            counts.put(s, 0L);
        }
        String mod = SqlDialectHelper.finalMod(type);
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT status, COUNT(*) AS cnt FROM " + deliveriesTable + mod + " GROUP BY status")) {
            while (rs.next()) {
                DeliveryStatus st = DeliveryStatus.fromString(rs.getString("status"), null);
                if (st != null) {
                    counts.put(st, rs.getLong("cnt"));
                }
            }
        }
        return counts;
    }

    boolean hasIdempotencyKey(DataSource ds, String key) throws SQLException {
        if (key == null || key.isBlank()) {
            return false;
        }
        String mod = SqlDialectHelper.finalMod(type);
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT 1 FROM " + idempotencyTable + mod + " WHERE idem_key = ? LIMIT 1")) {
            stmt.setString(1, key);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    boolean tryRecordIdempotencyKey(DataSource ds, String key, String category) throws SQLException {
        if (key == null || key.isBlank()) {
            return false;
        }
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                try (PreparedStatement check = conn.prepareStatement(
                        "SELECT 1 FROM " + idempotencyTable + " FINAL WHERE idem_key = ? LIMIT 1")) {
                    check.setString(1, key);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            return false;
                        }
                    }
                }
                insertIdempotencyIgnore(conn, key, category, System.currentTimeMillis());
                return true;
            }
            return insertIdempotencyIgnore(conn, key, category, System.currentTimeMillis());
        }
    }

    void migrateLegacyQueuedRows(Connection conn) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return;
        }
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at FROM "
                             + queuedTable)) {
            while (rs.next()) {
                String claimId = rs.getString("claim_id");
                UUID uuid;
                try {
                    uuid = UUID.fromString(rs.getString("uuid"));
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                String kind = rs.getString("kind");
                int milestone = rs.getInt("milestone");
                String rewardName = rs.getString("reward_name");
                String rawCmds = rs.getString("commands");
                String msg = rs.getString("message");
                String bc = rs.getString("broadcast");
                boolean countKey = rs.getInt("count_as_key") != 0;
                long createdAt = rs.getLong("created_at");
                if (createdAt <= 0L) {
                    createdAt = System.currentTimeMillis();
                }

                List<String> cmds = (rawCmds == null || rawCmds.isEmpty())
                        ? List.of()
                        : List.of(rawCmds.split("\n"));
                List<DeliveryAction> actions = new ArrayList<>(cmds.size());
                for (int i = 0; i < cmds.size(); i++) {
                    actions.add(DeliveryAction.create(claimId, i, cmds.get(i)));
                }
                RewardDelivery migrated = new RewardDelivery(
                        claimId, uuid, "Unknown", kind, milestone, kind + ":" + milestone, rewardName,
                        true, countKey, msg, bc, createdAt, createdAt, 0, 0L,
                        DeliveryStatus.PENDING, "", 0L, 0L, "", 0L, actions
                );
                ensurePlayerStubExists(conn, uuid, "Unknown", createdAt);
                if (insertDeliveryIgnore(conn, migrated)) {
                    insertActionsIgnore(conn, migrated.actions(), createdAt);
                }
            }
        }
    }

    private void ensurePlayerStubExists(Connection conn, UUID uuid, String name, long now) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return;
        }
        String safeName = (name == null || name.isBlank()) ? "Unknown" : name;
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + playersTable
                        + " (uuid, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                        + "total_streak_rewards, total_referral_rewards, last_processed_date, last_qualified_date, "
                        + "pending_reward_id, reward_attempted, referral_milestone_claimed, streak_seasonal_keys, "
                        + "referral_seasonal_keys, claimed_streak_milestones, claimed_referral_milestones, updated_at) "
                        + "VALUES (?, ?, 0, 0, 0, 0, 0, 0, NULL, NULL, NULL, false, false, 0, 0, '', '', ?)"
                : "INSERT INTO " + playersTable
                        + " (uuid, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                        + "total_streak_rewards, total_referral_rewards, last_processed_date, last_qualified_date, "
                        + "pending_reward_id, reward_attempted, referral_milestone_claimed, streak_seasonal_keys, "
                        + "referral_seasonal_keys, claimed_streak_milestones, claimed_referral_milestones, updated_at) "
                        + "VALUES (?, ?, 0, 0, 0, 0, 0, 0, NULL, NULL, NULL, false, false, 0, 0, '', '', ?) "
                        + "ON CONFLICT (uuid) DO NOTHING";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, safeName);
            ps.setLong(3, now);
            ps.executeUpdate();
        }
    }

    private boolean insertDeliveryIgnore(Connection conn, RewardDelivery d) throws SQLException {
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + deliveriesTable
                        + " (delivery_id, player_uuid, player_name, kind, milestone, reward_id, reward_name, "
                        + "require_online, count_as_key, message, broadcast, created_at, updated_at, attempt_count, "
                        + "next_retry_at, status, processing_server, lease_expires_at, fencing_token, last_error, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "INSERT INTO " + deliveriesTable
                        + " (delivery_id, player_uuid, player_name, kind, milestone, reward_id, reward_name, "
                        + "require_online, count_as_key, message, broadcast, created_at, updated_at, attempt_count, "
                        + "next_retry_at, status, processing_server, lease_expires_at, fencing_token, last_error, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (delivery_id) DO NOTHING";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            bindDeliveryParams(stmt, d);
            return stmt.executeUpdate() == 1;
        }
    }

    private void insertActionsIgnore(Connection conn, List<DeliveryAction> actions, long now) throws SQLException {
        if (actions.isEmpty()) {
            return;
        }
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + actionsTable
                        + " (action_id, delivery_id, action_index, command_def, action_type, idempotency_key, "
                        + "status, attempt_count, last_attempt_at, completed_at, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "INSERT INTO " + actionsTable
                        + " (action_id, delivery_id, action_index, command_def, action_type, idempotency_key, "
                        + "status, attempt_count, last_attempt_at, completed_at, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (action_id) DO NOTHING";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (DeliveryAction a : actions) {
                stmt.setString(1, a.actionId());
                stmt.setString(2, a.deliveryId());
                stmt.setInt(3, a.actionIndex());
                stmt.setString(4, a.commandOrDefinition());
                stmt.setString(5, a.actionType().name());
                stmt.setString(6, a.idempotencyKey());
                stmt.setString(7, a.status().name());
                stmt.setInt(8, a.attemptCount());
                stmt.setLong(9, a.lastAttemptAt());
                stmt.setLong(10, a.completedAt());
                stmt.setString(11, truncateError(a.lastError()));
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private boolean insertIdempotencyIgnore(Connection conn, String key, String category, long now) throws SQLException {
        String sql = switch (type) {
            case MYSQL, MARIADB -> "INSERT IGNORE INTO " + idempotencyTable + " (idem_key, category, created_at) VALUES (?, ?, ?)";
            case CLICKHOUSE -> "INSERT INTO " + idempotencyTable + " (idem_key, category, created_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + idempotencyTable + " (idem_key, category, created_at) VALUES (?, ?, ?) ON CONFLICT (idem_key) DO NOTHING";
        };
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, key);
            stmt.setString(2, category == null ? "GENERAL" : category);
            stmt.setLong(3, now);
            return stmt.executeUpdate() == 1;
        }
    }

    private void insertDeliveryAndActions(Connection conn, RewardDelivery d, boolean clickHouseOverwrite) throws SQLException {
        insertDeliveryRowClickHouse(conn, d);
        for (DeliveryAction a : d.actions()) {
            insertActionRowClickHouse(conn, a, d.updatedAt());
        }
    }

    private void insertDeliveryRowClickHouse(Connection conn, RewardDelivery d) throws SQLException {
        String sql = "INSERT INTO " + deliveriesTable
                + " (delivery_id, player_uuid, player_name, kind, milestone, reward_id, reward_name, "
                + "require_online, count_as_key, message, broadcast, created_at, updated_at, attempt_count, "
                + "next_retry_at, status, processing_server, lease_expires_at, fencing_token, last_error, completed_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, d.deliveryId());
            stmt.setString(2, d.playerUuid().toString());
            stmt.setString(3, d.playerName());
            stmt.setString(4, d.kind());
            stmt.setInt(5, d.milestone());
            stmt.setString(6, d.rewardId());
            stmt.setString(7, d.rewardName());
            stmt.setInt(8, d.requireOnline() ? 1 : 0);
            stmt.setInt(9, d.countAsSeasonalKey() ? 1 : 0);
            stmt.setString(10, d.message());
            stmt.setString(11, d.broadcast());
            stmt.setLong(12, d.createdAt());
            stmt.setLong(13, d.updatedAt());
            stmt.setInt(14, d.attemptCount());
            stmt.setLong(15, d.nextRetryAt());
            stmt.setString(16, d.status().name());
            stmt.setString(17, d.processingServer());
            stmt.setLong(18, d.leaseExpiresAt());
            stmt.setLong(19, d.fencingToken());
            stmt.setString(20, truncateError(d.lastError()));
            stmt.setLong(21, d.completedAt());
            stmt.executeUpdate();
        }
    }

    private void insertActionRowClickHouse(Connection conn, DeliveryAction a, long updatedAt) throws SQLException {
        String sql = "INSERT INTO " + actionsTable
                + " (action_id, delivery_id, action_index, command_def, action_type, idempotency_key, "
                + "status, attempt_count, last_attempt_at, completed_at, last_error, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, a.actionId());
            stmt.setString(2, a.deliveryId());
            stmt.setInt(3, a.actionIndex());
            stmt.setString(4, a.commandOrDefinition());
            stmt.setString(5, a.actionType().name());
            stmt.setString(6, a.idempotencyKey());
            stmt.setString(7, a.status().name());
            stmt.setInt(8, a.attemptCount());
            stmt.setLong(9, a.lastAttemptAt());
            stmt.setLong(10, a.completedAt());
            stmt.setString(11, truncateError(a.lastError()));
            stmt.setLong(12, updatedAt);
            stmt.executeUpdate();
        }
    }

    private void bindDeliveryParams(PreparedStatement stmt, RewardDelivery d) throws SQLException {
        stmt.setString(1, d.deliveryId());
        stmt.setString(2, d.playerUuid().toString());
        stmt.setString(3, d.playerName());
        stmt.setString(4, d.kind());
        stmt.setInt(5, d.milestone());
        stmt.setString(6, d.rewardId());
        stmt.setString(7, d.rewardName());
        stmt.setBoolean(8, d.requireOnline());
        stmt.setBoolean(9, d.countAsSeasonalKey());
        stmt.setString(10, d.message());
        stmt.setString(11, d.broadcast());
        stmt.setLong(12, d.createdAt());
        stmt.setLong(13, d.updatedAt());
        stmt.setInt(14, d.attemptCount());
        stmt.setLong(15, d.nextRetryAt());
        stmt.setString(16, d.status().name());
        stmt.setString(17, d.processingServer());
        stmt.setLong(18, d.leaseExpiresAt());
        stmt.setLong(19, d.fencingToken());
        stmt.setString(20, truncateError(d.lastError()));
        stmt.setLong(21, d.completedAt());
    }

    private List<DeliveryAction> loadActions(Connection conn, String deliveryId) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT * FROM " + actionsTable + mod + " WHERE delivery_id = ? ORDER BY action_index ASC")) {
            stmt.setString(1, deliveryId);
            List<DeliveryAction> list = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    DeliveryAction.ActionType aType;
                    try {
                        aType = DeliveryAction.ActionType.valueOf(rs.getString("action_type"));
                    } catch (RuntimeException ignored) {
                        aType = DeliveryAction.ActionType.classify(rs.getString("command_def"));
                    }
                    list.add(new DeliveryAction(
                            rs.getString("action_id"),
                            rs.getString("delivery_id"),
                            rs.getInt("action_index"),
                            rs.getString("command_def"),
                            aType,
                            rs.getString("idempotency_key"),
                            ActionStatus.fromString(rs.getString("status"), ActionStatus.PENDING),
                            rs.getInt("attempt_count"),
                            rs.getLong("last_attempt_at"),
                            rs.getLong("completed_at"),
                            rs.getString("last_error")
                    ));
                }
            }
            return list;
        }
    }

    private RewardDelivery readDeliveryRow(ResultSet rs) throws SQLException {
        UUID uuid;
        try {
            uuid = UUID.fromString(rs.getString("player_uuid"));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        boolean reqOnline = type == StorageType.CLICKHOUSE
                ? rs.getInt("require_online") != 0
                : rs.getBoolean("require_online");
        boolean countKey = type == StorageType.CLICKHOUSE
                ? rs.getInt("count_as_key") != 0
                : rs.getBoolean("count_as_key");
        return new RewardDelivery(
                rs.getString("delivery_id"),
                uuid,
                rs.getString("player_name"),
                rs.getString("kind"),
                rs.getInt("milestone"),
                rs.getString("reward_id"),
                rs.getString("reward_name"),
                reqOnline,
                countKey,
                rs.getString("message"),
                rs.getString("broadcast"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getInt("attempt_count"),
                rs.getLong("next_retry_at"),
                DeliveryStatus.fromString(rs.getString("status"), DeliveryStatus.PENDING),
                rs.getString("processing_server"),
                rs.getLong("lease_expires_at"),
                rs.getLong("fencing_token"),
                rs.getString("last_error"),
                rs.getLong("completed_at"),
                List.of()
        );
    }

    private static String truncateError(String err) {
        if (err == null) {
            return "";
        }
        return err.length() <= 1000 ? err : err.substring(0, 1000);
    }
}
