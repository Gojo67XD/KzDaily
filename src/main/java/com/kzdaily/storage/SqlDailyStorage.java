package com.kzdaily.storage;

import com.kzdaily.PlayerDailyData;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SqlDailyStorage implements DailyStorageBackend {

    private final JavaPlugin plugin;
    private final StorageType type;
    private final String playersTable;
    private final String daysTable;
    private final String notificationsTable;
    private HikariDataSource dataSource;

    public SqlDailyStorage(JavaPlugin plugin, StorageType type) {
        this.plugin = plugin;
        this.type = type;

        String prefix = sanitizePrefix(
                plugin.getConfig().getString("database.table-prefix", "kzdaily_")
        );
        this.playersTable = prefix + "players";
        this.daysTable = prefix + "daily_seconds";
        this.notificationsTable = prefix + "notifications";
    }

    @Override
    public void init() throws Exception {
        ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(plugin.getClass().getClassLoader());
        try {
            HikariConfig config = createHikariConfig();
            dataSource = new HikariDataSource(config);
            createTables();
        } finally {
            Thread.currentThread().setContextClassLoader(previousCl);
        }
    }

    private HikariConfig createHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("KzDaily-" + type.name());

        long timeoutMs = Math.max(
                1000L,
                plugin.getConfig().getLong("database.sql.connection-timeout-ms", 10000L)
        );
        config.setConnectionTimeout(timeoutMs);

        switch (type) {
            case SQLITE -> {
                String fileName = plugin.getConfig().getString(
                        "database.sqlite.file",
                        "kzdaily.db"
                );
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
            case MYSQL -> configureRemoteSql(
                    config,
                    "com.mysql.cj.jdbc.Driver",
                    "jdbc:mysql://",
                    3306,
                    ""
            );
            case MARIADB -> configureRemoteSql(
                    config,
                    "org.mariadb.jdbc.Driver",
                    "jdbc:mariadb://",
                    3306,
                    ""
            );
            case POSTGRESQL -> configureRemoteSql(
                    config,
                    "org.postgresql.Driver",
                    "jdbc:postgresql://",
                    5432,
                    ""
            );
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
                config.setJdbcUrl(
                        "jdbc:clickhouse://" + host + ":" + port + "/" + db
                                + (ssl ? "?ssl=true" : "")
                );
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

    private void configureRemoteSql(
            HikariConfig config,
            String driverClass,
            String scheme,
            int defaultPort,
            String extraParams
    ) {
        String host = plugin.getConfig().getString("database.sql.host", "127.0.0.1");
        int port = plugin.getConfig().getInt("database.sql.port", defaultPort);
        String database = plugin.getConfig().getString("database.sql.database", "kzplugins");
        boolean useSsl = plugin.getConfig().getBoolean("database.sql.use-ssl", false);
        int poolSize = Math.max(1, plugin.getConfig().getInt("database.sql.pool-size", 8));

        String url = scheme + host + ":" + port + "/" + database
                + (type == StorageType.POSTGRESQL
                ? (useSsl ? "?sslmode=require" : "?sslmode=disable")
                : "?useSSL=" + useSsl + "&allowPublicKeyRetrieval=true&useUnicode=true&characterEncoding=UTF-8")
                + extraParams;

        config.setDriverClassName(driverClass);
        config.setJdbcUrl(url);
        config.setUsername(plugin.getConfig().getString("database.sql.username", "root"));
        config.setPassword(plugin.getConfig().getString("database.sql.password", ""));
        config.setMaximumPoolSize(poolSize);
    }

    private void createTables() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            if (type == StorageType.CLICKHOUSE) {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + playersTable + " ("
                        + "uuid String, "
                        + "last_known_name String, "
                        + "updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY uuid");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + daysTable + " ("
                        + "uuid String, "
                        + "play_date String, "
                        + "seconds Int64, "
                        + "updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (uuid, play_date)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + notificationsTable + " ("
                        + "uuid String, "
                        + "notify_date String, "
                        + "updated_at Int64"
                        + ") ENGINE = ReplacingMergeTree(updated_at) ORDER BY (uuid, notify_date)");
            } else {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + playersTable + " ("
                        + "uuid VARCHAR(36) PRIMARY KEY, "
                        + "last_known_name VARCHAR(64) NOT NULL, "
                        + "updated_at BIGINT NOT NULL"
                        + ")");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + daysTable + " ("
                        + "uuid VARCHAR(36) NOT NULL, "
                        + "play_date VARCHAR(10) NOT NULL, "
                        + "seconds BIGINT NOT NULL, "
                        + "updated_at BIGINT NOT NULL, "
                        + "PRIMARY KEY (uuid, play_date)"
                        + ")");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + notificationsTable + " ("
                        + "uuid VARCHAR(36) NOT NULL, "
                        + "notify_date VARCHAR(10) NOT NULL, "
                        + "updated_at BIGINT NOT NULL, "
                        + "PRIMARY KEY (uuid, notify_date)"
                        + ")");
            }
        }
    }

    @Override
    public void loadAll(Map<UUID, PlayerDailyData> players) throws SQLException {
        String finalModifier = type == StorageType.CLICKHOUSE ? " FINAL" : "";

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT uuid, last_known_name FROM " + playersTable + finalModifier)) {
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        String name = rs.getString("last_known_name");
                        players.put(uuid, new PlayerDailyData(uuid, name == null ? "Unknown" : name));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery(
                    "SELECT uuid, play_date, seconds FROM " + daysTable + finalModifier)) {
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        LocalDate date = LocalDate.parse(rs.getString("play_date"));
                        long seconds = rs.getLong("seconds");
                        PlayerDailyData data = players.computeIfAbsent(
                                uuid,
                                k -> new PlayerDailyData(k, "Unknown")
                        );
                        data.loadDailySeconds(date, seconds);
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery(
                    "SELECT uuid, notify_date FROM " + notificationsTable + finalModifier)) {
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("uuid"));
                        LocalDate date = LocalDate.parse(rs.getString("notify_date"));
                        PlayerDailyData data = players.computeIfAbsent(
                                uuid,
                                k -> new PlayerDailyData(k, "Unknown")
                        );
                        data.loadQualificationNotification(date);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
    }

    @Override
    public void save(Collection<PlayerDailyData> players) throws SQLException {
        List<PlayerDailyData> dirtyPlayers = new ArrayList<>();
        List<PlayerDailyData.Snapshot> snapshots = new ArrayList<>();

        for (PlayerDailyData player : players) {
            if (player.isDirty()) {
                dirtyPlayers.add(player);
                snapshots.add(player.snapshot());
            }
        }

        if (snapshots.isEmpty()) {
            return;
        }

        long now = System.currentTimeMillis();

        try (Connection conn = dataSource.getConnection()) {
            boolean useTransaction = type != StorageType.CLICKHOUSE;
            if (useTransaction) {
                conn.setAutoCommit(false);
            }

            try (PreparedStatement playerStmt = conn.prepareStatement(playerUpsertSql());
                 PreparedStatement dayStmt = conn.prepareStatement(dayUpsertSql());
                 PreparedStatement notifyStmt = conn.prepareStatement(notificationUpsertSql())) {

                for (PlayerDailyData.Snapshot snapshot : snapshots) {
                    String uuidStr = snapshot.uuid().toString();
                    String name = snapshot.lastKnownName() == null ? "Unknown" : snapshot.lastKnownName();

                    playerStmt.setString(1, uuidStr);
                    playerStmt.setString(2, name);
                    playerStmt.setLong(3, now);
                    playerStmt.addBatch();

                    for (Map.Entry<LocalDate, Long> entry : snapshot.dailySeconds().entrySet()) {
                        dayStmt.setString(1, uuidStr);
                        dayStmt.setString(2, entry.getKey().toString());
                        dayStmt.setLong(3, entry.getValue());
                        dayStmt.setLong(4, now);
                        dayStmt.addBatch();
                    }

                    for (LocalDate date : snapshot.qualificationNotifications()) {
                        notifyStmt.setString(1, uuidStr);
                        notifyStmt.setString(2, date.toString());
                        notifyStmt.setLong(3, now);
                        notifyStmt.addBatch();
                    }
                }

                playerStmt.executeBatch();
                dayStmt.executeBatch();
                notifyStmt.executeBatch();

                if (useTransaction) {
                    conn.commit();
                }
            } catch (SQLException exception) {
                if (useTransaction) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        exception.addSuppressed(rollbackEx);
                    }
                }
                throw exception;
            } finally {
                if (useTransaction) {
                    try {
                        conn.setAutoCommit(true);
                    } catch (SQLException ignored) {
                    }
                }
            }
        }

        for (int i = 0; i < dirtyPlayers.size(); i++) {
            dirtyPlayers.get(i).markSaved(snapshots.get(i).version());
        }
    }

    private String playerUpsertSql() {
        return switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + playersTable
                    + " (uuid, last_known_name, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE last_known_name = VALUES(last_known_name), "
                    + "updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + playersTable
                    + " (uuid, last_known_name, updated_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + playersTable
                    + " (uuid, last_known_name, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT (uuid) DO UPDATE SET last_known_name = excluded.last_known_name, "
                    + "updated_at = excluded.updated_at";
        };
    }

    private String dayUpsertSql() {
        return switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + daysTable
                    + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE seconds = VALUES(seconds), "
                    + "updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + daysTable
                    + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?)";
            default -> "INSERT INTO " + daysTable
                    + " (uuid, play_date, seconds, updated_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (uuid, play_date) DO UPDATE SET seconds = excluded.seconds, "
                    + "updated_at = excluded.updated_at";
        };
    }

    private String notificationUpsertSql() {
        return switch (type) {
            case MYSQL, MARIADB -> "INSERT INTO " + notificationsTable
                    + " (uuid, notify_date, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE updated_at = VALUES(updated_at)";
            case CLICKHOUSE -> "INSERT INTO " + notificationsTable
                    + " (uuid, notify_date, updated_at) VALUES (?, ?, ?)";
            default -> "INSERT INTO " + notificationsTable
                    + " (uuid, notify_date, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT (uuid, notify_date) DO UPDATE SET updated_at = excluded.updated_at";
        };
    }

    @Override
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    private static String sanitizePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return "kzdaily_";
        }
        String sanitized = prefix.replaceAll("[^a-zA-Z0-9_]", "");
        return sanitized.isEmpty() ? "kzdaily_" : sanitized;
    }
}
