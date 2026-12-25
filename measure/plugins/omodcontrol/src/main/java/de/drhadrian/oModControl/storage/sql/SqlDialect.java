package de.drhadrian.oModControl.storage.sql;

import java.util.List;

/**
 * Everything that differs between SQLite and MySQL/MariaDB SQL. The rest of the SQL code is shared
 * ({@link SqlBackend}).
 */
public interface SqlDialect {

    SqlDialect SQLITE = new SqlDialect() {
        @Override public String uuidType() { return "TEXT"; }
        @Override public String nameType() { return "TEXT"; }
        @Override public String blobType() { return "BLOB"; }
        @Override public String autoIdColumn() { return "INTEGER PRIMARY KEY AUTOINCREMENT"; }
        @Override public String tableOptions() { return ""; }
        @Override public String inlineIndex(final String name, final String columns) { return ""; }
        @Override public List<String> separateIndex(final String name, final String table, final String columns) {
            return List.of("CREATE INDEX IF NOT EXISTS " + name + " ON " + table + "(" + columns + ")");
        }
        @Override public boolean transactionalSchemaChanges() { return true; }
        @Override public String displayName() { return "SQLite"; }
        @Override public String onConflictAdd(final String keyColumns, final String column) {
            return " ON CONFLICT(" + keyColumns + ") DO UPDATE SET " + column + " = " + column + " + ?";
        }
    };

    SqlDialect MYSQL = new SqlDialect() {
        @Override public String uuidType() { return "VARCHAR(36)"; }
        @Override public String nameType() { return "VARCHAR(64)"; }
        @Override public String blobType() { return "MEDIUMBLOB"; }
        @Override public String autoIdColumn() { return "BIGINT PRIMARY KEY AUTO_INCREMENT"; }
        @Override public String tableOptions() { return " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"; }
        // MySQL has no CREATE INDEX IF NOT EXISTS, so indexes are part of CREATE TABLE.
        @Override public String inlineIndex(final String name, final String columns) { return ", INDEX " + name + " (" + columns + ")"; }
        @Override public List<String> separateIndex(final String name, final String table, final String columns) { return List.of(); }
        @Override public boolean transactionalSchemaChanges() { return false; }
        @Override public String displayName() { return "MySQL/MariaDB"; }
        // In ON DUPLICATE KEY UPDATE a plain column name is the existing row's value (works in MySQL and MariaDB).
        @Override public String onConflictAdd(final String keyColumns, final String column) {
            return " ON DUPLICATE KEY UPDATE " + column + " = " + column + " + ?";
        }
    };

    String uuidType();

    String nameType();

    String blobType();

    /** Column definition of an auto-increment primary key. */
    String autoIdColumn();

    /** Appended to CREATE TABLE. */
    String tableOptions();

    /** Index definition inside CREATE TABLE, or "" if indexes are created separately. */
    String inlineIndex(String name, String columns);

    /** Statements that create an index after the table, or none if it was created inline. */
    List<String> separateIndex(String name, String table, String columns);

    /** True if CREATE/ALTER TABLE can be rolled back (SQLite); MySQL commits them immediately. */
    boolean transactionalSchemaChanges();

    String displayName();

    /**
     * Appended to an INSERT whose last parameter is the amount again: when the key exists,
     * {@code column} grows by that amount instead of being replaced.
     */
    String onConflictAdd(String keyColumns, String column);

    /** Insert or replace by primary key; the same syntax works in both. */
    default String upsert() {
        return "REPLACE INTO";
    }
}
