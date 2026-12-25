package de.drhadrian.oModControl.storage;

import de.drhadrian.oModControl.config.ConfigProblem;
import de.drhadrian.oModControl.config.ConfigReader;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The {@code storage} section of config.yml: which backend is active and how to reach MySQL/MariaDB.
 * Invalid values fall back to their default with a warning (see {@link #problems()}).
 */
public record StorageSettings(StorageType type, File dataFolder, Mysql mysql, List<ConfigProblem> problems) {

    /** Table prefix of the SQLite backend (the MySQL one is configurable). */
    public static final String SQLITE_PREFIX = "omodcontrol_";

    /** MySQL/MariaDB connection settings. {@link #toString()} never shows the password. */
    public record Mysql(String host, int port, String database, String username, String password, String tablePrefix,
                        int poolSize, boolean ssl, boolean allowPublicKeyRetrieval, Map<String, String> properties) {

        public Mysql {
            properties = Map.copyOf(properties);
        }

        /** Host, database and user filled in. */
        public boolean configured() {
            return !this.host.isBlank() && !this.database.isBlank() && !this.username.isBlank();
        }

        public String jdbcUrl() {
            return "jdbc:mysql://" + this.host + ":" + this.port + "/" + this.database;
        }

        /** Driver options: the ssl and public-key switches first, then the admin's own properties (which win). */
        public Map<String, String> driverProperties() {
            final Map<String, String> out = new LinkedHashMap<>();
            out.put("sslMode", this.ssl ? "REQUIRED" : "DISABLED");
            out.put("allowPublicKeyRetrieval", Boolean.toString(this.allowPublicKeyRetrieval));
            out.put("connectTimeout", "5000");
            out.putAll(this.properties);
            return out;
        }

        /** Where we connect to, for logs and messages (no credentials). */
        public String describe() {
            return this.host + ":" + this.port + "/" + this.database;
        }

        @Override
        public String toString() {
            return "Mysql[" + this.describe() + ", user=" + this.username + ", prefix=" + this.tablePrefix + ", pool=" + this.poolSize
                + ", ssl=" + this.ssl + ", publicKeyRetrieval=" + this.allowPublicKeyRetrieval + "]";
        }
    }

    public StorageSettings {
        problems = List.copyOf(problems);
    }

    public static StorageSettings load(final FileConfiguration config, final File dataFolder, final org.slf4j.Logger logger) {
        final ConfigReader r = new ConfigReader(config, logger, "config.yml");
        final String rawType = r.string("storage.type", "sqlite");
        StorageType type = StorageType.parse(rawType);
        if (type == null) {
            r.problem("storage.type", rawType, "yaml, sqlite or mysql", "sqlite");
            type = StorageType.SQLITE;
        }
        String prefix = r.string("storage.mysql.table-prefix", "omodcontrol_");
        if (!prefix.matches("[A-Za-z0-9_]{0,24}")) {
            r.problem("storage.mysql.table-prefix", prefix, "at most 24 letters, digits or _", "'omodcontrol_'");
            prefix = "omodcontrol_";
        }
        final Mysql mysql = new Mysql(
            r.string("storage.mysql.host", "localhost").trim(),
            r.integer("storage.mysql.port", 3306, 1, 65535),
            r.string("storage.mysql.database", "minecraft").trim(),
            r.string("storage.mysql.username", "minecraft"),
            r.string("storage.mysql.password", ""),
            prefix,
            r.integer("storage.mysql.pool-size", 10, 1, 100),
            r.bool("storage.mysql.ssl", false),
            r.bool("storage.mysql.allow-public-key-retrieval", true),
            properties(config, r));
        return new StorageSettings(type, dataFolder, mysql, r.problems());
    }

    /** {@code properties} is a map of driver options; the older "a=b&c=d" text form is accepted too. */
    private static Map<String, String> properties(final FileConfiguration config, final ConfigReader r) {
        final String key = "storage.mysql.properties";
        final Object raw = config.get(key);
        final Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof ConfigurationSection section) {
            for (final String name : section.getKeys(false)) {
                final Object value = section.get(name);
                if (value instanceof ConfigurationSection || value instanceof List<?>) {
                    r.problem(key + "." + name, value, "a single value", "(option skipped)");
                } else {
                    out.put(name, String.valueOf(value));
                }
            }
            return out;
        }
        if (raw instanceof String text) {
            for (final String pair : text.replaceFirst("^\\?", "").split("&")) {
                final int eq = pair.indexOf('=');
                if (eq > 0) {
                    out.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                } else if (!pair.isBlank()) {
                    r.problem(key, pair, "name: value entries", "(option skipped)");
                }
            }
            return out;
        }
        r.problem(key, raw, "a map of driver options", "{}");
        return out;
    }

    public File sqliteFile() {
        return new File(this.dataFolder, "omodcontrol.db");
    }

    public File yamlFolder() {
        return new File(this.dataFolder, "data");
    }

    /** YAML and SQLite need nothing; MySQL needs host, database and user. */
    public boolean configured(final StorageType which) {
        return which != StorageType.MYSQL || this.mysql.configured();
    }

    /** Same backend and connection settings (problems are ignored); used to decide whether reload must reconnect. */
    public boolean sameConnection(final StorageSettings other) {
        return this.type == other.type && Objects.equals(this.dataFolder, other.dataFolder) && this.mysql.equals(other.mysql);
    }

    /** These settings with another active type (for opening the other side of a migration). */
    public StorageSettings withType(final StorageType other) {
        return new StorageSettings(other, this.dataFolder, this.mysql, this.problems);
    }
}
