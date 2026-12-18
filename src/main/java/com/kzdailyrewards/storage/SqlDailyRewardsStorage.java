package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDelivery;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public final class SqlDailyRewardsStorage implements DailyRewardsBackend {

    private static final int TARGET_SCHEMA_VERSION = 2;

    private final Plugin plugin;
    private final StorageType type;
    private final String prefix;
    private final String metaTable;
    private final String onlineDatesTable;
    private final String playersTable;
    private final String daysTable;
    private final String notificationsTable;
    private final String queuedTable;
    private final String guildsTable;
    private final String locksTable;
    private final SqlDeliveryRepository deliveryRepo;
    private final SqlGuildDistributionRepository guildDistRepo;
    private HikariDataSource dataSource;

    public SqlDailyRewardsStorage(Plugin plugin, StorageType type) {
        this.plugin = plugin;
        this.type = type;
        this.prefix = SqlDialectHelper.sanitizePrefix(
                plugin.getConfig().getString("database.table-prefix", "kzdailyrewards_")
        );
        this.metaTable = prefix + "metadata";
        this.onlineDatesTable = prefix + "online_dates";
        this.playersTable = prefix + "players";
        this.daysTable = prefix + "daily_seconds";
        this.notificationsTable = prefix + "notifications";
        this.queuedTable = prefix + "queued_rewards";
        this.guildsTable = prefix + "guilds";
        this.locksTable = prefix + "claim_locks";
        this.deliveryRepo = new SqlDeliveryRepository(type, prefix);
        this.guildDistRepo = new SqlGuildDistributionRepository(type, prefix);
    }

    @Override
    public LockingCapability getLockingCapability() {
        return switch (type) {
            case MYSQL, MARIADB, POSTGRESQL -> LockingCapability.DISTRIBUTED_ATOMIC;
            case SQLITE -> LockingCapability.LOCAL_HOST_SQLITE;
            case CLICKHOUSE -> LockingCapability.UNSUPPORTED_MULTI_SERVER;
            default -> LockingCapability.SINGLE_PROCESS_ONLY;
        };
    }

    @Override
    public void init() throws Exception {
        ClassLoader cl = plugin.getClass().getClassLoader();
        SqlDialectHelper.ensureDriverPresent(type, cl);

        if (type == StorageType.CLICKHOUSE && plugin.getConfig().getBoolean("network.multi-server", false)) {
            throw new IllegalStateException(
                    "Invalid configuration: database.active-db=clickhouse cannot be used with network.multi-server=true. "
                            + "ClickHouse ReplacingMergeTree lacks ACID transactions and atomic distributed locks. "
                            + "Use MySQL, MariaDB, PostgreSQL, or MongoDB for multi-server coordination."
            );
        }
        if (type == StorageType.CLICKHOUSE) {
            plugin.getLogger().warning(
                    "[Storage] ClickHouse selected: distributed multi-server locking is DISABLED ("
                            + getLockingCapability().getDescription()
                            + "). Do NOT share one ClickHouse instance across multiple proxy backends."
            );
        }

        ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            HikariConfig config = createHikariConfig();
            dataSource = new HikariDataSource(config);
            createTablesAndMigrate();
        } finally {
            Thread.currentThread().setContextClassLoader(previousCl);
        }
    }

    private HikariConfig createHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("KzDailyRewards-" + type.name());

        long timeoutMs = Math.max(
                1000L,
                plugin.getConfig().getLong("database.sql.connection-timeout-ms", 10000L)
        );
        config.setConnectionTimeout(timeoutMs);

        switch (type) {
            case SQLITE -> {
                String fileName = plugin.getConfig().getString("database.sqlite.file", "kzdailyrewards.db");
                File dbFile = new File(plugin.getDataFolder(), fileName);
                File parent = dbFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }

                config.setDriverClassName("org.sqlite.JDBC");
                config.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
                config.setMaximumPoolSize(1);
                config.setConnectionInitSql(
                        "PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA busy_timeout=5000;"
                );
            }
            case MYSQL -> configureRemoteSql(config, "com.mysql.cj.jdbc.Driver", "jdbc:mysql://", 3306);
            case MARIADB -> configureRemoteSql(config, "org.mariadb.jdbc.Driver", "jdbc:mariadb://", 3306);
            case POSTGRESQL -> configureRemoteSql(config, "org.postgresql.Driver", "jdbc:postgresql://", 5432);
            case CLICKHOUSE -> {
                String host = plugin.getConfig().getString("database.clickhouse.host", "127.0.0.1");
                int port = plugin.getConfig().getInt("database.clickhouse.port", 8123);
                String db = plugin.getConfig().getString("database.clickhouse.database", "kzplugins");
                boolean ssl = plugin.getConfig().getBoolean("database.clickhouse.use-ssl", false);
                int poolSize = Math.max(1, plugin.getConfig().getInt("database.clickhouse.pool-size", 4));
                long chTimeout = Math.max(
                        1000L,
                        plugin.getConfig().getLong("database.clickhouse.connection-timeout-ms", timeoutMs)
                );

                config.setConnectionTimeout(chTimeout);
                config.setDriverClassName("com.clickhouse.jdbc.ClickHouseDriver");
                config.setJdbcUrl("jdbc:clickhouse://" + host + ":" + port + "/" + db + (ssl ? "?ssl=true" : ""));
                config.setUsername(plugin.getConfig().getString("database.clickhouse.username", "default"));
                config.setPassword(plugin.getConfig().getString("database.clickhouse.password", ""));
                config.setMaximumPoolSize(poolSize);
            }
            default -> throw new IllegalStateException("Unsupported SQL storage type: " + type);
        }

        ConfigurationSection props = plugin.getConfig().getConfigurationSection("database.sql.properties");
        if (props != null && type != StorageType.SQLITE) {
            for (String key : props.getKeys(false)) {
                String value = props.getString(key);
                if (value != null) {
                    config.addDataSourceProperty(key, value);
                }
            }
        }

        return config;
    }

    private void configureRemoteSql(HikariConfig config, String driverClass, String scheme, int defaultPort) {
        String host = plugin.getConfig().getString("database.sql.host", "127.0.0.1");
        int port = plugin.getConfig().getInt("database.sql.port", defaultPort);
        String database = plugin.getConfig().getString("database.sql.database", "kzplugins");
        boolean useSsl = plugin.getConfig().getBoolean("database.sql.use-ssl", false);
        int poolSize = Math.max(1, plugin.getConfig().getInt("database.sql.pool-size", 8));

        String url = scheme + host + ":" + port + "/" + database
                + (type == StorageType.POSTGRESQL
                ? (useSsl ? "?sslmode=require" : "?sslmode=disable")
                : "?useSSL=" + useSsl + "&allowPublicKeyRetrieval=true&useUnicode=true&characterEncoding=UTF-8");

        config.setDriverClassName(driverClass);
        config.setJdbcUrl(url);
        config.setUsername(plugin.getConfig().getString("database.sql.username", "root"));
        config.setPassword(plugin.getConfig().getString("database.sql.password", ""));
        config.setMaximumPoolSize(poolSize);
    }

    private void createTablesAndMigrate() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            if (type == StorageType.CLICKHOUSE) {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + metaTable + " ("
                        + "meta_key String, meta_value Nullable(String), updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY meta_key");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + onlineDatesTable + " ("
                        + "online_date String, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY online_date");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + playersTable + " ("
                        + "uuid String, name String, current_streak Int32, longest_streak Int32, "
                        + "total_qualified_days Int32, completed_streak_cycles Int32, "
                        + "total_streak_rewards Int32, total_referral_rewards Int32, "
                        + "last_processed_date Nullable(String), last_qualified_date Nullable(String), "
                        + "pending_reward_id Nullable(String), reward_attempted UInt8, referral_milestone_claimed UInt8, "
                        + "streak_seasonal_keys Int32, referral_seasonal_keys Int32, "
                        + "claimed_streak_milestones String, claimed_referral_milestones String, "
                        + "version Int64 DEFAULT 0, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY uuid");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + daysTable + " ("
                        + "uuid String, play_date String, seconds Int64, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (uuid, play_date)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + notificationsTable + " ("
                        + "uuid String, notify_date String, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (uuid, notify_date)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + queuedTable + " ("
                        + "claim_id String, uuid String, kind String, milestone Int32, reward_name String, "
                        + "commands String, message String, broadcast String, count_as_key UInt8, "
                        + "created_at Int64, active UInt8, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (uuid, claim_id)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + guildsTable + " ("
                        + "guild_id Int64, name String, current_streak Int32, longest_streak Int32, "
                        + "total_qualified_days Int32, completed_streak_cycles Int32, "
                        + "last_processed_date Nullable(String), last_qualified_date Nullable(String), "
                        + "last_qualified_members Int32, total_rewards_granted Int32, "
                        + "claimed_streak_milestones String, claimed_size_milestones String, "
                        + "version Int64 DEFAULT 0, last_fencing_token Int64 DEFAULT 0, updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY guild_id");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + locksTable + " ("
                        + "lock_key String, owner_server String, ownership_token String DEFAULT '', "
                        + "fencing_token Int64 DEFAULT 1, acquired_at Int64, heartbeat_at Int64 DEFAULT 0, "
                        + "expires_at Int64 DEFAULT 0, status String DEFAULT 'ACTIVE', completed_at Int64 DEFAULT 0"
                        + ") ENGINE = ReplacingMergeTree(acquired_at) ORDER BY lock_key");
            } else {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + metaTable + " ("
                        + "meta_key VARCHAR(64) PRIMARY KEY, meta_value VARCHAR(255), updated_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + onlineDatesTable + " ("
                        + "online_date VARCHAR(10) PRIMARY KEY, updated_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + playersTable + " ("
                        + "uuid VARCHAR(36) PRIMARY KEY, name VARCHAR(64) NOT NULL, "
                        + "current_streak INT NOT NULL, longest_streak INT NOT NULL, "
                        + "total_qualified_days INT NOT NULL DEFAULT 0, completed_streak_cycles INT NOT NULL DEFAULT 0, "
                        + "total_streak_rewards INT NOT NULL DEFAULT 0, total_referral_rewards INT NOT NULL DEFAULT 0, "
                        + "last_processed_date VARCHAR(10), last_qualified_date VARCHAR(10), "
                        + "pending_reward_id VARCHAR(128), reward_attempted BOOLEAN NOT NULL, "
                        + "referral_milestone_claimed BOOLEAN NOT NULL, streak_seasonal_keys INT NOT NULL, "
                        + "referral_seasonal_keys INT NOT NULL, claimed_streak_milestones TEXT NOT NULL, "
                        + "claimed_referral_milestones TEXT NOT NULL, version BIGINT NOT NULL DEFAULT 0, updated_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + daysTable + " ("
                        + "uuid VARCHAR(36) NOT NULL, play_date VARCHAR(10) NOT NULL, "
                        + "seconds BIGINT NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (uuid, play_date))");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + notificationsTable + " ("
                        + "uuid VARCHAR(36) NOT NULL, notify_date VARCHAR(10) NOT NULL, "
                        + "updated_at BIGINT NOT NULL, PRIMARY KEY (uuid, notify_date))");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + queuedTable + " ("
                        + "claim_id VARCHAR(128) PRIMARY KEY, uuid VARCHAR(36) NOT NULL, kind VARCHAR(16) NOT NULL, "
                        + "milestone INT NOT NULL, reward_name VARCHAR(128) NOT NULL, commands TEXT NOT NULL, "
                        + "message TEXT NOT NULL, broadcast TEXT NOT NULL, count_as_key BOOLEAN NOT NULL, created_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + guildsTable + " ("
                        + "guild_id BIGINT PRIMARY KEY, name VARCHAR(128) NOT NULL, "
                        + "current_streak INT NOT NULL, longest_streak INT NOT NULL, "
                        + "total_qualified_days INT NOT NULL DEFAULT 0, completed_streak_cycles INT NOT NULL DEFAULT 0, "
                        + "last_processed_date VARCHAR(10), last_qualified_date VARCHAR(10), "
                        + "last_qualified_members INT NOT NULL, total_rewards_granted INT NOT NULL, "
                        + "claimed_streak_milestones TEXT NOT NULL, claimed_size_milestones TEXT NOT NULL, "
                        + "version BIGINT NOT NULL DEFAULT 0, last_fencing_token BIGINT NOT NULL DEFAULT 0, updated_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + locksTable + " ("
                        + "lock_key VARCHAR(160) PRIMARY KEY, owner_server VARCHAR(64) NOT NULL, "
                        + "ownership_token VARCHAR(64) NOT NULL DEFAULT '', fencing_token BIGINT NOT NULL DEFAULT 1, "
                        + "acquired_at BIGINT NOT NULL, heartbeat_at BIGINT NOT NULL DEFAULT 0, "
                        + "expires_at BIGINT NOT NULL DEFAULT 0, status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE', "
                        + "completed_at BIGINT NOT NULL DEFAULT 0)");
            }

            deliveryRepo.createTables(conn, stmt);
            guildDistRepo.createTables(conn, stmt);

            String intDef = type == StorageType.CLICKHOUSE ? "Int32 DEFAULT 0" : "INT NOT NULL DEFAULT 0";
            String bigIntDef = type == StorageType.CLICKHOUSE ? "Int64 DEFAULT 0" : "BIGINT NOT NULL DEFAULT 0";
            String strDef = type == StorageType.CLICKHOUSE ? "String DEFAULT ''" : "VARCHAR(64) NOT NULL DEFAULT ''";
            String statusDef = type == StorageType.CLICKHOUSE ? "String DEFAULT 'ACTIVE'" : "VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'";

            SqlDialectHelper.ensureColumn(stmt, playersTable, "total_qualified_days", intDef);
            SqlDialectHelper.ensureColumn(stmt, playersTable, "completed_streak_cycles", intDef);
            SqlDialectHelper.ensureColumn(stmt, playersTable, "total_streak_rewards", intDef);
            SqlDialectHelper.ensureColumn(stmt, playersTable, "total_referral_rewards", intDef);
            SqlDialectHelper.ensureColumn(stmt, playersTable, "version", bigIntDef);

            SqlDialectHelper.ensureColumn(stmt, guildsTable, "total_qualified_days", intDef);
            SqlDialectHelper.ensureColumn(stmt, guildsTable, "completed_streak_cycles", intDef);
            SqlDialectHelper.ensureColumn(stmt, guildsTable, "version", bigIntDef);
            SqlDialectHelper.ensureColumn(stmt, guildsTable, "last_fencing_token", bigIntDef);

            SqlDialectHelper.ensureColumn(stmt, locksTable, "ownership_token", strDef);
            SqlDialectHelper.ensureColumn(stmt, locksTable, "fencing_token", type == StorageType.CLICKHOUSE ? "Int64 DEFAULT 1" : "BIGINT NOT NULL DEFAULT 1");
            SqlDialectHelper.ensureColumn(stmt, locksTable, "heartbeat_at", bigIntDef);
            SqlDialectHelper.ensureColumn(stmt, locksTable, "expires_at", bigIntDef);
            SqlDialectHelper.ensureColumn(stmt, locksTable, "status", statusDef);
            SqlDialectHelper.ensureColumn(stmt, locksTable, "completed_at", bigIntDef);

            SqlDialectHelper.ensureIndex(conn, stmt, type, locksTable,
                    "idx_" + locksTable + "_status_exp", "status, expires_at", false);
            SqlDialectHelper.ensureIndex(conn, stmt, type, locksTable,
                    "idx_" + locksTable + "_status_done", "status, completed_at", false);

            runSchemaMigrations(conn);
        }
    }

    private void runSchemaMigrations(Connection conn) throws SQLException {
        int currentVersion = readSchemaVersion(conn);
        if (currentVersion >= TARGET_SCHEMA_VERSION) {
            return;
        }
        if (type == StorageType.CLICKHOUSE) {
            writeSchemaVersion(conn, TARGET_SCHEMA_VERSION);
            return;
        }

        SqlDialectHelper.executeInTransaction(conn, type, () -> {
            int rechecked = readSchemaVersion(conn);
            if (rechecked >= TARGET_SCHEMA_VERSION) {
                return;
            }
            if (rechecked < 2) {
                // Classify legacy claim locks cleanly without deleting completed locks or leaving stuck rollover locks.
                try (Statement s = conn.createStatement()) {
                    s.executeUpdate("UPDATE " + locksTable
                            + " SET status = 'EXPIRED', expires_at = acquired_at "
                            + "WHERE status = 'ACTIVE' AND expires_at = 0 "
                            + "AND (lock_key LIKE 'rollover:%' OR lock_key LIKE 'guild_rollover:%' OR lock_key LIKE 'guild_size_scan%')");
                    s.executeUpdate("UPDATE " + locksTable
                            + " SET status = 'COMPLETED', completed_at = acquired_at, expires_at = 0 "
                            + "WHERE status = 'ACTIVE' AND expires_at = 0");
                }
                deliveryRepo.migrateLegacyQueuedRows(conn);
            }
            writeSchemaVersion(conn, TARGET_SCHEMA_VERSION);
        });
    }

    private int readSchemaVersion(Connection conn) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT meta_value FROM " + metaTable + mod + " WHERE meta_key = 'schema_version'")) {
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    String val = rs.getString("meta_value");
                    if (val != null) {
                        try {
                            return Integer.parseInt(val.trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        }
        return 1;
    }

    private void writeSchemaVersion(Connection conn, int version) throws SQLException {
        String sql = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE meta_value = VALUES(meta_value), updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT (meta_key) DO UPDATE SET meta_value = excluded.meta_value, updated_at = excluded.updated_at";
        };
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, "schema_version");
            stmt.setString(2, Integer.toString(version));
            stmt.setLong(3, System.currentTimeMillis());
            stmt.executeUpdate();
        }
    }

    @Override
    public PluginState load() throws SQLException {
        PluginState state = new PluginState();
        String finalMod = SqlDialectHelper.finalMod(type);

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("SELECT meta_key, meta_value FROM " + metaTable + finalMod)) {
                while (rs.next()) {
                    String key = rs.getString("meta_key");
                    String value = rs.getString("meta_value");
                    if ("tracking_start_date".equals(key)) {
                        state.setTrackingStartDate(parseDate(value));
                    } else if ("last_processed_date".equals(key)) {
                        state.setLastProcessedDate(parseDate(value));
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery("SELECT online_date FROM " + onlineDatesTable + finalMod)) {
                while (rs.next()) {
                    LocalDate date = parseDate(rs.getString("online_date"));
                    if (date != null) {
                        state.getOnlineDates().add(date);
                    }
                }
            }

            Map<UUID, List<QueuedReward>> queuedByPlayer = new HashMap<>();
            loadActiveQueuedFromDeliveries(conn, null, queuedByPlayer);
            loadLegacyQueuedRowsFallback(conn, null, queuedByPlayer);

            try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + playersTable + finalMod)) {
                while (rs.next()) {
                    PlayerRecord record = readPlayerRow(rs, queuedByPlayer);
                    if (record != null) {
                        state.getPlayers().put(record.getUuid(), record);
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery("SELECT uuid, play_date, seconds FROM " + daysTable + finalMod)) {
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        LocalDate date = LocalDate.parse(rs.getString("play_date"));
                        long seconds = rs.getLong("seconds");
                        PlayerRecord record = state.getPlayers().computeIfAbsent(
                                uuid,
                                k -> new PlayerRecord(k, "Unknown")
                        );
                        record.loadDailySeconds(date, seconds);
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery("SELECT uuid, notify_date FROM " + notificationsTable + finalMod)) {
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        LocalDate date = LocalDate.parse(rs.getString("notify_date"));
                        PlayerRecord record = state.getPlayers().computeIfAbsent(
                                uuid,
                                k -> new PlayerRecord(k, "Unknown")
                        );
                        record.loadQualificationNotification(date);
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + guildsTable + finalMod)) {
                while (rs.next()) {
                    GuildRecord gRecord = readGuildRow(rs);
                    if (gRecord != null) {
                        state.getGuilds().put(gRecord.getGuildId(), gRecord);
                    }
                }
            }
        }

        return state;
    }

    private void loadActiveQueuedFromDeliveries(
            Connection conn,
            UUID filterUuid,
            Map<UUID, List<QueuedReward>> queuedByPlayer
    ) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        String deliveriesTable = prefix + "deliveries";
        String actionsTable = prefix + "delivery_actions";
        String sql = filterUuid == null
                ? "SELECT * FROM " + deliveriesTable + mod + " WHERE status IN ('PENDING', 'PARTIALLY_DELIVERED', 'RETRY_PENDING')"
                : "SELECT * FROM " + deliveriesTable + mod + " WHERE player_uuid = ? AND status IN ('PENDING', 'PARTIALLY_DELIVERED', 'RETRY_PENDING')";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            if (filterUuid != null) {
                stmt.setString(1, filterUuid.toString());
            }
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(rs.getString("player_uuid"));
                    } catch (IllegalArgumentException ignored) {
                        continue;
                    }
                    String deliveryId = rs.getString("delivery_id");
                    List<String> cmds = new ArrayList<>();
                    try (PreparedStatement aStmt = conn.prepareStatement(
                            "SELECT command_def FROM " + actionsTable + mod + " WHERE delivery_id = ? ORDER BY action_index ASC")) {
                        aStmt.setString(1, deliveryId);
                        try (ResultSet ars = aStmt.executeQuery()) {
                            while (ars.next()) {
                                cmds.add(ars.getString("command_def"));
                            }
                        }
                    }
                    boolean countKey = type == StorageType.CLICKHOUSE
                            ? rs.getInt("count_as_key") != 0
                            : rs.getBoolean("count_as_key");
                    queuedByPlayer.computeIfAbsent(uuid, ignored -> new ArrayList<>())
                            .add(new QueuedReward(
                                    deliveryId,
                                    rs.getString("kind"),
                                    rs.getInt("milestone"),
                                    rs.getString("reward_name"),
                                    cmds,
                                    rs.getString("message"),
                                    rs.getString("broadcast"),
                                    countKey,
                                    rs.getLong("created_at")
                            ));
                }
            }
        }
    }

    private void loadLegacyQueuedRowsFallback(
            Connection conn,
            UUID filterUuid,
            Map<UUID, List<QueuedReward>> queuedByPlayer
    ) throws SQLException {
        String mod = SqlDialectHelper.finalMod(type);
        String sql = filterUuid == null
                ? (type == StorageType.CLICKHOUSE
                        ? "SELECT claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at, active FROM " + queuedTable + mod
                        : "SELECT claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at FROM " + queuedTable)
                : (type == StorageType.CLICKHOUSE
                        ? "SELECT claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at, active FROM " + queuedTable + mod + " WHERE uuid = ?"
                        : "SELECT claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at FROM " + queuedTable + " WHERE uuid = ?");
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            if (filterUuid != null) {
                stmt.setString(1, filterUuid.toString());
            }
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    if (type == StorageType.CLICKHOUSE && rs.getInt("active") == 0) {
                        continue;
                    }
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        QueuedReward qr = readQueuedRow(rs);
                        List<QueuedReward> list = queuedByPlayer.computeIfAbsent(uuid, ignored -> new ArrayList<>());
                        if (list.stream().noneMatch(e -> e.claimId().equals(qr.claimId()))) {
                            list.add(qr);
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
    }

    private PlayerRecord readPlayerRow(ResultSet rs, Map<UUID, List<QueuedReward>> queuedByPlayer) throws SQLException {
        UUID uuid;
        try {
            uuid = UUID.fromString(rs.getString("uuid"));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        String name = rs.getString("name");
        PlayerRecord record = new PlayerRecord(uuid, name == null ? "Unknown" : name);
        record.loadRewardFields(
                name,
                rs.getInt("current_streak"),
                rs.getInt("longest_streak"),
                parseDate(rs.getString("last_processed_date")),
                parseDate(rs.getString("last_qualified_date")),
                rs.getString("pending_reward_id"),
                rs.getBoolean("reward_attempted"),
                rs.getBoolean("referral_milestone_claimed"),
                rs.getInt("streak_seasonal_keys"),
                rs.getInt("referral_seasonal_keys")
        );
        record.loadTotals(
                rs.getInt("total_qualified_days"),
                rs.getInt("completed_streak_cycles"),
                rs.getInt("total_streak_rewards"),
                rs.getInt("total_referral_rewards")
        );
        try {
            record.setRemoteVersion(rs.getLong("version"));
        } catch (SQLException ignored) {
        }
        record.loadClaimedStreakMilestones(parseIntSet(rs.getString("claimed_streak_milestones")));

        Set<Integer> referralSet = parseIntSet(rs.getString("claimed_referral_milestones"));
        if (referralSet.isEmpty() && record.isReferralMilestoneClaimed()) {
            int legacyReq = Math.max(1, plugin.getConfig().getInt("referrals.required-qualified-referrals", 10));
            referralSet.add(legacyReq);
        }
        record.loadClaimedReferralMilestones(referralSet);

        List<QueuedReward> queued = queuedByPlayer.get(uuid);
        if (queued != null) {
            record.loadQueuedRewards(queued);
        }
        return record;
    }

    private static QueuedReward readQueuedRow(ResultSet rs) throws SQLException {
        String rawCmds = rs.getString("commands");
        List<String> cmds = (rawCmds == null || rawCmds.isEmpty())
                ? List.of()
                : Arrays.asList(rawCmds.split("\n"));
        return new QueuedReward(
                rs.getString("claim_id"),
                rs.getString("kind"),
                rs.getInt("milestone"),
                rs.getString("reward_name"),
                cmds,
                rs.getString("message"),
                rs.getString("broadcast"),
                rs.getInt("count_as_key") != 0,
                rs.getLong("created_at")
        );
    }

    private GuildRecord readGuildRow(ResultSet rs) throws SQLException {
        long guildId = rs.getLong("guild_id");
        if (guildId <= 0L) {
            return null;
        }
        String gName = rs.getString("name");
        GuildRecord gRecord = new GuildRecord(guildId, gName == null ? ("Guild#" + guildId) : gName);
        gRecord.loadFields(
                gName,
                rs.getInt("current_streak"),
                rs.getInt("longest_streak"),
                parseDate(rs.getString("last_processed_date")),
                parseDate(rs.getString("last_qualified_date")),
                rs.getInt("last_qualified_members"),
                rs.getInt("total_rewards_granted"),
                parseIntSet(rs.getString("claimed_streak_milestones")),
                parseIntSet(rs.getString("claimed_size_milestones"))
        );
        gRecord.loadTotals(
                rs.getInt("total_qualified_days"),
                rs.getInt("completed_streak_cycles")
        );
        try {
            gRecord.setRemoteVersion(rs.getLong("version"));
            gRecord.setLastFencingToken(rs.getLong("last_fencing_token"));
        } catch (SQLException ignored) {
        }
        return gRecord;
    }

    @Override
    public Optional<PlayerRecord> loadPlayer(UUID uuid) throws SQLException {
        if (uuid == null) {
            return Optional.empty();
        }
        String finalMod = SqlDialectHelper.finalMod(type);
        String uuidStr = uuid.toString();
        try (Connection conn = dataSource.getConnection()) {
            Map<UUID, List<QueuedReward>> queuedByPlayer = new HashMap<>();
            loadActiveQueuedFromDeliveries(conn, uuid, queuedByPlayer);
            loadLegacyQueuedRowsFallback(conn, uuid, queuedByPlayer);

            PlayerRecord record = null;
            try (PreparedStatement pStmt = conn.prepareStatement(
                    "SELECT * FROM " + playersTable + finalMod + " WHERE uuid = ?")) {
                pStmt.setString(1, uuidStr);
                try (ResultSet rs = pStmt.executeQuery()) {
                    if (rs.next()) {
                        record = readPlayerRow(rs, queuedByPlayer);
                    }
                }
            }

            try (PreparedStatement dStmt = conn.prepareStatement(
                    "SELECT play_date, seconds FROM " + daysTable + finalMod + " WHERE uuid = ?")) {
                dStmt.setString(1, uuidStr);
                try (ResultSet rs = dStmt.executeQuery()) {
                    while (rs.next()) {
                        LocalDate date = parseDate(rs.getString("play_date"));
                        long seconds = rs.getLong("seconds");
                        if (date != null) {
                            if (record == null) {
                                record = new PlayerRecord(uuid, "Unknown");
                            }
                            record.loadDailySeconds(date, seconds);
                        }
                    }
                }
            }

            try (PreparedStatement nStmt = conn.prepareStatement(
                    "SELECT notify_date FROM " + notificationsTable + finalMod + " WHERE uuid = ?")) {
                nStmt.setString(1, uuidStr);
                try (ResultSet rs = nStmt.executeQuery()) {
                    while (rs.next()) {
                        LocalDate date = parseDate(rs.getString("notify_date"));
                        if (date != null) {
                            if (record == null) {
                                record = new PlayerRecord(uuid, "Unknown");
                            }
                            record.loadQualificationNotification(date);
                        }
                    }
                }
            }

            if (record == null && queuedByPlayer.containsKey(uuid)) {
                record = new PlayerRecord(uuid, "Unknown");
                record.loadQueuedRewards(queuedByPlayer.get(uuid));
            }
            return Optional.ofNullable(record);
        }
    }

    @Override
    public Optional<PlayerRecord> findPlayerByName(String name) throws SQLException {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String finalMod = SqlDialectHelper.finalMod(type);
        String lower = name.trim().toLowerCase(Locale.ROOT);
        UUID matchedUuid = null;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT uuid FROM " + playersTable + finalMod + " WHERE LOWER(name) = ? LIMIT 1")) {
            stmt.setString(1, lower);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    try {
                        matchedUuid = UUID.fromString(rs.getString("uuid"));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        return matchedUuid == null ? Optional.empty() : loadPlayer(matchedUuid);
    }

    @Override
    public Optional<GuildRecord> loadGuild(long guildId) throws SQLException {
        if (guildId <= 0L) {
            return Optional.empty();
        }
        String finalMod = SqlDialectHelper.finalMod(type);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT * FROM " + guildsTable + finalMod + " WHERE guild_id = ?")) {
            stmt.setLong(1, guildId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? Optional.ofNullable(readGuildRow(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public void save(PluginState state) throws SQLException {
        LocalDate trackingStart = state.getTrackingStartDate();
        LocalDate lastProcessed = state.getLastProcessedDate();
        Set<LocalDate> onlineDates = Set.copyOf(state.getOnlineDates());

        List<PlayerRecord> dirty = new ArrayList<>();
        List<PlayerRecord.Snapshot> snapshots = new ArrayList<>();
        for (PlayerRecord record : state.getPlayers().values()) {
            if (record.isDirty()) {
                dirty.add(record);
                snapshots.add(record.snapshot());
            }
        }

        List<GuildRecord> dirtyGuilds = new ArrayList<>();
        List<GuildRecord.Snapshot> guildSnapshots = new ArrayList<>();
        for (GuildRecord record : state.getGuilds().values()) {
            if (record.isDirty()) {
                dirtyGuilds.add(record);
                guildSnapshots.add(record.snapshot());
            }
        }

        long now = System.currentTimeMillis();
        try (Connection conn = dataSource.getConnection()) {
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                upsertMeta(conn, trackingStart, lastProcessed, now);
                upsertOnlineDates(conn, onlineDates, now);
                if (!snapshots.isEmpty()) {
                    upsertPlayersAndDays(conn, snapshots, now);
                    syncQueuedRewards(conn, snapshots, now);
                }
                if (!guildSnapshots.isEmpty()) {
                    upsertGuilds(conn, guildSnapshots, now);
                }
            });
        }

        markPlayersSaved(dirty, snapshots);
        for (int i = 0; i < dirtyGuilds.size(); i++) {
            GuildRecord.Snapshot gs = guildSnapshots.get(i);
            dirtyGuilds.get(i).markSaved(gs.version(), gs.adminOverwrite());
        }
    }

    @Override
    public void savePlayer(PlayerRecord record, PluginState metaSource) throws SQLException {
        if (record == null) {
            return;
        }
        PlayerRecord.Snapshot snap = record.snapshot();
        long now = System.currentTimeMillis();
        try (Connection conn = dataSource.getConnection()) {
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                if (metaSource != null) {
                    upsertOnlineDates(conn, Set.copyOf(metaSource.getOnlineDates()), now);
                }
                List<PlayerRecord.Snapshot> single = List.of(snap);
                upsertPlayersAndDays(conn, single, now);
                syncQueuedRewards(conn, single, now);
            });
        }
        markPlayersSaved(List.of(record), List.of(snap));
    }

    @Override
    public void saveGuild(GuildRecord record) throws SQLException {
        if (record == null) {
            return;
        }
        GuildRecord.Snapshot snap = record.snapshot();
        long now = System.currentTimeMillis();
        try (Connection conn = dataSource.getConnection()) {
            SqlDialectHelper.executeInTransaction(conn, type, () -> upsertGuilds(conn, List.of(snap), now));
        }
        record.markSaved(snap.version(), snap.adminOverwrite());
    }

    @Override
    public boolean saveGuildWithFencing(GuildRecord record, LeaseResult lease) throws SQLException {
        if (record == null) {
            return false;
        }
        GuildRecord.Snapshot snap = record.snapshot();
        long now = System.currentTimeMillis();

        if (type == StorageType.CLICKHOUSE || !getLockingCapability().supportsAtomicLeases()
                || lease == null || !lease.acquired()) {
            saveGuild(record);
            return true;
        }

        try (Connection conn = dataSource.getConnection()) {
            final boolean[] committed = {false};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                // 1. Validate lease is STILL active with our exact ownership_token.
                try (PreparedStatement checkLease = conn.prepareStatement(
                        "SELECT 1 FROM " + locksTable
                                + " WHERE lock_key = ? AND owner_server = ? AND ownership_token = ? "
                                + "AND status = 'ACTIVE' AND expires_at >= ?")) {
                    checkLease.setString(1, lease.lockKey());
                    checkLease.setString(2, lease.ownerServer());
                    checkLease.setString(3, lease.ownershipToken());
                    checkLease.setLong(4, now);
                    try (ResultSet rs = checkLease.executeQuery()) {
                        if (!rs.next()) {
                            return;
                        }
                    }
                }

                // 2. Ensure guild row exists cleanly.
                String insStub = SqlDialectHelper.isMysqlFamily(type)
                        ? "INSERT IGNORE INTO " + guildsTable
                                + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                                + "last_processed_date, last_qualified_date, last_qualified_members, total_rewards_granted, "
                                + "claimed_streak_milestones, claimed_size_milestones, version, last_fencing_token, updated_at) "
                                + "VALUES (?, ?, 0, 0, 0, 0, NULL, NULL, 0, 0, '', '', 0, 0, ?)"
                        : "INSERT INTO " + guildsTable
                                + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                                + "last_processed_date, last_qualified_date, last_qualified_members, total_rewards_granted, "
                                + "claimed_streak_milestones, claimed_size_milestones, version, last_fencing_token, updated_at) "
                                + "VALUES (?, ?, 0, 0, 0, 0, NULL, NULL, 0, 0, '', '', 0, 0, ?) ON CONFLICT (guild_id) DO NOTHING";
                try (PreparedStatement stub = conn.prepareStatement(insStub)) {
                    stub.setLong(1, snap.guildId());
                    stub.setString(2, snap.name() == null || snap.name().isBlank() ? ("Guild#" + snap.guildId()) : snap.name());
                    stub.setLong(3, now);
                    stub.executeUpdate();
                }

                // 3. Fenced conditional UPDATE: fails if a newer fencing_token already wrote!
                String fencedUpdate = "UPDATE " + guildsTable
                        + " SET name = ?, current_streak = ?, longest_streak = ?, total_qualified_days = ?, "
                        + "completed_streak_cycles = ?, last_processed_date = ?, last_qualified_date = ?, "
                        + "last_qualified_members = ?, claimed_streak_milestones = ?, claimed_size_milestones = ?, "
                        + "version = version + 1, last_fencing_token = ?, updated_at = ? "
                        + "WHERE guild_id = ? AND last_fencing_token <= ?";
                int updated;
                try (PreparedStatement upd = conn.prepareStatement(fencedUpdate)) {
                    upd.setString(1, snap.name() == null || snap.name().isBlank() ? ("Guild#" + snap.guildId()) : snap.name());
                    upd.setInt(2, snap.currentStreak());
                    upd.setInt(3, snap.longestStreak());
                    upd.setInt(4, snap.totalQualifiedDays());
                    upd.setInt(5, snap.completedStreakCycles());
                    upd.setString(6, dateString(snap.lastProcessedDate()));
                    upd.setString(7, dateString(snap.lastQualifiedDate()));
                    upd.setInt(8, snap.lastQualifiedMembers());
                    upd.setString(9, joinIntSet(snap.claimedStreakMilestones()));
                    upd.setString(10, joinIntSet(snap.claimedSizeMilestones()));
                    upd.setLong(11, lease.fencingToken());
                    upd.setLong(12, now);
                    upd.setLong(13, snap.guildId());
                    upd.setLong(14, lease.fencingToken());
                    updated = upd.executeUpdate();
                }
                committed[0] = (updated == 1);
            });
            if (committed[0]) {
                record.setLastFencingToken(lease.fencingToken());
                record.markSaved(snap.version(), snap.adminOverwrite());
                return true;
            }
            return false;
        }
    }

    private static void markPlayersSaved(List<PlayerRecord> dirty, List<PlayerRecord.Snapshot> snapshots) {
        for (int i = 0; i < dirty.size(); i++) {
            PlayerRecord.Snapshot s = snapshots.get(i);
            dirty.get(i).markSaved(
                    s.version(),
                    s.unsavedDailyDeltas(),
                    s.pendingEnqueueIds(),
                    s.fullDaysSyncNeeded(),
                    s.stateVersion(),
                    s.adminOverwrite(),
                    s.dirtyFields()
            );
        }
    }

    private void upsertGuilds(Connection conn, List<GuildRecord.Snapshot> snapshots, long now) throws SQLException {
        List<GuildRecord.Snapshot> adminSnaps = new ArrayList<>();
        List<GuildRecord.Snapshot> guardedSnaps = new ArrayList<>();
        for (GuildRecord.Snapshot s : snapshots) {
            if (s.adminOverwrite() || type == StorageType.CLICKHOUSE) {
                adminSnaps.add(s);
            } else {
                guardedSnaps.add(s);
            }
        }
        if (!adminSnaps.isEmpty()) {
            executeGuildUpsert(conn, guildUpsertSql(true), adminSnaps, now);
        }
        if (!guardedSnaps.isEmpty()) {
            executeGuildUpsert(conn, guildUpsertSql(false), guardedSnaps, now);
        }
    }

    private String guildUpsertSql(boolean overwriteAll) {
        if (type == StorageType.CLICKHOUSE) {
            return "INSERT INTO " + guildsTable
                    + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                    + "last_processed_date, last_qualified_date, "
                    + "last_qualified_members, total_rewards_granted, claimed_streak_milestones, claimed_size_milestones, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        }
        if (SqlDialectHelper.isMysqlFamily(type)) {
            if (overwriteAll) {
                return "INSERT INTO " + guildsTable
                        + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                        + "last_processed_date, last_qualified_date, "
                        + "last_qualified_members, total_rewards_granted, claimed_streak_milestones, claimed_size_milestones, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE name = VALUES(name), current_streak = VALUES(current_streak), "
                        + "longest_streak = VALUES(longest_streak), total_qualified_days = VALUES(total_qualified_days), "
                        + "completed_streak_cycles = VALUES(completed_streak_cycles), last_processed_date = VALUES(last_processed_date), "
                        + "last_qualified_date = VALUES(last_qualified_date), last_qualified_members = VALUES(last_qualified_members), "
                        + "total_rewards_granted = VALUES(total_rewards_granted), "
                        + "claimed_streak_milestones = VALUES(claimed_streak_milestones), "
                        + "claimed_size_milestones = VALUES(claimed_size_milestones), version = version + 1, updated_at = VALUES(updated_at)";
            }
            String older = "(last_processed_date IS NOT NULL AND (VALUES(last_processed_date) IS NULL OR last_processed_date > VALUES(last_processed_date)))";
            String sameDate = "(last_processed_date IS NOT NULL AND VALUES(last_processed_date) IS NOT NULL AND last_processed_date = VALUES(last_processed_date))";
            return "INSERT INTO " + guildsTable
                    + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                    + "last_processed_date, last_qualified_date, "
                    + "last_qualified_members, total_rewards_granted, claimed_streak_milestones, claimed_size_milestones, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE "
                    + "name = VALUES(name), "
                    + "current_streak = CASE WHEN " + older + " THEN current_streak WHEN " + sameDate + " THEN (CASE WHEN VALUES(completed_streak_cycles) > completed_streak_cycles THEN VALUES(current_streak) ELSE current_streak END) ELSE VALUES(current_streak) END, "
                    + "longest_streak = GREATEST(longest_streak, VALUES(longest_streak)), "
                    + "total_qualified_days = CASE WHEN " + older + " OR " + sameDate + " THEN total_qualified_days ELSE GREATEST(total_qualified_days, VALUES(total_qualified_days)) END, "
                    + "claimed_streak_milestones = CASE WHEN " + older + " THEN claimed_streak_milestones ELSE VALUES(claimed_streak_milestones) END, "
                    + "claimed_size_milestones = CASE WHEN " + older + " THEN claimed_size_milestones WHEN LENGTH(claimed_size_milestones) > LENGTH(VALUES(claimed_size_milestones)) THEN claimed_size_milestones ELSE VALUES(claimed_size_milestones) END, "
                    + "last_qualified_date = CASE WHEN last_qualified_date IS NOT NULL AND (VALUES(last_qualified_date) IS NULL OR last_qualified_date > VALUES(last_qualified_date)) THEN last_qualified_date ELSE VALUES(last_qualified_date) END, "
                    + "last_qualified_members = CASE WHEN " + older + " THEN last_qualified_members ELSE VALUES(last_qualified_members) END, "
                    + "total_rewards_granted = GREATEST(total_rewards_granted, VALUES(total_rewards_granted)), "
                    + "completed_streak_cycles = GREATEST(completed_streak_cycles, VALUES(completed_streak_cycles)), "
                    + "last_processed_date = CASE WHEN " + older + " THEN last_processed_date ELSE VALUES(last_processed_date) END, "
                    + "version = version + 1, updated_at = VALUES(updated_at)";
        }

        if (overwriteAll) {
            return "INSERT INTO " + guildsTable
                    + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                    + "last_processed_date, last_qualified_date, "
                    + "last_qualified_members, total_rewards_granted, claimed_streak_milestones, claimed_size_milestones, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON CONFLICT (guild_id) DO UPDATE SET name = excluded.name, current_streak = excluded.current_streak, "
                    + "longest_streak = excluded.longest_streak, total_qualified_days = excluded.total_qualified_days, "
                    + "completed_streak_cycles = excluded.completed_streak_cycles, last_processed_date = excluded.last_processed_date, "
                    + "last_qualified_date = excluded.last_qualified_date, last_qualified_members = excluded.last_qualified_members, "
                    + "total_rewards_granted = excluded.total_rewards_granted, "
                    + "claimed_streak_milestones = excluded.claimed_streak_milestones, "
                    + "claimed_size_milestones = excluded.claimed_size_milestones, version = " + guildsTable + ".version + 1, updated_at = excluded.updated_at";
        }
        String maxFn = SqlDialectHelper.maxFn(type);
        String gCol = guildsTable + ".last_processed_date";
        String older = "(" + gCol + " IS NOT NULL AND (excluded.last_processed_date IS NULL OR " + gCol + " > excluded.last_processed_date))";
        String sameDate = "(" + gCol + " IS NOT NULL AND excluded.last_processed_date IS NOT NULL AND " + gCol + " = excluded.last_processed_date)";
        return "INSERT INTO " + guildsTable
                + " (guild_id, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                + "last_processed_date, last_qualified_date, "
                + "last_qualified_members, total_rewards_granted, claimed_streak_milestones, claimed_size_milestones, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (guild_id) DO UPDATE SET "
                + "name = excluded.name, "
                + "current_streak = CASE WHEN " + older + " THEN " + guildsTable + ".current_streak WHEN " + sameDate + " THEN (CASE WHEN excluded.completed_streak_cycles > " + guildsTable + ".completed_streak_cycles THEN excluded.current_streak ELSE " + guildsTable + ".current_streak END) ELSE excluded.current_streak END, "
                + "longest_streak = " + maxFn + "(" + guildsTable + ".longest_streak, excluded.longest_streak), "
                + "total_qualified_days = CASE WHEN " + older + " OR " + sameDate + " THEN " + guildsTable + ".total_qualified_days ELSE " + maxFn + "(" + guildsTable + ".total_qualified_days, excluded.total_qualified_days) END, "
                + "completed_streak_cycles = " + maxFn + "(" + guildsTable + ".completed_streak_cycles, excluded.completed_streak_cycles), "
                + "last_processed_date = CASE WHEN " + older + " THEN " + gCol + " ELSE excluded.last_processed_date END, "
                + "last_qualified_date = CASE WHEN " + guildsTable + ".last_qualified_date IS NOT NULL AND (excluded.last_qualified_date IS NULL OR " + guildsTable + ".last_qualified_date > excluded.last_qualified_date) THEN " + guildsTable + ".last_qualified_date ELSE excluded.last_qualified_date END, "
                + "last_qualified_members = CASE WHEN " + older + " THEN " + guildsTable + ".last_qualified_members ELSE excluded.last_qualified_members END, "
                + "total_rewards_granted = " + maxFn + "(" + guildsTable + ".total_rewards_granted, excluded.total_rewards_granted), "
                + "claimed_streak_milestones = CASE WHEN " + older + " THEN " + guildsTable + ".claimed_streak_milestones ELSE excluded.claimed_streak_milestones END, "
                + "claimed_size_milestones = CASE WHEN " + older + " THEN " + guildsTable + ".claimed_size_milestones WHEN LENGTH(" + guildsTable + ".claimed_size_milestones) > LENGTH(excluded.claimed_size_milestones) THEN " + guildsTable + ".claimed_size_milestones ELSE excluded.claimed_size_milestones END, "
                + "version = " + guildsTable + ".version + 1, updated_at = excluded.updated_at";
    }

    private void executeGuildUpsert(Connection conn, String sql, List<GuildRecord.Snapshot> snapshots, long now) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (GuildRecord.Snapshot s : snapshots) {
                stmt.setLong(1, s.guildId());
                stmt.setString(2, s.name() == null || s.name().isBlank() ? ("Guild#" + s.guildId()) : s.name());
                stmt.setInt(3, s.currentStreak());
                stmt.setInt(4, s.longestStreak());
                stmt.setInt(5, s.totalQualifiedDays());
                stmt.setInt(6, s.completedStreakCycles());
                stmt.setString(7, dateString(s.lastProcessedDate()));
                stmt.setString(8, dateString(s.lastQualifiedDate()));
                stmt.setInt(9, s.lastQualifiedMembers());
                stmt.setInt(10, s.totalRewardsGranted());
                stmt.setString(11, joinIntSet(s.claimedStreakMilestones()));
                stmt.setString(12, joinIntSet(s.claimedSizeMilestones()));
                stmt.setLong(13, now);
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private void upsertMeta(Connection conn, LocalDate trackingStart, LocalDate lastProcessed, long now) throws SQLException {
        String sql = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE meta_value = VALUES(meta_value), updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + metaTable + " (meta_key, meta_value, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT (meta_key) DO UPDATE SET meta_value = excluded.meta_value, updated_at = excluded.updated_at";
        };
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, "tracking_start_date");
            stmt.setString(2, dateString(trackingStart));
            stmt.setLong(3, now);
            stmt.addBatch();

            stmt.setString(1, "last_processed_date");
            stmt.setString(2, dateString(lastProcessed));
            stmt.setLong(3, now);
            stmt.addBatch();

            stmt.executeBatch();
        }
    }

    private void upsertOnlineDates(Connection conn, Set<LocalDate> dates, long now) throws SQLException {
        if (dates.isEmpty()) {
            return;
        }
        String sql = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + onlineDatesTable + " (online_date, updated_at) VALUES (?, ?) "
                    + "ON DUPLICATE KEY UPDATE updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + onlineDatesTable + " (online_date, updated_at) VALUES (?, ?)";
            default -> "INSERT INTO " + onlineDatesTable + " (online_date, updated_at) VALUES (?, ?) "
                    + "ON CONFLICT (online_date) DO UPDATE SET updated_at = excluded.updated_at";
        };
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (LocalDate date : dates) {
                stmt.setString(1, date.toString());
                stmt.setLong(2, now);
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private enum PlayerUpsertMode {
        PLAYTIME_ONLY,
        GUARDED_STATE,
        OVERWRITE
    }

    private String playerUpsertSql(PlayerUpsertMode mode) {
        if (type == StorageType.CLICKHOUSE) {
            return "INSERT INTO " + playersTable
                    + " (uuid, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                    + "total_streak_rewards, total_referral_rewards, last_processed_date, last_qualified_date, "
                    + "pending_reward_id, reward_attempted, referral_milestone_claimed, streak_seasonal_keys, "
                    + "referral_seasonal_keys, claimed_streak_milestones, claimed_referral_milestones, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        }
        String insertHead = "INSERT INTO " + playersTable
                + " (uuid, name, current_streak, longest_streak, total_qualified_days, completed_streak_cycles, "
                + "total_streak_rewards, total_referral_rewards, last_processed_date, last_qualified_date, "
                + "pending_reward_id, reward_attempted, referral_milestone_claimed, streak_seasonal_keys, "
                + "referral_seasonal_keys, claimed_streak_milestones, claimed_referral_milestones, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ";

        if (SqlDialectHelper.isMysqlFamily(type)) {
            if (mode == PlayerUpsertMode.PLAYTIME_ONLY) {
                return insertHead + "ON DUPLICATE KEY UPDATE "
                        + "name = COALESCE(NULLIF(VALUES(name), 'Unknown'), name), "
                        + "updated_at = VALUES(updated_at)";
            }
            if (mode == PlayerUpsertMode.OVERWRITE) {
                return insertHead + "ON DUPLICATE KEY UPDATE name = VALUES(name), current_streak = VALUES(current_streak), "
                        + "longest_streak = VALUES(longest_streak), total_qualified_days = VALUES(total_qualified_days), "
                        + "completed_streak_cycles = VALUES(completed_streak_cycles), "
                        + "total_streak_rewards = VALUES(total_streak_rewards), total_referral_rewards = VALUES(total_referral_rewards), "
                        + "last_processed_date = VALUES(last_processed_date), "
                        + "last_qualified_date = VALUES(last_qualified_date), pending_reward_id = VALUES(pending_reward_id), "
                        + "reward_attempted = VALUES(reward_attempted), referral_milestone_claimed = VALUES(referral_milestone_claimed), "
                        + "streak_seasonal_keys = VALUES(streak_seasonal_keys), referral_seasonal_keys = VALUES(referral_seasonal_keys), "
                        + "claimed_streak_milestones = VALUES(claimed_streak_milestones), "
                        + "claimed_referral_milestones = VALUES(claimed_referral_milestones), version = version + 1, updated_at = VALUES(updated_at)";
            }
            String older = "(last_processed_date IS NOT NULL AND (VALUES(last_processed_date) IS NULL OR last_processed_date > VALUES(last_processed_date)))";
            String sameDate = "(last_processed_date IS NOT NULL AND VALUES(last_processed_date) IS NOT NULL AND last_processed_date = VALUES(last_processed_date))";
            return insertHead + "ON DUPLICATE KEY UPDATE "
                    + "name = COALESCE(NULLIF(VALUES(name), 'Unknown'), name), "
                    + "current_streak = CASE WHEN " + older + " THEN current_streak WHEN " + sameDate + " THEN (CASE WHEN VALUES(completed_streak_cycles) > completed_streak_cycles THEN VALUES(current_streak) ELSE current_streak END) ELSE VALUES(current_streak) END, "
                    + "longest_streak = GREATEST(longest_streak, VALUES(longest_streak)), "
                    + "total_qualified_days = CASE WHEN " + older + " OR " + sameDate + " THEN total_qualified_days ELSE GREATEST(total_qualified_days, VALUES(total_qualified_days)) END, "
                    + "last_qualified_date = CASE WHEN last_qualified_date IS NOT NULL AND (VALUES(last_qualified_date) IS NULL OR last_qualified_date > VALUES(last_qualified_date)) THEN last_qualified_date ELSE VALUES(last_qualified_date) END, "
                    + "claimed_streak_milestones = CASE WHEN " + older + " THEN claimed_streak_milestones WHEN " + sameDate + " THEN (CASE WHEN VALUES(total_streak_rewards) > total_streak_rewards OR VALUES(completed_streak_cycles) > completed_streak_cycles THEN VALUES(claimed_streak_milestones) ELSE claimed_streak_milestones END) ELSE VALUES(claimed_streak_milestones) END, "
                    + "pending_reward_id = CASE WHEN " + older + " THEN pending_reward_id ELSE VALUES(pending_reward_id) END, "
                    + "reward_attempted = CASE WHEN " + older + " THEN reward_attempted ELSE VALUES(reward_attempted) END, "
                    + "referral_milestone_claimed = (referral_milestone_claimed OR VALUES(referral_milestone_claimed)), "
                    + "claimed_referral_milestones = CASE WHEN " + older + " THEN claimed_referral_milestones ELSE VALUES(claimed_referral_milestones) END, "
                    + "streak_seasonal_keys = GREATEST(streak_seasonal_keys, VALUES(streak_seasonal_keys)), "
                    + "referral_seasonal_keys = GREATEST(referral_seasonal_keys, VALUES(referral_seasonal_keys)), "
                    + "completed_streak_cycles = GREATEST(completed_streak_cycles, VALUES(completed_streak_cycles)), "
                    + "total_streak_rewards = GREATEST(total_streak_rewards, VALUES(total_streak_rewards)), "
                    + "total_referral_rewards = GREATEST(total_referral_rewards, VALUES(total_referral_rewards)), "
                    + "last_processed_date = CASE WHEN " + older + " THEN last_processed_date ELSE VALUES(last_processed_date) END, "
                    + "version = version + 1, updated_at = VALUES(updated_at)";
        }

        if (mode == PlayerUpsertMode.PLAYTIME_ONLY) {
            return insertHead + "ON CONFLICT (uuid) DO UPDATE SET "
                    + "name = COALESCE(NULLIF(excluded.name, 'Unknown'), " + playersTable + ".name), "
                    + "updated_at = excluded.updated_at";
        }
        if (mode == PlayerUpsertMode.OVERWRITE) {
            return insertHead + "ON CONFLICT (uuid) DO UPDATE SET name = excluded.name, current_streak = excluded.current_streak, "
                    + "longest_streak = excluded.longest_streak, total_qualified_days = excluded.total_qualified_days, "
                    + "completed_streak_cycles = excluded.completed_streak_cycles, "
                    + "total_streak_rewards = excluded.total_streak_rewards, total_referral_rewards = excluded.total_referral_rewards, "
                    + "last_processed_date = excluded.last_processed_date, "
                    + "last_qualified_date = excluded.last_qualified_date, pending_reward_id = excluded.pending_reward_id, "
                    + "reward_attempted = excluded.reward_attempted, referral_milestone_claimed = excluded.referral_milestone_claimed, "
                    + "streak_seasonal_keys = excluded.streak_seasonal_keys, referral_seasonal_keys = excluded.referral_seasonal_keys, "
                    + "claimed_streak_milestones = excluded.claimed_streak_milestones, "
                    + "claimed_referral_milestones = excluded.claimed_referral_milestones, "
                    + "version = " + playersTable + ".version + 1, updated_at = excluded.updated_at";
        }
        String maxFn = SqlDialectHelper.maxFn(type);
        String pCol = playersTable + ".last_processed_date";
        String older = "(" + pCol + " IS NOT NULL AND (excluded.last_processed_date IS NULL OR " + pCol + " > excluded.last_processed_date))";
        String sameDate = "(" + pCol + " IS NOT NULL AND excluded.last_processed_date IS NOT NULL AND " + pCol + " = excluded.last_processed_date)";
        return insertHead + "ON CONFLICT (uuid) DO UPDATE SET "
                + "name = COALESCE(NULLIF(excluded.name, 'Unknown'), " + playersTable + ".name), "
                + "current_streak = CASE WHEN " + older + " THEN " + playersTable + ".current_streak WHEN " + sameDate + " THEN (CASE WHEN excluded.completed_streak_cycles > " + playersTable + ".completed_streak_cycles THEN excluded.current_streak ELSE " + playersTable + ".current_streak END) ELSE excluded.current_streak END, "
                + "longest_streak = " + maxFn + "(" + playersTable + ".longest_streak, excluded.longest_streak), "
                + "total_qualified_days = CASE WHEN " + older + " OR " + sameDate + " THEN " + playersTable + ".total_qualified_days ELSE " + maxFn + "(" + playersTable + ".total_qualified_days, excluded.total_qualified_days) END, "
                + "completed_streak_cycles = " + maxFn + "(" + playersTable + ".completed_streak_cycles, excluded.completed_streak_cycles), "
                + "total_streak_rewards = " + maxFn + "(" + playersTable + ".total_streak_rewards, excluded.total_streak_rewards), "
                + "total_referral_rewards = " + maxFn + "(" + playersTable + ".total_referral_rewards, excluded.total_referral_rewards), "
                + "last_processed_date = CASE WHEN " + older + " THEN " + pCol + " ELSE excluded.last_processed_date END, "
                + "last_qualified_date = CASE WHEN " + playersTable + ".last_qualified_date IS NOT NULL AND (excluded.last_qualified_date IS NULL OR " + playersTable + ".last_qualified_date > excluded.last_qualified_date) THEN " + playersTable + ".last_qualified_date ELSE excluded.last_qualified_date END, "
                + "pending_reward_id = CASE WHEN " + older + " THEN " + playersTable + ".pending_reward_id ELSE excluded.pending_reward_id END, "
                + "reward_attempted = CASE WHEN " + older + " THEN " + playersTable + ".reward_attempted ELSE excluded.reward_attempted END, "
                + "referral_milestone_claimed = (" + playersTable + ".referral_milestone_claimed OR excluded.referral_milestone_claimed), "
                + "streak_seasonal_keys = " + maxFn + "(" + playersTable + ".streak_seasonal_keys, excluded.streak_seasonal_keys), "
                + "referral_seasonal_keys = " + maxFn + "(" + playersTable + ".referral_seasonal_keys, excluded.referral_seasonal_keys), "
                + "claimed_streak_milestones = CASE WHEN " + older + " THEN " + playersTable + ".claimed_streak_milestones WHEN " + sameDate + " THEN (CASE WHEN excluded.total_streak_rewards > " + playersTable + ".total_streak_rewards OR excluded.completed_streak_cycles > " + playersTable + ".completed_streak_cycles THEN excluded.claimed_streak_milestones ELSE " + playersTable + ".claimed_streak_milestones END) ELSE excluded.claimed_streak_milestones END, "
                + "claimed_referral_milestones = CASE WHEN " + older + " THEN " + playersTable + ".claimed_referral_milestones ELSE excluded.claimed_referral_milestones END, "
                + "version = " + playersTable + ".version + 1, updated_at = excluded.updated_at";
    }

    private void upsertPlayersAndDays(Connection conn, List<PlayerRecord.Snapshot> snapshots, long now) throws SQLException {
        String daySqlDelta = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE seconds = seconds + ?, updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?)";
            default -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (uuid, play_date) DO UPDATE SET seconds = " + daysTable + ".seconds + ?, updated_at = excluded.updated_at";
        };
        String daySqlAbsolute = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE seconds = VALUES(seconds), updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?)";
            default -> "INSERT INTO " + daysTable + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (uuid, play_date) DO UPDATE SET seconds = excluded.seconds, updated_at = excluded.updated_at";
        };

        String notifySql = switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + notificationsTable + " (uuid, notify_date, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + notificationsTable + " (uuid, notify_date, updated_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + notificationsTable + " (uuid, notify_date, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT (uuid, notify_date) DO UPDATE SET updated_at = excluded.updated_at";
        };

        List<PlayerRecord.Snapshot> playtimeOnlySnaps = new ArrayList<>();
        List<PlayerRecord.Snapshot> guardedStateSnaps = new ArrayList<>();
        List<PlayerRecord.Snapshot> overwriteSnaps = new ArrayList<>();
        for (PlayerRecord.Snapshot s : snapshots) {
            if (type == StorageType.CLICKHOUSE || s.adminOverwrite()) {
                overwriteSnaps.add(s);
            } else if (s.stateDirty() || s.fullDaysSyncNeeded()) {
                guardedStateSnaps.add(s);
            } else {
                playtimeOnlySnaps.add(s);
            }
        }

        if (!playtimeOnlySnaps.isEmpty()) {
            executePlayerBatch(conn, playerUpsertSql(PlayerUpsertMode.PLAYTIME_ONLY), playtimeOnlySnaps, now);
        }
        if (!guardedStateSnaps.isEmpty()) {
            executePlayerBatch(conn, playerUpsertSql(PlayerUpsertMode.GUARDED_STATE), guardedStateSnaps, now);
        }
        if (!overwriteSnaps.isEmpty()) {
            executePlayerBatch(conn, playerUpsertSql(PlayerUpsertMode.OVERWRITE), overwriteSnaps, now);
        }

        try (PreparedStatement dDeltaStmt = conn.prepareStatement(daySqlDelta);
             PreparedStatement dAbsStmt = conn.prepareStatement(daySqlAbsolute);
             PreparedStatement nStmt = conn.prepareStatement(notifySql)) {
            boolean hasDeltaBatch = false;
            boolean hasAbsBatch = false;
            boolean hasNotifyBatch = false;
            for (PlayerRecord.Snapshot s : snapshots) {
                String uuidStr = s.uuid().toString();
                if (s.fullDaysSyncNeeded() || type == StorageType.CLICKHOUSE) {
                    for (Map.Entry<LocalDate, Long> day : s.dailySeconds().entrySet()) {
                        dAbsStmt.setString(1, uuidStr);
                        dAbsStmt.setString(2, day.getKey().toString());
                        dAbsStmt.setLong(3, day.getValue());
                        dAbsStmt.setLong(4, now);
                        dAbsStmt.addBatch();
                        hasAbsBatch = true;
                    }
                } else {
                    for (Map.Entry<LocalDate, Long> deltaEntry : s.unsavedDailyDeltas().entrySet()) {
                        long delta = deltaEntry.getValue();
                        if (delta <= 0L) {
                            continue;
                        }
                        dDeltaStmt.setString(1, uuidStr);
                        dDeltaStmt.setString(2, deltaEntry.getKey().toString());
                        dDeltaStmt.setLong(3, s.dailySeconds().getOrDefault(deltaEntry.getKey(), delta));
                        dDeltaStmt.setLong(4, now);
                        dDeltaStmt.setLong(5, delta);
                        dDeltaStmt.addBatch();
                        hasDeltaBatch = true;
                    }
                }

                for (LocalDate notifyDate : s.qualificationNotifications()) {
                    nStmt.setString(1, uuidStr);
                    nStmt.setString(2, notifyDate.toString());
                    nStmt.setLong(3, now);
                    nStmt.addBatch();
                    hasNotifyBatch = true;
                }
            }

            if (hasAbsBatch) {
                dAbsStmt.executeBatch();
            }
            if (hasDeltaBatch) {
                dDeltaStmt.executeBatch();
            }
            if (hasNotifyBatch) {
                nStmt.executeBatch();
            }
        }
    }

    private void executePlayerBatch(Connection conn, String sql, List<PlayerRecord.Snapshot> snapshots, long now) throws SQLException {
        try (PreparedStatement pStmt = conn.prepareStatement(sql)) {
            for (PlayerRecord.Snapshot s : snapshots) {
                String uuidStr = s.uuid().toString();
                pStmt.setString(1, uuidStr);
                pStmt.setString(2, s.name() == null || s.name().isBlank() ? "Unknown" : s.name());
                pStmt.setInt(3, s.currentStreak());
                pStmt.setInt(4, s.longestStreak());
                pStmt.setInt(5, s.totalQualifiedDays());
                pStmt.setInt(6, s.completedStreakCycles());
                pStmt.setInt(7, s.totalStreakRewardsClaimed());
                pStmt.setInt(8, s.totalReferralRewardsClaimed());
                pStmt.setString(9, dateString(s.lastProcessedDate()));
                pStmt.setString(10, dateString(s.lastQualifiedDate()));
                pStmt.setString(11, s.pendingRewardId());
                if (type == StorageType.CLICKHOUSE) {
                    pStmt.setInt(12, s.rewardAttempted() ? 1 : 0);
                    pStmt.setInt(13, s.referralMilestoneClaimed() ? 1 : 0);
                } else {
                    pStmt.setBoolean(12, s.rewardAttempted());
                    pStmt.setBoolean(13, s.referralMilestoneClaimed());
                }
                pStmt.setInt(14, s.streakSeasonalKeys());
                pStmt.setInt(15, s.referralSeasonalKeys());
                pStmt.setString(16, joinIntSet(s.claimedStreakMilestones()));
                pStmt.setString(17, joinIntSet(s.claimedReferralMilestones()));
                pStmt.setLong(18, now);
                pStmt.addBatch();
            }
            pStmt.executeBatch();
        }
    }

    private void syncQueuedRewards(Connection conn, List<PlayerRecord.Snapshot> snapshots, long now) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return;
        }
        String delSql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + prefix + "deliveries "
                        + "(delivery_id, player_uuid, player_name, kind, milestone, reward_id, reward_name, "
                        + "require_online, count_as_key, message, broadcast, created_at, updated_at, attempt_count, "
                        + "next_retry_at, status, processing_server, lease_expires_at, fencing_token, last_error, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 'PENDING', '', 0, 0, '', 0)"
                : "INSERT INTO " + prefix + "deliveries "
                        + "(delivery_id, player_uuid, player_name, kind, milestone, reward_id, reward_name, "
                        + "require_online, count_as_key, message, broadcast, created_at, updated_at, attempt_count, "
                        + "next_retry_at, status, processing_server, lease_expires_at, fencing_token, last_error, completed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 'PENDING', '', 0, 0, '', 0) "
                        + "ON CONFLICT (delivery_id) DO NOTHING";
        boolean hasAny = false;
        List<DeliveryAction> actions = new ArrayList<>();
        try (PreparedStatement ins = conn.prepareStatement(delSql)) {
            for (PlayerRecord.Snapshot s : snapshots) {
                if (s.pendingEnqueueIds().isEmpty()) {
                    continue;
                }
                String uuidStr = s.uuid().toString();
                String playerName = s.name() == null || s.name().isBlank() ? "Unknown" : s.name();
                for (QueuedReward qr : s.queuedRewards()) {
                    if (!s.pendingEnqueueIds().contains(qr.claimId())) {
                        continue;
                    }
                    ins.setString(1, qr.claimId());
                    ins.setString(2, uuidStr);
                    ins.setString(3, playerName);
                    ins.setString(4, qr.kind());
                    ins.setInt(5, qr.milestone());
                    ins.setString(6, qr.kind() + ":" + qr.milestone());
                    ins.setString(7, qr.rewardName());
                    ins.setBoolean(8, true);
                    ins.setBoolean(9, qr.countAsSeasonalKey());
                    ins.setString(10, qr.message());
                    ins.setString(11, qr.broadcast());
                    ins.setLong(12, qr.createdAt() > 0L ? qr.createdAt() : now);
                    ins.setLong(13, now);
                    ins.addBatch();
                    hasAny = true;

                    for (int i = 0; i < qr.commands().size(); i++) {
                        actions.add(DeliveryAction.create(qr.claimId(), i, qr.commands().get(i)));
                    }
                }
            }
            if (hasAny) {
                ins.executeBatch();
            }
        }
        if (!actions.isEmpty()) {
            String actSql = SqlDialectHelper.isMysqlFamily(type)
                    ? "INSERT IGNORE INTO " + prefix + "delivery_actions "
                            + "(action_id, delivery_id, action_index, command_def, action_type, idempotency_key, "
                            + "status, attempt_count, last_attempt_at, completed_at, last_error) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    : "INSERT INTO " + prefix + "delivery_actions "
                            + "(action_id, delivery_id, action_index, command_def, action_type, idempotency_key, "
                            + "status, attempt_count, last_attempt_at, completed_at, last_error) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (action_id) DO NOTHING";
            try (PreparedStatement actStmt = conn.prepareStatement(actSql)) {
                for (DeliveryAction a : actions) {
                    actStmt.setString(1, a.actionId());
                    actStmt.setString(2, a.deliveryId());
                    actStmt.setInt(3, a.actionIndex());
                    actStmt.setString(4, a.commandOrDefinition());
                    actStmt.setString(5, a.actionType().name());
                    actStmt.setString(6, a.idempotencyKey());
                    actStmt.setString(7, a.status().name());
                    actStmt.setInt(8, a.attemptCount());
                    actStmt.setLong(9, a.lastAttemptAt());
                    actStmt.setLong(10, a.completedAt());
                    actStmt.setString(11, a.lastError());
                    actStmt.addBatch();
                }
                actStmt.executeBatch();
            }
        }
    }

    @Override
    public boolean tryClaimLock(String lockKey, String ownerServer) throws SQLException {
        if (lockKey == null || lockKey.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (type == StorageType.CLICKHOUSE) {
            if (plugin.getConfig().getBoolean("network.multi-server", false)) {
                return false;
            }
            try (Connection conn = dataSource.getConnection()) {
                try (PreparedStatement check = conn.prepareStatement(
                        "SELECT status FROM " + locksTable + " FINAL WHERE lock_key = ? LIMIT 1")) {
                    check.setString(1, lockKey);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            return false;
                        }
                    }
                }
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO " + locksTable
                                + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                                + "VALUES (?, ?, ?, 1, ?, ?, 0, 'COMPLETED', ?)")) {
                    ins.setString(1, lockKey);
                    ins.setString(2, ownerServer);
                    ins.setString(3, UUID.randomUUID().toString());
                    ins.setLong(4, now);
                    ins.setLong(5, now);
                    ins.setLong(6, now);
                    ins.executeUpdate();
                    return true;
                }
            }
        }
        String sql = SqlDialectHelper.isMysqlFamily(type)
                ? "INSERT IGNORE INTO " + locksTable
                        + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                        + "VALUES (?, ?, ?, 1, ?, ?, 0, 'COMPLETED', ?)"
                : "INSERT INTO " + locksTable
                        + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                        + "VALUES (?, ?, ?, 1, ?, ?, 0, 'COMPLETED', ?) ON CONFLICT (lock_key) DO NOTHING";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, lockKey);
            stmt.setString(2, ownerServer);
            stmt.setString(3, UUID.randomUUID().toString());
            stmt.setLong(4, now);
            stmt.setLong(5, now);
            stmt.setLong(6, now);
            return stmt.executeUpdate() == 1;
        }
    }

    @Override
    public boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) throws SQLException {
        return tryAcquireLeaseResult(leaseKey, ownerServer, ttlMillis).acquired();
    }

    @Override
    public LeaseResult tryAcquireLeaseResult(String leaseKey, String ownerServer, long ttlMillis) throws SQLException {
        if (leaseKey == null || leaseKey.isBlank() || ownerServer == null || ownerServer.isBlank()) {
            return LeaseResult.failed(leaseKey);
        }
        long now = System.currentTimeMillis();
        long expiresAt = now + Math.max(1000L, ttlMillis);
        String token = UUID.randomUUID().toString();

        if (type == StorageType.CLICKHOUSE) {
            if (plugin.getConfig().getBoolean("network.multi-server", false)) {
                return LeaseResult.failed(leaseKey);
            }
            try (Connection conn = dataSource.getConnection()) {
                long prevFence = 0L;
                try (PreparedStatement check = conn.prepareStatement(
                        "SELECT fencing_token, expires_at, status FROM " + locksTable + " FINAL WHERE lock_key = ? LIMIT 1")) {
                    check.setString(1, leaseKey);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            String st = rs.getString("status");
                            long exp = rs.getLong("expires_at");
                            prevFence = rs.getLong("fencing_token");
                            if ("COMPLETED".equals(st) || ("ACTIVE".equals(st) && exp >= now)) {
                                return LeaseResult.failed(leaseKey);
                            }
                        }
                    }
                }
                long nextFence = prevFence + 1L;
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO " + locksTable
                                + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', 0)")) {
                    ins.setString(1, leaseKey);
                    ins.setString(2, ownerServer);
                    ins.setString(3, token);
                    ins.setLong(4, nextFence);
                    ins.setLong(5, now);
                    ins.setLong(6, now);
                    ins.setLong(7, expiresAt);
                    ins.executeUpdate();
                }
                return new LeaseResult(true, leaseKey, ownerServer, token, nextFence, now, now, expiresAt, "ACTIVE");
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            final LeaseResult[] result = {LeaseResult.failed(leaseKey)};
            SqlDialectHelper.executeInTransaction(conn, type, () -> {
                // 1. Take over expired or released lease atomically with incremented fencing token (never overwrite COMPLETED).
                int wonUpdate;
                try (PreparedStatement takeover = conn.prepareStatement(
                        "UPDATE " + locksTable
                                + " SET owner_server = ?, ownership_token = ?, fencing_token = fencing_token + 1, "
                                + "acquired_at = ?, heartbeat_at = ?, expires_at = ?, status = 'ACTIVE', completed_at = 0 "
                                + "WHERE lock_key = ? AND status <> 'COMPLETED' "
                                + "AND (status IN ('RELEASED', 'EXPIRED') OR expires_at < ?)")) {
                    takeover.setString(1, ownerServer);
                    takeover.setString(2, token);
                    takeover.setLong(3, now);
                    takeover.setLong(4, now);
                    takeover.setLong(5, expiresAt);
                    takeover.setString(6, leaseKey);
                    takeover.setLong(7, now);
                    wonUpdate = takeover.executeUpdate();
                }

                boolean won = wonUpdate == 1;
                if (!won) {
                    String insSql = SqlDialectHelper.isMysqlFamily(type)
                            ? "INSERT IGNORE INTO " + locksTable
                                    + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                                    + "VALUES (?, ?, ?, 1, ?, ?, ?, 'ACTIVE', 0)"
                            : "INSERT INTO " + locksTable
                                    + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                                    + "VALUES (?, ?, ?, 1, ?, ?, ?, 'ACTIVE', 0) ON CONFLICT (lock_key) DO NOTHING";
                    try (PreparedStatement ins = conn.prepareStatement(insSql)) {
                        ins.setString(1, leaseKey);
                        ins.setString(2, ownerServer);
                        ins.setString(3, token);
                        ins.setLong(4, now);
                        ins.setLong(5, now);
                        ins.setLong(6, expiresAt);
                        won = ins.executeUpdate() == 1;
                    }
                }

                if (won) {
                    try (PreparedStatement sel = conn.prepareStatement(
                            "SELECT fencing_token FROM " + locksTable + " WHERE lock_key = ? AND ownership_token = ?")) {
                        sel.setString(1, leaseKey);
                        sel.setString(2, token);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (rs.next()) {
                                long fence = rs.getLong("fencing_token");
                                result[0] = new LeaseResult(true, leaseKey, ownerServer, token, fence, now, now, expiresAt, "ACTIVE");
                            }
                        }
                    }
                }
            });
            return result[0];
        }
    }

    @Override
    public boolean renewLease(LeaseResult lease, long ttlMillis) throws SQLException {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        long now = System.currentTimeMillis();
        long newExp = now + Math.max(1000L, ttlMillis);
        if (type == StorageType.CLICKHOUSE) {
            return false;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "UPDATE " + locksTable
                             + " SET heartbeat_at = ?, expires_at = ? "
                             + "WHERE lock_key = ? AND owner_server = ? AND ownership_token = ? "
                             + "AND status = 'ACTIVE' AND expires_at >= ?")) {
            stmt.setLong(1, now);
            stmt.setLong(2, newExp);
            stmt.setString(3, lease.lockKey());
            stmt.setString(4, lease.ownerServer());
            stmt.setString(5, lease.ownershipToken());
            stmt.setLong(6, now);
            return stmt.executeUpdate() == 1;
        }
    }

    @Override
    public boolean validateLease(LeaseResult lease) throws SQLException {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        if (type == StorageType.CLICKHOUSE) {
            return !plugin.getConfig().getBoolean("network.multi-server", false);
        }
        long now = System.currentTimeMillis();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT 1 FROM " + locksTable
                             + " WHERE lock_key = ? AND owner_server = ? AND ownership_token = ? "
                             + "AND status = 'ACTIVE' AND expires_at >= ?")) {
            stmt.setString(1, lease.lockKey());
            stmt.setString(2, lease.ownerServer());
            stmt.setString(3, lease.ownershipToken());
            stmt.setLong(4, now);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public boolean releaseLease(LeaseResult lease) throws SQLException {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        if (type == StorageType.CLICKHOUSE) {
            return false;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "UPDATE " + locksTable
                             + " SET status = 'RELEASED', expires_at = 0 "
                             + "WHERE lock_key = ? AND owner_server = ? AND ownership_token = ? AND status = 'ACTIVE'")) {
            stmt.setString(1, lease.lockKey());
            stmt.setString(2, lease.ownerServer());
            stmt.setString(3, lease.ownershipToken());
            return stmt.executeUpdate() == 1;
        }
    }

    @Override
    public boolean completeLease(LeaseResult lease) throws SQLException {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (type == StorageType.CLICKHOUSE) {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ins = conn.prepareStatement(
                         "INSERT INTO " + locksTable
                                 + " (lock_key, owner_server, ownership_token, fencing_token, acquired_at, heartbeat_at, expires_at, status, completed_at) "
                                 + "VALUES (?, ?, ?, ?, ?, ?, 0, 'COMPLETED', ?)")) {
                ins.setString(1, lease.lockKey());
                ins.setString(2, lease.ownerServer());
                ins.setString(3, lease.ownershipToken());
                ins.setLong(4, lease.fencingToken());
                ins.setLong(5, lease.acquiredAt());
                ins.setLong(6, now);
                ins.setLong(7, now);
                ins.executeUpdate();
                return true;
            }
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "UPDATE " + locksTable
                             + " SET status = 'COMPLETED', completed_at = ?, expires_at = 0 "
                             + "WHERE lock_key = ? AND owner_server = ? AND ownership_token = ? AND status = 'ACTIVE'")) {
            stmt.setLong(1, now);
            stmt.setString(2, lease.lockKey());
            stmt.setString(3, lease.ownerServer());
            stmt.setString(4, lease.ownershipToken());
            return stmt.executeUpdate() == 1;
        }
    }

    @Override
    public void releaseLease(String leaseKey, String ownerServer) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "UPDATE " + locksTable
                             + " SET status = 'RELEASED', expires_at = 0 "
                             + "WHERE lock_key = ? AND owner_server = ? AND status = 'ACTIVE'")) {
            stmt.setString(1, leaseKey);
            stmt.setString(2, ownerServer);
            stmt.executeUpdate();
        }
    }

    @Override
    public void deleteClaimLock(String lockKey) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "DELETE FROM " + locksTable + " WHERE lock_key = ?")) {
            stmt.setString(1, lockKey);
            stmt.executeUpdate();
        }
    }

    @Override
    public long cleanupClaimLocks(long completedBeforeMillis, long expiredBeforeMillis) throws SQLException {
        if (type == StorageType.CLICKHOUSE) {
            return 0L;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "DELETE FROM " + locksTable + " WHERE "
                             + "(status = 'COMPLETED' AND completed_at > 0 AND completed_at < ?) "
                             + "OR (status IN ('RELEASED', 'EXPIRED') AND acquired_at < ?) "
                             + "OR (status = 'ACTIVE' AND expires_at > 0 AND expires_at < ?)")) {
            stmt.setLong(1, completedBeforeMillis);
            stmt.setLong(2, expiredBeforeMillis);
            stmt.setLong(3, expiredBeforeMillis);
            return stmt.executeUpdate();
        }
    }

    @Override
    public boolean tryConsumeQueuedReward(UUID uuid, String claimId) throws SQLException {
        if (uuid == null || claimId == null || claimId.isBlank()) {
            return false;
        }
        if (type == StorageType.CLICKHOUSE) {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement tomb = conn.prepareStatement(
                         "INSERT INTO " + queuedTable
                                 + " (claim_id, uuid, kind, milestone, reward_name, commands, message, broadcast, count_as_key, created_at, active, updated_at) "
                                 + "VALUES (?, ?, '', 0, '', '', '', '', 0, 0, 0, ?)")) {
                tomb.setString(1, claimId);
                tomb.setString(2, uuid.toString());
                tomb.setLong(3, System.currentTimeMillis());
                tomb.executeUpdate();
                return true;
            }
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement del = conn.prepareStatement(
                     "DELETE FROM " + queuedTable + " WHERE claim_id = ? AND uuid = ?")) {
            del.setString(1, claimId);
            del.setString(2, uuid.toString());
            return del.executeUpdate() == 1;
        }
    }

    @Override
    public QueueResult enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) throws SQLException {
        if (uuid == null || reward == null) {
            return QueueResult.storageError("", "Missing player UUID or queued reward");
        }
        return enqueueDelivery(RewardDelivery.fromQueuedReward(uuid, playerName, reward));
    }

    @Override
    public QueueResult enqueueDelivery(RewardDelivery delivery) throws SQLException {
        return deliveryRepo.enqueueDelivery(dataSource, delivery);
    }

    @Override
    public Optional<RewardDelivery> loadDelivery(String deliveryId) throws SQLException {
        return deliveryRepo.loadDelivery(dataSource, deliveryId);
    }

    @Override
    public List<RewardDelivery> findDeliveriesForPlayer(UUID playerUuid, Set<DeliveryStatus> statuses) throws SQLException {
        return deliveryRepo.findDeliveriesForPlayer(dataSource, playerUuid, statuses);
    }

    @Override
    public List<RewardDelivery> findRecoverableDeliveries(long nowMillis, int limit) throws SQLException {
        return deliveryRepo.findRecoverableDeliveries(dataSource, nowMillis, limit);
    }

    @Override
    public Optional<RewardDelivery> tryClaimDelivery(String deliveryId, String serverId, long leaseDurationMillis) throws SQLException {
        return deliveryRepo.tryClaimDelivery(dataSource, deliveryId, serverId, leaseDurationMillis);
    }

    @Override
    public boolean updateDeliveryAction(String deliveryId, long expectedFencingToken, DeliveryAction action) throws SQLException {
        return deliveryRepo.updateDeliveryAction(dataSource, deliveryId, expectedFencingToken, action);
    }

    @Override
    public boolean updateDeliveryState(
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
        return deliveryRepo.updateDeliveryState(
                dataSource, deliveryId, expectedFencingToken, expectedCurrent, nextStatus,
                attemptCount, nextRetryAt, processingServer, leaseExpiresAt, lastError, completedAt
        );
    }

    @Override
    public boolean releaseDeliveryLease(
            String deliveryId,
            String serverId,
            long expectedFencingToken,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String lastError
    ) throws SQLException {
        return deliveryRepo.releaseDeliveryLease(
                dataSource, deliveryId, serverId, expectedFencingToken, nextStatus, attemptCount, nextRetryAt, lastError
        );
    }

    @Override
    public boolean adminRecoverDelivery(String deliveryId, String operator) throws SQLException {
        return deliveryRepo.adminRecoverDelivery(dataSource, deliveryId, operator);
    }

    @Override
    public boolean adminCancelDelivery(String deliveryId, String operator, String reason) throws SQLException {
        return deliveryRepo.adminCancelDelivery(dataSource, deliveryId, operator, reason);
    }

    @Override
    public Map<DeliveryStatus, Long> countDeliveriesByStatus() throws SQLException {
        return deliveryRepo.countDeliveriesByStatus(dataSource);
    }

    @Override
    public boolean hasIdempotencyKey(String key) throws SQLException {
        return deliveryRepo.hasIdempotencyKey(dataSource, key);
    }

    @Override
    public boolean tryRecordIdempotencyKey(String key, String category) throws SQLException {
        return deliveryRepo.tryRecordIdempotencyKey(dataSource, key, category);
    }

    @Override
    public QueueResult createGuildDistribution(GuildDistribution distribution) throws SQLException {
        return guildDistRepo.createDistribution(dataSource, distribution);
    }

    @Override
    public Optional<GuildDistribution> loadGuildDistribution(String distributionId) throws SQLException {
        return guildDistRepo.loadDistribution(dataSource, distributionId);
    }

    @Override
    public List<GuildDistribution> findGuildDistributions(long guildId, Set<DistributionStatus> statuses) throws SQLException {
        return guildDistRepo.findDistributions(dataSource, guildId, statuses);
    }

    @Override
    public List<GuildDistribution> findIncompleteGuildDistributions(int limit) throws SQLException {
        return guildDistRepo.findIncompleteDistributions(dataSource, limit);
    }

    @Override
    public boolean updateGuildRecipient(GuildRecipientDelivery recipient) throws SQLException {
        return guildDistRepo.updateRecipient(dataSource, recipient);
    }

    @Override
    public boolean updateGuildGlobalAction(GuildGlobalAction action) throws SQLException {
        return guildDistRepo.updateGlobalAction(dataSource, action);
    }

    @Override
    public boolean finalizeGuildDistribution(GuildDistribution distribution, GuildRecord guildRecord, boolean incrementRewardsGranted) throws SQLException {
        return guildDistRepo.finalizeDistribution(dataSource, distribution, guildRecord, incrementRewardsGranted);
    }

    @Override
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    private static String dateString(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static String joinIntSet(Set<Integer> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Integer value : values) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(value);
        }
        return sb.toString();
    }

    private static Set<Integer> parseIntSet(String raw) {
        Set<Integer> set = new TreeSet<>();
        if (raw == null || raw.isBlank()) {
            return set;
        }
        for (String part : raw.split(",")) {
            try {
                if (!part.isBlank()) {
                    set.add(Integer.parseInt(part.trim()));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return set;
    }
}
