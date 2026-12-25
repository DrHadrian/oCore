package de.drhadrian.oPACServerBridge.storage;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.Locale;

/** The {@code storage:} section of config.yml. */
public record StorageConfig(String type, String host, int port, String database, String username,
                            String password, String tablePrefix, String sslMode, int connectTimeoutSeconds,
                            int poolSize) {

    /** Default and bounds of {@code storage.mysql.pool-size}. */
    public static final int POOL_SIZE = 10;
    public static final int MAX_POOL_SIZE = 100;

    /** Never shows the password (records print every component). */
    @Override
    public String toString() {
        return "StorageConfig[type=" + type + ", " + username + "@" + host + ":" + port + "/" + database
                + ", prefix=" + tablePrefix + ", ssl-mode=" + sslMode + ", pool=" + poolSize + "]";
    }

    /** These settings with another type (the rest stays). */
    public StorageConfig withType(String otherType) {
        return new StorageConfig(otherType, host, port, database, username, password, tablePrefix, sslMode,
                connectTimeoutSeconds, poolSize);
    }

    /** These settings with another pool size (the rest stays). */
    public StorageConfig withPoolSize(int size) {
        return new StorageConfig(type, host, port, database, username, password, tablePrefix, sslMode,
                connectTimeoutSeconds, size);
    }

    public static StorageConfig from(FileConfiguration c) {
        return new StorageConfig(
                c.getString("storage.type") == null ? "sqlite" : c.getString("storage.type").trim().toLowerCase(Locale.ROOT),
                orDefault(c.getString("storage.mysql.host"), "localhost"),
                Math.max(1, Math.min(65535, c.getInt("storage.mysql.port", 3306))),
                orDefault(c.getString("storage.mysql.database"), "opacbridge"),
                orDefault(c.getString("storage.mysql.username"), "opacbridge"),
                c.getString("storage.mysql.password") == null ? "" : c.getString("storage.mysql.password"),
                c.getString("storage.mysql.table-prefix") == null ? "opacbridge_" : c.getString("storage.mysql.table-prefix").trim(),
                orDefault(c.getString("storage.mysql.ssl-mode"), "disable").toLowerCase(Locale.ROOT),
                Math.max(1, c.getInt("storage.mysql.connect-timeout-seconds", 10)),
                Math.max(1, Math.min(MAX_POOL_SIZE, c.getInt("storage.mysql.pool-size", POOL_SIZE))));
    }

    /** Canonical backend name: "yml" is "yaml"; "mariadb" is "mysql". Null if unknown. */
    public static String canonicalType(String type) {
        if (type == null) {
            return null;
        }
        return switch (type.trim().toLowerCase(Locale.ROOT)) {
            case "yaml", "yml" -> "yaml";
            case "sqlite" -> "sqlite";
            case "mysql", "mariadb" -> "mysql";
            default -> null;
        };
    }

    /** Display name of a storage type (guideline §7: YAML, SQLite, MySQL/MariaDB), never translated. */
    public static String displayName(String type) {
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "yaml" -> "YAML";
            case "sqlite" -> "SQLite";
            case "mysql", "mariadb" -> "MySQL/MariaDB";
            default -> type;
        };
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
