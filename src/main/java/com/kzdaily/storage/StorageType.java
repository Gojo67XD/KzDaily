package com.kzdaily.storage;

import java.util.Locale;

public enum StorageType {
    SQLITE,
    MYSQL,
    MARIADB,
    POSTGRESQL,
    CLICKHOUSE,
    MONGODB,
    YAML;

    public static StorageType fromString(String value) {
        if (value == null || value.isBlank()) {
            return SQLITE;
        }

        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "sqlite" -> SQLITE;
            case "mysql" -> MYSQL;
            case "mariadb" -> MARIADB;
            case "postgres", "postgresql" -> POSTGRESQL;
            case "clickhouse" -> CLICKHOUSE;
            case "mongo", "mongodb" -> MONGODB;
            case "yml", "yaml" -> YAML;
            default -> null;
        };
    }

    public boolean isSql() {
        return this != MONGODB && this != YAML;
    }
}
