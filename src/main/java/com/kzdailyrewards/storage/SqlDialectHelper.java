package com.kzdailyrewards.storage;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Shared dialect helpers for SQLite, MySQL, MariaDB, PostgreSQL, and ClickHouse.
 */
final class SqlDialectHelper {

    private SqlDialectHelper() {
    }

    static String sanitizePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return "kzdailyrewards_";
        }
        String sanitized = prefix.replaceAll("[^a-zA-Z0-9_]", "");
        return sanitized.isEmpty() ? "kzdailyrewards_" : sanitized;
    }

    static boolean isMysqlFamily(StorageType type) {
        return type == StorageType.MYSQL || type == StorageType.MARIADB;
    }

    static boolean isClickHouse(StorageType type) {
        return type == StorageType.CLICKHOUSE;
    }

    static String maxFn(StorageType type) {
        return type == StorageType.SQLITE ? "MAX" : "GREATEST";
    }

    static String finalMod(StorageType type) {
        return type == StorageType.CLICKHOUSE ? " FINAL" : "";
    }

    static String boolType(StorageType type) {
        return isClickHouse(type) ? "UInt8" : "BOOLEAN";
    }

    static String driverClassFor(StorageType type) {
        return switch (type) {
            case SQLITE -> "org.sqlite.JDBC";
            case MYSQL -> "com.mysql.cj.jdbc.Driver";
            case MARIADB -> "org.mariadb.jdbc.Driver";
            case POSTGRESQL -> "org.postgresql.Driver";
            case CLICKHOUSE -> "com.clickhouse.jdbc.ClickHouseDriver";
            default -> throw new IllegalStateException("Unsupported SQL storage type: " + type);
        };
    }

    static void ensureDriverPresent(StorageType type, ClassLoader classLoader) {
        String driverClass = driverClassFor(type);
        try {
            Class.forName(driverClass, true, classLoader);
        } catch (ClassNotFoundException exception) {
            throw new IllegalStateException(
                    "Missing JDBC driver '" + driverClass + "' for database.active-db=" + type.name().toLowerCase(Locale.ROOT)
                            + ". Ensure plugin.yml libraries resolved or place the driver jar in the server/plugin classpath.",
                    exception
            );
        }
    }

    static void ensureColumn(Statement stmt, String table, String column, String definition) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + table + " WHERE 1 = 0")) {
            ResultSetMetaData meta = rs.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                cols.add(meta.getColumnName(i).toLowerCase(Locale.ROOT));
            }
        }
        if (!cols.contains(column.toLowerCase(Locale.ROOT))) {
            stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    static void ensureIndex(
            Connection conn,
            Statement stmt,
            StorageType type,
            String table,
            String indexName,
            String columnsSql,
            boolean unique
    ) throws SQLException {
        if (isClickHouse(type)) {
            return;
        }
        DatabaseMetaData meta = conn.getMetaData();
        String existingIndex = indexName.toLowerCase(Locale.ROOT);
        try (ResultSet rs = meta.getIndexInfo(conn.getCatalog(), null, table, false, false)) {
            while (rs.next()) {
                String name = rs.getString("INDEX_NAME");
                if (name != null && name.toLowerCase(Locale.ROOT).equals(existingIndex)) {
                    return;
                }
            }
        } catch (SQLException ignored) {
            // Fall back to case-insensitive check below if driver rejects mixed-case metadata lookup.
        }
        String prefix = unique ? "CREATE UNIQUE INDEX " : "CREATE INDEX ";
        try {
            stmt.execute(prefix + indexName + " ON " + table + " (" + columnsSql + ")");
        } catch (SQLException ex) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
            if (!msg.contains("already exists") && !msg.contains("duplicate key name")) {
                throw ex;
            }
        }
    }

    static void executeInTransaction(Connection conn, StorageType type, SqlWork work) throws SQLException {
        boolean useTx = !isClickHouse(type);
        if (useTx) {
            conn.setAutoCommit(false);
        }
        try {
            work.run();
            if (useTx) {
                conn.commit();
            }
        } catch (SQLException exception) {
            if (useTx) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackEx) {
                    exception.addSuppressed(rollbackEx);
                }
            }
            throw exception;
        } finally {
            if (useTx) {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {
                }
            }
        }
    }

    @FunctionalInterface
    interface SqlWork {
        void run() throws SQLException;
    }
}
