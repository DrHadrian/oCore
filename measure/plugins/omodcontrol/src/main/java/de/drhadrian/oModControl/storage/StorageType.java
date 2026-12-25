package de.drhadrian.oModControl.storage;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** The three storage backends every plugin of the ecosystem supports. */
public enum StorageType {
    YAML("yaml", "YAML"),
    SQLITE("sqlite", "SQLite"),
    /** MySQL and MariaDB both go through the MySQL driver that ships with Paper. */
    MYSQL("mysql", "MySQL/MariaDB");

    private final String configName;
    private final String displayName;

    StorageType(final String configName, final String displayName) {
        this.configName = configName;
        this.displayName = displayName;
    }

    /** The value used in config.yml and in commands. */
    public String configName() {
        return this.configName;
    }

    /** The name shown to admins (always YAML, SQLite or MySQL/MariaDB). */
    public String displayName() {
        return this.displayName;
    }

    /** Parses a config or command value; {@code mariadb} is accepted for MySQL. */
    public static @Nullable StorageType parse(final String value) {
        final String v = value.trim().toLowerCase(Locale.ROOT);
        for (final StorageType type : values()) {
            if (type.configName.equals(v)) {
                return type;
            }
        }
        return v.equals("mariadb") ? MYSQL : null;
    }
}
