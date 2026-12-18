package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.RecipientDeliveryStatus;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Relational persistence helper for guild reward distributions, snapshotted recipients, and global command actions.
 */
final class SqlGuildDistributionRepository {

    private static final String ACTION_SPLIT_REGEX = "\u001E";
    private static final String ACTION_JOIN = "\u001E";

    private final StorageType type;
    private final String distTable;
    private final String recipientsTable;
    private final String globalActionsTable;
    private final String guildsTable;

    SqlGuildDistributionRepository(StorageType type, String prefix) {
        this.type = type;
        this.distTable = prefix + "guild_distributions";
        this.recipientsTable = prefix + "guild_distribution_recipients";
        this.globalActionsTable = prefix + "guild_distribution_actions";
        this.guildsTable = prefix + "guilds";
    }

    void createTables(Connection conn, Statement stmt) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            stmt.execute("CREATE TABLE IF NOT EXISTS " + distTable + " ("
                    + "distribution_id String, guild_id Int64, guild_name String, reward_id String, "
                    + "reward_name String, reward_date Nullable(String), milestone Int32, guild_streak Int32, "
                    + "guild_size Int32, qualified_members Int32, goal_count Int32, leader_name String, "
                    + "broadcast String, webhook_event_key String, created_at Int64, updated_at Int64, "
                    + "status String, total_recipients Int32, successful_recipients Int32, failed_recipients Int32, "
                    + "pending_recipients Int32, global_command_status String, rewards_granted_accounted UInt8, "
                    + "broadcast_sent UInt8, webhook_sent UInt8, last_error String, completed_at Int64"
                    + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY distribution_id");
            stmt.execute("CREATE TABLE IF NOT EXISTS " + recipientsTable + " ("
                    + "recipient_id String, distribution_id String, player_uuid String, player_name String, "
                    + "role_name String, status String, delivery_id String, actions_text String, message String, "
                    + "require_online UInt8, count_as_key UInt8, bonus_notice String, attempt_count Int32, "
                    + "last_error String, updated_at Int64, completed_at Int64"
                    + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (distribution_id, recipient_id)");
            stmt.execute("CREATE TABLE IF NOT EXISTS " + globalActionsTable + " ("
                    + "action_id String, distribution_id String, action_index Int32, command_text String, "
                    + "status String, attempt_count Int32, last_attempt_at Int64, completed_at Int64, "
                    + "last_error String, updated_at Int64"
                    + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (distribution_id, action_index, action_id)");
            return;
        }

        stmt.execute("CREATE TABLE IF NOT EXISTS " + distTable + " ("
                + "distribution_id VARCHAR(160) PRIMARY KEY, "
                + "guild_id BIGINT NOT NULL, "
                + "guild_name VARCHAR(128) NOT NULL, "
                + "reward_id VARCHAR(160) NOT NULL, "
                + "reward_name VARCHAR(160) NOT NULL, "
                + "reward_date VARCHAR(10), "
                + "milestone INT NOT NULL DEFAULT 0, "
                + "guild_streak INT NOT NULL DEFAULT 0, "
                + "guild_size INT NOT NULL DEFAULT 0, "
                + "qualified_members INT NOT NULL DEFAULT 0, "
                + "goal_count INT NOT NULL DEFAULT 0, "
                + "leader_name VARCHAR(64) NOT NULL, "
                + "broadcast TEXT NOT NULL, "
                + "webhook_event_key VARCHAR(64) NOT NULL, "
                + "created_at BIGINT NOT NULL, "
                + "updated_at BIGINT NOT NULL, "
                + "status VARCHAR(32) NOT NULL DEFAULT 'PENDING', "
                + "total_recipients INT NOT NULL DEFAULT 0, "
                + "successful_recipients INT NOT NULL DEFAULT 0, "
                + "failed_recipients INT NOT NULL DEFAULT 0, "
                + "pending_recipients INT NOT NULL DEFAULT 0, "
                + "global_command_status VARCHAR(24) NOT NULL DEFAULT 'COMPLETED', "
                + "rewards_granted_accounted BOOLEAN NOT NULL DEFAULT FALSE, "
                + "broadcast_sent BOOLEAN NOT NULL DEFAULT FALSE, "
                + "webhook_sent BOOLEAN NOT NULL DEFAULT FALSE, "
                + "last_error TEXT NOT NULL, "
                + "completed_at BIGINT NOT NULL DEFAULT 0)");

        stmt.execute("CREATE TABLE IF NOT EXISTS " + recipientsTable + " ("
                + "recipient_id VARCHAR(196) PRIMARY KEY, "
                + "distribution_id VARCHAR(160) NOT NULL, "
                + "player_uuid VARCHAR(36) NOT NULL, "
                + "player_name VARCHAR(64) NOT NULL, "
                + "role_name VARCHAR(32) NOT NULL, "
                + "status VARCHAR(24) NOT NULL DEFAULT 'PENDING', "
                + "delivery_id VARCHAR(196) NOT NULL, "
                + "actions_text TEXT NOT NULL, "
                + "message TEXT NOT NULL, "
                + "require_online BOOLEAN NOT NULL, "
                + "count_as_key BOOLEAN NOT NULL, "
                + "bonus_notice TEXT NOT NULL, "
                + "attempt_count INT NOT NULL DEFAULT 0, "
                + "last_error TEXT NOT NULL, "
                + "updated_at BIGINT NOT NULL, "
                + "completed_at BIGINT NOT NULL DEFAULT 0)");

        stmt.execute("CREATE TABLE IF NOT EXISTS " + globalActionsTable + " ("
                + "action_id VARCHAR(196) PRIMARY KEY, "
                + "distribution_id VARCHAR(160) NOT NULL, "
                + "action_index INT NOT NULL, "
                + "command_text TEXT NOT NULL, "
                + "status VARCHAR(24) NOT NULL DEFAULT 'PENDING', "
                + "attempt_count INT NOT NULL DEFAULT 0, "
                + "last_attempt_at BIGINT NOT NULL DEFAULT 0, "
                + "completed_at BIGINT NOT NULL DEFAULT 0, "
                + "last_error TEXT NOT NULL)");

        SqlDialectHelper.ensureIndex(conn, stmt, type, distTable,
                "idx_" + distTable + "_guild_date", "guild_id, reward_date", false);
        SqlDialectHelper.ensureIndex(conn, stmt, type, distTable,
                "idx_" + distTable + "_status", "status, updated_at", false);
        SqlDialectHelper.ensureIndex(conn, stmt, type, recipientsTable,
                "uq_" + recipientsTable + "_dist_player", "distribution_id, player_uuid", true);
        SqlDialectHelper.ensureIndex(conn, stmt, type, globalActionsTable,
                "uq_" + globalActionsTable + "_dist_idx", "distribution_id, action_index", true);
    }

    QueueResult createDistribution(DataSource ds, GuildDistribution dist) throws SQLException {
        if (dist == null || dist.distributionId().isBlank()) {
            return QueueResult.storageError("", "Missing guild distribution id");
        }
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                Optional<GuildDistribution> existing = loadDistribution(conn, dist.distributionId());
                if (existing.isPresent()) {
                    return QueueResult.alreadyExists(dist.distributionId(), null);
                }
                insertDistRowClickHouse(conn, dist);
                for (GuildRecipientDelivery r : dist.recipients()) {
                    insertRecipientRowClickHouse(conn, r);
                }
                for (GuildGlobalAction a : dist.globalActions()) {
                    insertGlobalActionRowClickHouse(conn, a, dist.updatedAt());
                }
                return QueueResult.success(dist.distributionId());
            }

            final QueueResult[] outcome = new QueueResult[1];
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                String sql = SqlDialectHelper.isMysqlFamily(type)
                        ? "INSERT IGNORE INTO " + distTable
                                + " (distribution_id, guild_id, guild_name, reward_id, reward_name, reward_date, milestone, "
                                + "guild_streak, guild_size, qualified_members, goal_count, leader_name, broadcast, webhook_event_key, "
                                + "created_at, updated_at, status, total_recipients, successful_recipients, failed_recipients, "
                                + "pending_recipients, global_command_status, rewards_granted_accounted, broadcast_sent, webhook_sent, "
                                + "last_error, completed_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        : "INSERT INTO " + distTable
                                + " (distribution_id, guild_id, guild_name, reward_id, reward_name, reward_date, milestone, "
                                + "guild_streak, guild_size, qualified_members, goal_count, leader_name, broadcast, webhook_event_key, "
                                + "created_at, updated_at, status, total_recipients, successful_recipients, failed_recipients, "
                                + "pending_recipients, global_command_status, rewards_granted_accounted, broadcast_sent, webhook_sent, "
                                + "last_error, completed_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                                + "ON CONFLICT (distribution_id) DO NOTHING";
                boolean inserted;
                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    bindDistParams(stmt, dist);
                    inserted = stmt.executeUpdate() == 1;
                }
                if (!inserted) {
                    outcome[0] = QueueResult.alreadyExists(dist.distributionId(), null);
                    return;
                }
                insertRecipientsIgnore(conn, dist.recipients());
                insertGlobalActionsIgnore(conn, dist.globalActions());
                outcome[0] = QueueResult.success(dist.distributionId());
            });
            return outcome[0];
        }
    }

    Optional<GuildDistribution> loadDistribution(DataSource ds, String distributionId) throws SQLException {
        if (distributionId == null || distributionId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = ds.getConnection()) {
            return loadDistribution(conn, distributionId);
        }
    }

    private Optional<GuildDistribution> loadDistribution(Connection conn, String distributionId) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT * FROM " + distTable + mod + " WHERE distribution_id = ?")) {
            stmt.setString(1, distributionId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                GuildDistribution base = readDistRow(rs);
                List<GuildRecipientDelivery> recipients = loadRecipients(conn, distributionId);
                List<GuildGlobalAction> globals = loadGlobalActions(conn, distributionId);
                return Optional.of(base.withChildren(recipients, globals));
            }
        }
    }

    List<GuildDistribution> findDistributions(DataSource ds, long guildId, Set<DistributionStatus> statuses) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        String sql = "SELECT * FROM " + distTable + mod + " WHERE guild_id = ? ORDER BY created_at DESC";
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, guildId);
            List<GuildDistribution> out = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    GuildDistribution base = readDistRow(rs);
                    if (statuses == null || statuses.isEmpty() || statuses.contains(base.status())) {
                        out.add(base.withChildren(
                                loadRecipients(conn, base.distributionId()),
                                loadGlobalActions(conn, base.distributionId())
                        ));
                    }
                }
            }
            return out;
        }
    }

    List<GuildDistribution> findIncompleteDistributions(DataSource ds, int limit) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        int max = Math.max(1, limit);
        String sql = "SELECT * FROM " + distTable + mod
                + " WHERE status IN ('PENDING', 'PROCESSING', 'PARTIALLY_FAILED', 'RETRY_PENDING') "
                + "ORDER BY created_at ASC";
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            List<GuildDistribution> out = new ArrayList<>();
            while (rs.next() && out.size() < max) {
                GuildDistribution base = readDistRow(rs);
                out.add(base.withChildren(
                        loadRecipients(conn, base.distributionId()),
                        loadGlobalActions(conn, base.distributionId())
                ));
            }
            return out;
        }
    }

    boolean updateRecipient(DataSource ds, GuildRecipientDelivery recipient) throws SQLException {
        if (recipient == null) {
            return false;
        }
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                insertRecipientRowClickHouse(conn, recipient);
                return true;
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "UPDATE " + recipientsTable
                            + " SET status = ?, delivery_id = ?, attempt_count = ?, last_error = ?, updated_at = ?, completed_at = ? "
                            + "WHERE recipient_id = ? AND status NOT IN ('COMPLETED', 'SKIPPED')")) {
                stmt.setString(1, recipient.status().name());
                stmt.setString(2, recipient.deliveryId());
                stmt.setInt(3, recipient.attemptCount());
                stmt.setString(4, truncateError(recipient.lastError()));
                stmt.setLong(5, recipient.updatedAt());
                stmt.setLong(6, recipient.completedAt());
                stmt.setString(7, recipient.recipientId());
                return stmt.executeUpdate() == 1;
            }
        }
    }

    boolean updateGlobalAction(DataSource ds, GuildGlobalAction action) throws SQLException {
        if (action == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                insertGlobalActionRowClickHouse(conn, action, now);
                return true;
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "UPDATE " + globalActionsTable
                            + " SET status = ?, attempt_count = ?, last_attempt_at = ?, completed_at = ?, last_error = ? "
                            + "WHERE action_id = ? AND status <> 'COMPLETED'")) {
                stmt.setString(1, action.status().name());
                stmt.setInt(2, action.attemptCount());
                stmt.setLong(3, action.lastAttemptAt());
                stmt.setLong(4, action.completedAt());
                stmt.setString(5, truncateError(action.lastError()));
                stmt.setString(6, action.actionId());
                return stmt.executeUpdate() == 1;
            }
        }
    }

    boolean finalizeDistribution(
            DataSource ds,
            GuildDistribution distribution,
            GuildRecord guildRecord,
            boolean incrementRewardsGranted
    ) throws SQLException {
        if (distribution == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        try (Connection conn = ds.getConnection()) {
            if (type == StorageType.CLICKHOUSE) {
                insertDistRowClickHouse(conn, distribution);
                if (incrementRewardsGranted && guildRecord != null && !distribution.rewardsGrantedAccounted()) {
                    guildRecord.incrementRewardsGranted();
                }
                return true;
            }

            final boolean[] finalized = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                List<GuildRecipientDelivery> persistedRecipients = loadRecipients(conn, distribution.distributionId());
                List<GuildGlobalAction> persistedGlobals = loadGlobalActions(conn, distribution.distributionId());

                int total = persistedRecipients.size();
                int succ = 0;
                int fail = 0;
                int pend = 0;
                for (GuildRecipientDelivery r : persistedRecipients) {
                    switch (r.status()) {
                        case COMPLETED, SKIPPED -> succ++;
                        case FAILED -> fail++;
                        case PENDING, PROCESSING, RETRY_PENDING -> pend++;
                    }
                }

                ActionStatus globalStatus = ActionStatus.COMPLETED;
                for (GuildGlobalAction ga : persistedGlobals) {
                    if (ga.status() == ActionStatus.FAILED) {
                        globalStatus = ActionStatus.FAILED;
                        break;
                    }
                    if (ga.status() == ActionStatus.RETRY_PENDING || ga.status() == ActionStatus.PENDING) {
                        globalStatus = ActionStatus.RETRY_PENDING;
                    }
                }

                DistributionStatus computedStatus;
                long completedAt = 0L;
                if (globalStatus == ActionStatus.COMPLETED && fail == 0 && pend == 0) {
                    computedStatus = DistributionStatus.COMPLETED;
                    completedAt = now;
                } else if (fail > 0 || globalStatus == ActionStatus.FAILED) {
                    computedStatus = (succ > 0 || pend > 0)
                            ? DistributionStatus.PARTIALLY_FAILED
                            : DistributionStatus.FAILED;
                } else {
                    computedStatus = DistributionStatus.RETRY_PENDING;
                }

                try (PreparedStatement upd = conn.prepareStatement(
                        "UPDATE " + distTable
                                + " SET status = ?, total_recipients = ?, successful_recipients = ?, "
                                + "failed_recipients = ?, pending_recipients = ?, global_command_status = ?, "
                                + "broadcast_sent = ?, webhook_sent = ?, last_error = ?, updated_at = ?, completed_at = ? "
                                + "WHERE distribution_id = ?")) {
                    upd.setString(1, computedStatus.name());
                    upd.setInt(2, total);
                    upd.setInt(3, succ);
                    upd.setInt(4, fail);
                    upd.setInt(5, pend);
                    upd.setString(6, globalStatus.name());
                    upd.setBoolean(7, distribution.broadcastSent());
                    upd.setBoolean(8, distribution.webhookSent());
                    upd.setString(9, truncateError(distribution.lastError()));
                    upd.setLong(10, now);
                    upd.setLong(11, completedAt);
                    upd.setString(12, distribution.distributionId());
                    upd.executeUpdate();
                }

                if (incrementRewardsGranted && computedStatus == DistributionStatus.COMPLETED) {
                    boolean wonAccounting;
                    try (PreparedStatement claimAcct = conn.prepareStatement(
                            "UPDATE " + distTable
                                    + " SET rewards_granted_accounted = TRUE WHERE distribution_id = ? AND rewards_granted_accounted = FALSE")) {
                        claimAcct.setString(1, distribution.distributionId());
                        wonAccounting = claimAcct.executeUpdate() == 1;
                    }
                    if (wonAccounting) {
                        try (PreparedStatement bumpGuild = conn.prepareStatement(
                                "UPDATE " + guildsTable
                                        + " SET total_rewards_granted = total_rewards_granted + 1, updated_at = ? WHERE guild_id = ?")) {
                            bumpGuild.setLong(1, now);
                            bumpGuild.setLong(2, distribution.guildId());
                            bumpGuild.executeUpdate();
                        }
                        if (guildRecord != null) {
                            guildRecord.incrementRewardsGranted();
                        }
                    }
                }
                finalized[0] = true;
            });
            return finalized[0];
        }
    }

    private void insertRecipientsIgnore(Connection conn, List<GuildRecipientDelivery> recipients) throws SQLException {
        if (recipients.isEmpty()) {
            return;
        }
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + recipientsTable
                        + " (recipient_id, distribution_id, player_uuid, player_name, role_name, status, delivery_id, "
                        + "actions_text, message, require_online, count_as_key, bonus_notice, attempt_count, last_error, updated_at, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "INSERT INTO " + recipientsTable
                        + " (recipient_id, distribution_id, player_uuid, player_name, role_name, status, delivery_id, "
                        + "actions_text, message, require_online, count_as_key, bonus_notice, attempt_count, last_error, updated_at, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (recipient_id) DO NOTHING";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (GuildRecipientDelivery r : recipients) {
                stmt.setString(1, r.recipientId());
                stmt.setString(2, r.distributionId());
                stmt.setString(3, r.playerUuid().toString());
                stmt.setString(4, r.playerName());
                stmt.setString(5, r.roleName());
                stmt.setString(6, r.status().name());
                stmt.setString(7, r.deliveryId());
                stmt.setString(8, String.join(ACTION_JOIN, r.actions()));
                stmt.setString(9, r.message());
                stmt.setBoolean(10, r.requireOnline());
                stmt.setBoolean(11, r.countAsSeasonalKey());
                stmt.setString(12, r.bonusNotice());
                stmt.setInt(13, r.attemptCount());
                stmt.setString(14, truncateError(r.lastError()));
                stmt.setLong(15, r.updatedAt());
                stmt.setLong(16, r.completedAt());
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private void insertGlobalActionsIgnore(Connection conn, List<GuildGlobalAction> actions) throws SQLException {
        if (actions.isEmpty()) {
            return;
        }
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + globalActionsTable
                        + " (action_id, distribution_id, action_index, command_text, status, attempt_count, last_attempt_at, completed_at, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "INSERT INTO " + globalActionsTable
                        + " (action_id, distribution_id, action_index, command_text, status, attempt_count, last_attempt_at, completed_at, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (action_id) DO NOTHING";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (GuildGlobalAction a : actions) {
                stmt.setString(1, a.actionId());
                stmt.setString(2, a.distributionId());
                stmt.setInt(3, a.actionIndex());
                stmt.setString(4, a.command());
                stmt.setString(5, a.status().name());
                stmt.setInt(6, a.attemptCount());
                stmt.setLong(7, a.lastAttemptAt());
                stmt.setLong(8, a.completedAt());
                stmt.setString(9, truncateError(a.lastError()));
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private void insertDistRowClickHouse(Connection conn, GuildDistribution d) throws SQLException {
        String sql = "INSERT INTO " + distTable
                + " (distribution_id, guild_id, guild_name, reward_id, reward_name, reward_date, milestone, "
                + "guild_streak, guild_size, qualified_members, goal_count, leader_name, broadcast, webhook_event_key, "
                + "created_at, updated_at, status, total_recipients, successful_recipients, failed_recipients, "
                + "pending_recipients, global_command_status, rewards_granted_accounted, broadcast_sent, webhook_sent, "
                + "last_error, completed_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, d.distributionId());
            stmt.setLong(2, d.guildId());
            stmt.setString(3, d.guildName());
            stmt.setString(4, d.rewardId());
            stmt.setString(5, d.rewardName());
            stmt.setString(6, d.rewardDate() == null ? null : d.rewardDate().toString());
            stmt.setInt(7, d.milestone());
            stmt.setInt(8, d.guildStreak());
            stmt.setInt(9, d.guildSize());
            stmt.setInt(10, d.qualifiedMembersCount());
            stmt.setInt(11, d.goalCount());
            stmt.setString(12, d.leaderName());
            stmt.setString(13, d.broadcast());
            stmt.setString(14, d.webhookEventKey());
            stmt.setLong(15, d.createdAt());
            stmt.setLong(16, d.updatedAt());
            stmt.setString(17, d.status().name());
            stmt.setInt(18, d.totalRecipients());
            stmt.setInt(19, d.successfulRecipients());
            stmt.setInt(20, d.failedRecipients());
            stmt.setInt(21, d.pendingRecipients());
            stmt.setString(22, d.globalCommandStatus().name());
            stmt.setInt(23, d.rewardsGrantedAccounted() ? 1 : 0);
            stmt.setInt(24, d.broadcastSent() ? 1 : 0);
            stmt.setInt(25, d.webhookSent() ? 1 : 0);
            stmt.setString(26, truncateError(d.lastError()));
            stmt.setLong(27, d.completedAt());
            stmt.executeUpdate();
        }
    }

    private void insertRecipientRowClickHouse(Connection conn, GuildRecipientDelivery r) throws SQLException {
        String sql = "INSERT INTO " + recipientsTable
                + " (recipient_id, distribution_id, player_uuid, player_name, role_name, status, delivery_id, "
                + "actions_text, message, require_online, count_as_key, bonus_notice, attempt_count, last_error, updated_at, completed_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, r.recipientId());
            stmt.setString(2, r.distributionId());
            stmt.setString(3, r.playerUuid().toString());
            stmt.setString(4, r.playerName());
            stmt.setString(5, r.roleName());
            stmt.setString(6, r.status().name());
            stmt.setString(7, r.deliveryId());
            stmt.setString(8, String.join(ACTION_JOIN, r.actions()));
            stmt.setString(9, r.message());
            stmt.setInt(10, r.requireOnline() ? 1 : 0);
            stmt.setInt(11, r.countAsSeasonalKey() ? 1 : 0);
            stmt.setString(12, r.bonusNotice());
            stmt.setInt(13, r.attemptCount());
            stmt.setString(14, truncateError(r.lastError()));
            stmt.setLong(15, r.updatedAt());
            stmt.setLong(16, r.completedAt());
            stmt.executeUpdate();
        }
    }

    private void insertGlobalActionRowClickHouse(Connection conn, GuildGlobalAction a, long updatedAt) throws SQLException {
        String sql = "INSERT INTO " + globalActionsTable
                + " (action_id, distribution_id, action_index, command_text, status, attempt_count, last_attempt_at, completed_at, last_error, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, a.actionId());
            stmt.setString(2, a.distributionId());
            stmt.setInt(3, a.actionIndex());
            stmt.setString(4, a.command());
            stmt.setString(5, a.status().name());
            stmt.setInt(6, a.attemptCount());
            stmt.setLong(7, a.lastAttemptAt());
            stmt.setLong(8, a.completedAt());
            stmt.setString(9, truncateError(a.lastError()));
            stmt.setLong(10, updatedAt);
            stmt.executeUpdate();
        }
    }

    private void bindDistParams(PreparedStatement stmt, GuildDistribution d) throws SQLException {
        stmt.setString(1, d.distributionId());
        stmt.setLong(2, d.guildId());
        stmt.setString(3, d.guildName());
        stmt.setString(4, d.rewardId());
        stmt.setString(5, d.rewardName());
        stmt.setString(6, d.rewardDate() == null ? null : d.rewardDate().toString());
        stmt.setInt(7, d.milestone());
        stmt.setInt(8, d.guildStreak());
        stmt.setInt(9, d.guildSize());
        stmt.setInt(10, d.qualifiedMembersCount());
        stmt.setInt(11, d.goalCount());
        stmt.setString(12, d.leaderName());
        stmt.setString(13, d.broadcast());
        stmt.setString(14, d.webhookEventKey());
        stmt.setLong(15, d.createdAt());
        stmt.setLong(16, d.updatedAt());
        stmt.setString(17, d.status().name());
        stmt.setInt(18, d.totalRecipients());
        stmt.setInt(19, d.successfulRecipients());
        stmt.setInt(20, d.failedRecipients());
        stmt.setInt(21, d.pendingRecipients());
        stmt.setString(22, d.globalCommandStatus().name());
        stmt.setBoolean(23, d.rewardsGrantedAccounted());
        stmt.setBoolean(24, d.broadcastSent());
        stmt.setBoolean(25, d.webhookSent());
        stmt.setString(26, truncateError(d.lastError()));
        stmt.setLong(27, d.completedAt());
    }

    private List<GuildRecipientDelivery> loadRecipients(Connection conn, String distributionId) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT * FROM " + recipientsTable + mod + " WHERE distribution_id = ? ORDER BY recipient_id ASC")) {
            stmt.setString(1, distributionId);
            List<GuildRecipientDelivery> list = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(rs.getString("player_uuid"));
                    } catch (IllegalArgumentException ignored) {
                        continue;
                    }
                    String rawActions = rs.getString("actions_text");
                    List<String> actions = (rawActions == null || rawActions.isEmpty())
                            ? List.of()
                            : List.of(rawActions.split(ACTION_SPLIT_REGEX));
                    boolean reqOnline = type == StorageType.CLICKHOUSE
                            ? rs.getInt("require_online") != 0
                            : rs.getBoolean("require_online");
                    boolean countKey = type == StorageType.CLICKHOUSE
                            ? rs.getInt("count_as_key") != 0
                            : rs.getBoolean("count_as_key");
                    list.add(new GuildRecipientDelivery(
                            rs.getString("recipient_id"),
                            rs.getString("distribution_id"),
                            uuid,
                            rs.getString("player_name"),
                            rs.getString("role_name"),
                            RecipientDeliveryStatus.fromString(rs.getString("status"), RecipientDeliveryStatus.PENDING),
                            rs.getString("delivery_id"),
                            actions,
                            rs.getString("message"),
                            reqOnline,
                            countKey,
                            rs.getString("bonus_notice"),
                            rs.getInt("attempt_count"),
                            rs.getString("last_error"),
                            rs.getLong("updated_at"),
                            rs.getLong("completed_at")
                    ));
                }
            }
            return list;
        }
    }

    private List<GuildGlobalAction> loadGlobalActions(Connection conn, String distributionId) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT * FROM " + globalActionsTable + mod + " WHERE distribution_id = ? ORDER BY action_index ASC")) {
            stmt.setString(1, distributionId);
            List<GuildGlobalAction> list = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(new GuildGlobalAction(
                            rs.getString("action_id"),
                            rs.getString("distribution_id"),
                            rs.getInt("action_index"),
                            rs.getString("command_text"),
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

    private GuildDistribution readDistRow(ResultSet rs) throws SQLException {
        String dateText = rs.getString("reward_date");
        LocalDate rewardDate = null;
        if (dateText != null && !dateText.isBlank()) {
            try {
                rewardDate = LocalDate.parse(dateText);
            } catch (RuntimeException ignored) {
            }
        }
        boolean acct = type == StorageType.CLICKHOUSE
                ? rs.getInt("rewards_granted_accounted") != 0
                : rs.getBoolean("rewards_granted_accounted");
        boolean bcSent = type == StorageType.CLICKHOUSE
                ? rs.getInt("broadcast_sent") != 0
                : rs.getBoolean("broadcast_sent");
        boolean whSent = type == StorageType.CLICKHOUSE
                ? rs.getInt("webhook_sent") != 0
                : rs.getBoolean("webhook_sent");
        return new GuildDistribution(
                rs.getString("distribution_id"),
                rs.getLong("guild_id"),
                rs.getString("guild_name"),
                rs.getString("reward_id"),
                rs.getString("reward_name"),
                rewardDate,
                rs.getInt("milestone"),
                rs.getInt("guild_streak"),
                rs.getInt("guild_size"),
                rs.getInt("qualified_members"),
                rs.getInt("goal_count"),
                rs.getString("leader_name"),
                rs.getString("broadcast"),
                rs.getString("webhook_event_key"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                DistributionStatus.fromString(rs.getString("status"), DistributionStatus.PENDING),
                rs.getInt("total_recipients"),
                rs.getInt("successful_recipients"),
                rs.getInt("failed_recipients"),
                rs.getInt("pending_recipients"),
                ActionStatus.fromString(rs.getString("global_command_status"), ActionStatus.COMPLETED),
                acct,
                bcSent,
                whSent,
                rs.getString("last_error"),
                rs.getLong("completed_at"),
                List.of(),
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
