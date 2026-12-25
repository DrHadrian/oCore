package de.drhadrian.oModControl.storage.sql;

import de.drhadrian.oModControl.storage.Field;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageBackend;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageSettings;
import de.drhadrian.oModControl.storage.StorageThread;
import de.drhadrian.oModControl.storage.StorageType;
import de.drhadrian.oModControl.storage.Table;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * SQLite and MySQL/MariaDB: one table per {@link RecordType} ({@code <prefix><table>}) with one
 * column per field and the key fields as primary key, plus {@code <prefix>meta} with the schema
 * version. Both share this code; what differs is in {@link SqlDialect} and the column types below.
 *
 * <p>Every operation runs on one storage thread, in order. Prepared statements only; table and
 * column names come from the record types (fixed identifiers, never input).
 */
public final class SqlBackend implements StorageBackend {

    /** Current schema version, stored in the meta table. */
    public static final int SCHEMA_VERSION = 1;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final StorageType type;
    private final SqlDialect dialect;
    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final String prefix;
    private final String meta;
    private final StorageThread thread;
    private final Map<RecordType<?>, SqlTable<?>> tables = new HashMap<>();
    private @Nullable ConnectionSource connections;
    /** Open only during a migration import: every operation uses it, inside one transaction. */
    private @Nullable Connection importConnection;
    /** Read-only open of storage that doesn't exist yet: everything reads as empty. */
    private boolean missing;
    /** Read-only open: tables of record types the storage doesn't have yet (they read as empty). */
    private final Set<String> absent = new HashSet<>();
    private int version;

    public SqlBackend(final StorageType type, final StorageSettings settings, final Logger logger, final boolean readOnly) {
        if (type == StorageType.YAML) {
            throw new IllegalArgumentException("YAML is not an SQL backend");
        }
        this.type = type;
        this.dialect = type == StorageType.SQLITE ? SqlDialect.SQLITE : SqlDialect.MYSQL;
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        this.prefix = type == StorageType.SQLITE ? StorageSettings.SQLITE_PREFIX : settings.mysql().tablePrefix();
        this.meta = this.prefix + "meta";
        this.thread = new StorageThread("oModControl-Storage-" + type.configName() + (readOnly ? "-read" : ""), logger);
        for (final RecordType<?> recordType : RecordType.ALL) {
            this.tables.put(recordType, new SqlTable<>(recordType));
        }
    }

    @Override
    public StorageType type() {
        return this.type;
    }

    @Override
    public int formatVersion() {
        return this.version;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> Table<R> table(final RecordType<R> recordType) {
        final SqlTable<?> table = this.tables.get(recordType);
        if (table == null) {
            throw new IllegalArgumentException(recordType + " is not listed in RecordType.ALL");
        }
        return (Table<R>) table;
    }

    private String tableName(final RecordType<?> recordType) {
        return this.prefix + recordType.table();
    }

    // ------------------------------------------------------------------ opening

    @Override
    public CompletableFuture<Void> open() {
        return this.thread.run("opening " + this.type.displayName(), () -> {
            if (this.type == StorageType.SQLITE) {
                final File file = this.settings.sqliteFile();
                if (this.readOnly && !file.isFile()) {
                    this.missing = true;
                    this.version = SCHEMA_VERSION;
                    return;
                }
                if (!this.readOnly && file.getParentFile() != null) {
                    file.getParentFile().mkdirs();
                }
                this.connections = new SqliteConnections(file, this.readOnly);
            } else {
                try {
                    this.connections = new PooledConnections(this.settings.mysql(), this.readOnly);
                } catch (final RuntimeException e) {
                    throw new StorageException("can't connect to MySQL/MariaDB at " + this.settings.mysql().describe() + ": "
                        + StorageException.reason(e.getCause() == null ? e : e.getCause()), e);
                }
            }
            final Connection c = this.connections.get();
            try {
                this.ensureSchema(c);
            } finally {
                this.connections.release(c);
            }
        });
    }

    // Schema versions:
    // v1  one table per record type, plus the meta table (first release)
    private void ensureSchema(final Connection c) throws SQLException, StorageException {
        final int found = this.detectVersion(c);
        if (found > SCHEMA_VERSION) {
            throw new StorageException(this.type.displayName() + " storage has schema version " + found + ", this oModControl knows up to "
                + SCHEMA_VERSION + ". Update oModControl or restore a backup; nothing was changed.");
        }
        if (this.readOnly) {
            // A migration source: never create or upgrade anything. Tables that aren't there read as empty.
            this.missing = found < 0;
            this.version = found < 0 ? SCHEMA_VERSION : found;
            for (final RecordType<?> recordType : RecordType.ALL) {
                if (!this.missing && !this.tableExists(c, this.tableName(recordType))) {
                    this.absent.add(this.tableName(recordType));
                }
            }
            return;
        }
        // Creating tables that don't exist yet is safe at every version (new record types of later releases).
        this.createTables(c);
        if (found < 0) {
            this.writeMeta(c, "schema_version", Integer.toString(SCHEMA_VERSION));
            this.logger.info("Created new " + this.type.displayName() + " storage (schema version " + SCHEMA_VERSION + ").");
        }
        // found == SCHEMA_VERSION. Future upgrades go here: back up first (backupNow), then change
        // the schema inside a transaction where the dialect allows it, then write the new version.
        this.version = SCHEMA_VERSION;
    }

    /** -1 = nothing there yet, otherwise the schema version. */
    private int detectVersion(final Connection c) throws SQLException {
        if (!this.tableExists(c, this.meta)) {
            return -1;
        }
        final String stored = this.readMeta(c, "schema_version");
        if (stored == null) {
            return -1;
        }
        try {
            return Integer.parseInt(stored.trim());
        } catch (final NumberFormatException e) {
            throw new SQLException("Unreadable schema version '" + stored + "' in " + this.meta, e);
        }
    }

    private @Nullable String readMeta(final Connection c, final String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value FROM " + this.meta + " WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void writeMeta(final Connection c, final String name, final String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(this.dialect.upsert() + " " + this.meta + " (name, value) VALUES (?, ?)")) {
            ps.setString(1, name);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private boolean tableExists(final Connection c, final String name) throws SQLException {
        try (ResultSet rs = c.getMetaData().getTables(c.getCatalog(), null, name, new String[]{"TABLE"})) {
            while (rs.next()) {
                if (rs.getString("TABLE_NAME").equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The SQL column type of a field kind. Ids are compared byte by byte in MySQL (Modrinth ids are case-sensitive). */
    String columnType(final Field.Kind kind) {
        final boolean mysql = this.dialect == SqlDialect.MYSQL;
        return switch (kind) {
            case ID -> mysql ? "VARCHAR(" + Field.MAX_ID + ") CHARACTER SET utf8mb4 COLLATE utf8mb4_bin" : "TEXT";
            case TEXT -> mysql ? "MEDIUMTEXT" : "TEXT";
            case UUID -> this.dialect.uuidType();
            case LONG -> "BIGINT";
            case INT, BOOL -> "INTEGER";
        };
    }

    /** CREATE TABLE statement of a record type (idempotent). */
    String createStatement(final RecordType<?> recordType) {
        final String table = this.tableName(recordType);
        final StringBuilder sql = new StringBuilder("CREATE TABLE IF NOT EXISTS ").append(table).append(" (");
        for (final Field field : recordType.fields()) {
            sql.append(field.name()).append(' ').append(this.columnType(field.kind())).append(field.nullable() ? " NULL" : " NOT NULL")
                .append(", ");
        }
        sql.append("PRIMARY KEY (").append(recordType.keyFields().stream().map(Field::name).collect(Collectors.joining(", "))).append(')');
        for (final List<String> index : recordType.indexes()) {
            sql.append(this.dialect.inlineIndex(this.indexName(recordType, index), String.join(", ", index)));
        }
        return sql.append(')').append(this.dialect.tableOptions()).toString();
    }

    private String indexName(final RecordType<?> recordType, final List<String> fields) {
        return this.prefix + "idx_" + recordType.table() + "_" + String.join("_", fields);
    }

    /** Creates every table that doesn't exist yet (all statements are idempotent). */
    private void createTables(final Connection c) throws SQLException {
        final List<String> statements = new ArrayList<>();
        for (final RecordType<?> recordType : RecordType.ALL) {
            statements.add(this.createStatement(recordType));
            for (final List<String> index : recordType.indexes()) {
                statements.addAll(this.dialect.separateIndex(this.indexName(recordType, index), this.tableName(recordType),
                    String.join(", ", index)));
            }
        }
        statements.add("CREATE TABLE IF NOT EXISTS " + this.meta + " (name VARCHAR(64) PRIMARY KEY, value VARCHAR(255) NOT NULL)"
            + this.dialect.tableOptions());
        try (Statement st = c.createStatement()) {
            for (final String sql : statements) {
                st.execute(sql);
            }
        }
    }

    // ------------------------------------------------------------------ backups

    @Override
    public CompletableFuture<String> backup(final String reason) {
        return this.thread.supply("backing up " + this.type.displayName(), () -> {
            if (this.missing) {
                return "nothing to back up";
            }
            return this.withConnection(c -> this.backupNow(c, reason));
        });
    }

    /** SQLite: a copy of the file in backups/. MySQL: a copy of every data table with a _bak_ suffix. */
    private String backupNow(final Connection c, final String reason) throws SQLException {
        final String stamp = LocalDateTime.now().format(STAMP);
        if (this.type == StorageType.SQLITE) {
            final File folder = new File(this.settings.dataFolder(), "backups");
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new SQLException("Could not create the backup folder " + folder.getAbsolutePath());
            }
            final File target = new File(folder, "omodcontrol-" + reason + "-" + stamp + ".db");
            try (Statement st = c.createStatement()) {
                st.execute("VACUUM INTO '" + target.getAbsolutePath().replace("'", "''") + "'");
            }
            this.logger.info("Backed up SQLite to " + target.getPath() + ".");
            return target.getPath();
        }
        final String suffix = "_bak_" + stamp;
        final List<String> copied = new ArrayList<>();
        for (final RecordType<?> recordType : RecordType.ALL) {
            final String table = this.tableName(recordType);
            if (!this.tableExists(c, table)) {
                continue;
            }
            try (Statement st = c.createStatement()) {
                st.execute("CREATE TABLE " + table + suffix + " LIKE " + table);
                st.execute("INSERT INTO " + table + suffix + " SELECT * FROM " + table);
            }
            copied.add(table + suffix);
        }
        this.logger.info("Backed up MySQL/MariaDB tables to " + String.join(", ", copied) + ".");
        return "tables " + String.join(", ", copied);
    }

    // ------------------------------------------------------------------ plumbing

    @FunctionalInterface
    private interface SqlWork<T> {
        T apply(Connection c) throws SQLException, StorageException;
    }

    private <T> T withConnection(final SqlWork<T> work) throws SQLException, StorageException {
        if (this.importConnection != null) {
            return work.apply(this.importConnection);
        }
        if (this.connections == null) {
            throw new StorageException(this.type.displayName() + " storage is not open");
        }
        final Connection c = this.connections.get();
        try {
            return work.apply(c);
        } finally {
            this.connections.release(c);
        }
    }

    /** Runs the work in one transaction (unless an import transaction is already running). */
    private <T> T inTransaction(final SqlWork<T> work) throws SQLException, StorageException {
        return this.withConnection(c -> {
            if (this.importConnection != null) {
                return work.apply(c);
            }
            c.setAutoCommit(false);
            try {
                final T result = work.apply(c);
                c.commit();
                return result;
            } catch (final SQLException | StorageException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        });
    }

    private void checkWritable() throws StorageException {
        if (this.readOnly) {
            throw new StorageException(this.type.displayName() + " was opened read-only");
        }
    }

    /** A change in one transaction. */
    private <T> CompletableFuture<T> write(final String what, final SqlWork<T> work) {
        return this.thread.supply(what, () -> {
            this.checkWritable();
            return this.inTransaction(work);
        });
    }

    /** A read of one table; a table a read-only source doesn't have reads as empty. */
    private <T> CompletableFuture<T> query(final String table, final String what, final T whenMissing, final SqlWork<T> work) {
        return this.thread.supply(what, () -> this.missing || this.absent.contains(table) ? whenMissing : this.withConnection(work));
    }

    @Override
    public CompletableFuture<Duration> ping() {
        return this.thread.supply("checking " + this.type.displayName(), () -> {
            final long start = System.nanoTime();
            if (!this.missing) {
                this.withConnection(c -> {
                    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
                        rs.next();
                    }
                    return null;
                });
            }
            return Duration.ofNanos(System.nanoTime() - start);
        });
    }

    @Override
    public CompletableFuture<Void> flush() {
        return this.thread.run("flushing", () -> { });
    }

    @Override
    public void close() {
        this.thread.shutdown();
        if (this.importConnection != null) {
            try {
                this.importConnection.rollback();
                this.importConnection.setAutoCommit(true);
                if (this.connections != null) {
                    this.connections.release(this.importConnection);
                }
            } catch (final SQLException ignored) {
                // closing anyway
            }
            this.importConnection = null;
        }
        if (this.connections != null) {
            this.connections.close();
            this.connections = null;
        }
    }

    // ------------------------------------------------------------------ values

    private static void bind(final PreparedStatement ps, final int index, final Field field, final @Nullable Object value) throws SQLException {
        if (value == null) {
            ps.setNull(index, switch (field.kind()) {
                case ID, TEXT, UUID -> Types.VARCHAR;
                case LONG -> Types.BIGINT;
                case INT, BOOL -> Types.INTEGER;
            });
            return;
        }
        switch (field.kind()) {
            case ID, TEXT -> ps.setString(index, (String) value);
            case UUID -> ps.setString(index, value.toString());
            case LONG -> ps.setLong(index, (Long) value);
            case INT -> ps.setInt(index, (Integer) value);
            case BOOL -> ps.setInt(index, (Boolean) value ? 1 : 0);
        }
    }

    private static @Nullable Object column(final ResultSet rs, final int index, final Field field) throws SQLException {
        final Object value = switch (field.kind()) {
            case ID, TEXT, UUID -> rs.getString(index);
            case LONG -> rs.getLong(index);
            case INT, BOOL -> rs.getInt(index);
        };
        return rs.wasNull() ? null : value;
    }

    /** Field values converted for binding (key values come from callers). */
    private static Object[] converted(final RecordType<?> recordType, final String fieldName, final Object value) {
        return new Object[]{recordType.field(fieldName).convert(value)};
    }

    // ------------------------------------------------------------------ tables

    /** The generic table of one record type. */
    private final class SqlTable<R> implements Table<R> {

        private final RecordType<R> recordType;
        private final String table;
        private final String columns;
        private final String keyOrder;
        private final String keyMatch;
        private final String insertColumns;

        SqlTable(final RecordType<R> recordType) {
            this.recordType = recordType;
            this.table = SqlBackend.this.tableName(recordType);
            this.columns = String.join(", ", recordType.fieldNames());
            this.keyOrder = recordType.keyFields().stream().map(Field::name).collect(Collectors.joining(", "));
            this.keyMatch = recordType.keyFields().stream().map(f -> f.name() + " = ?").collect(Collectors.joining(" AND "));
            this.insertColumns = " " + this.table + " (" + this.columns + ") VALUES ("
                + recordType.fields().stream().map(f -> "?").collect(Collectors.joining(", ")) + ")";
        }

        @Override
        public RecordType<R> type() {
            return this.recordType;
        }

        private List<R> readAll(final ResultSet rs) throws SQLException {
            final List<R> out = new ArrayList<>();
            final List<Field> fields = this.recordType.fields();
            while (rs.next()) {
                final Object[] values = new Object[fields.size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = column(rs, i + 1, fields.get(i));
                }
                try {
                    out.add(this.recordType.fromValues(values));
                } catch (final IllegalArgumentException e) {
                    SqlBackend.this.logger.warn("Skipped an unreadable entry in " + this.table + ": " + e.getMessage());
                }
            }
            return out;
        }

        private List<R> select(final Connection c, final String sql, final Object[] params, final List<Field> paramFields) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    bind(ps, i + 1, paramFields.get(i), params[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return this.readAll(rs);
                }
            }
        }

        @Override
        public CompletableFuture<Optional<R>> find(final Object... key) {
            final Object[] checked = this.recordType.checkKey(key);
            return SqlBackend.this.query(this.table, "reading " + this.recordType, Optional.empty(), c -> this.select(c,
                "SELECT " + this.columns + " FROM " + this.table + " WHERE " + this.keyMatch, checked, this.recordType.keyFields())
                .stream().findFirst());
        }

        @Override
        public CompletableFuture<List<R>> all() {
            return SqlBackend.this.query(this.table, "reading " + this.recordType, List.of(), c -> this.select(c,
                "SELECT " + this.columns + " FROM " + this.table + " ORDER BY " + this.keyOrder, new Object[0], List.of()));
        }

        @Override
        public CompletableFuture<List<R>> where(final String field, final Object value) {
            final Object[] params = converted(this.recordType, field, value);
            final Field f = this.recordType.field(field);
            return SqlBackend.this.query(this.table, "reading " + this.recordType, List.of(), c -> this.select(c,
                "SELECT " + this.columns + " FROM " + this.table + " WHERE " + field + " = ? ORDER BY " + this.keyOrder, params, List.of(f)));
        }

        @Override
        public CompletableFuture<List<R>> newest(final String timeField, final int offset, final int limit) {
            final Field f = this.recordType.field(timeField);
            if (f.kind() != Field.Kind.LONG && f.kind() != Field.Kind.INT) {
                throw new IllegalArgumentException(timeField + " is not a number field");
            }
            final Field number = Field.integer("n");
            return SqlBackend.this.query(this.table, "reading " + this.recordType, List.of(), c -> this.select(c,
                "SELECT " + this.columns + " FROM " + this.table + " ORDER BY " + timeField + " DESC, " + this.keyOrder + " LIMIT ? OFFSET ?",
                new Object[]{Math.max(0, limit), Math.max(0, offset)}, List.of(number, number)));
        }

        private void insert(final Connection c, final String verb, final List<R> records) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(verb + this.insertColumns)) {
                final List<Field> fields = this.recordType.fields();
                for (final R record : records) {
                    final Object[] values = this.recordType.values(record);
                    for (int i = 0; i < values.length; i++) {
                        bind(ps, i + 1, fields.get(i), values[i]);
                    }
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        @Override
        public CompletableFuture<Void> put(final R record) {
            return this.putAll(List.of(record));
        }

        @Override
        public CompletableFuture<Void> putAll(final List<R> records) {
            final List<R> copy = List.copyOf(records);
            copy.forEach(this.recordType::values); // a bad record fails here, before anything is queued
            return SqlBackend.this.write("saving " + copy.size() + " " + this.recordType, c -> {
                if (!copy.isEmpty()) {
                    this.insert(c, SqlBackend.this.dialect.upsert(), copy);
                }
                return null;
            });
        }

        private int update(final Connection c, final String sql, final Object[] params, final List<Field> paramFields) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    bind(ps, i + 1, paramFields.get(i), params[i]);
                }
                return ps.executeUpdate();
            }
        }

        @Override
        public CompletableFuture<Integer> remove(final Object... key) {
            final Object[] checked = this.recordType.checkKey(key);
            return SqlBackend.this.write("removing from " + this.recordType, c -> this.update(c,
                "DELETE FROM " + this.table + " WHERE " + this.keyMatch, checked, this.recordType.keyFields()));
        }

        @Override
        public CompletableFuture<Integer> removeWhere(final String field, final Object value) {
            final Object[] params = converted(this.recordType, field, value);
            final Field f = this.recordType.field(field);
            return SqlBackend.this.write("removing from " + this.recordType, c -> this.update(c,
                "DELETE FROM " + this.table + " WHERE " + field + " = ?", params, List.of(f)));
        }

        @Override
        public CompletableFuture<Integer> removeOlderThan(final String timeField, final long cutoff) {
            final Field f = this.recordType.field(timeField);
            if (f.kind() != Field.Kind.LONG && f.kind() != Field.Kind.INT) {
                throw new IllegalArgumentException(timeField + " is not a number field");
            }
            return SqlBackend.this.write("removing old " + this.recordType, c -> this.update(c,
                "DELETE FROM " + this.table + " WHERE " + timeField + " < ?", new Object[]{cutoff}, List.of(Field.number("cutoff"))));
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.query(this.table, "counting " + this.recordType, 0L, c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + this.table); ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            });
        }

        List<R> page(final Connection c, final int offset, final int limit) throws SQLException {
            final Field number = Field.integer("n");
            return this.select(c, "SELECT " + this.columns + " FROM " + this.table + " ORDER BY " + this.keyOrder + " LIMIT ? OFFSET ?",
                new Object[]{limit, offset}, List.of(number, number));
        }

        void importAll(final Connection c, final List<R> records) throws SQLException {
            if (!records.isEmpty()) {
                // Plain INSERT: a duplicate key would be a bug in the source, and must fail rather than lose a record.
                this.insert(c, "INSERT INTO", records);
            }
        }

        void clear(final Connection c) throws SQLException {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("DELETE FROM " + this.table);
            }
        }
    }

    // ------------------------------------------------------------------ migration

    @SuppressWarnings("unchecked")
    private <R> SqlTable<R> sqlTable(final RecordType<R> recordType) {
        return (SqlTable<R>) this.table(recordType);
    }

    @Override
    public <R> CompletableFuture<List<R>> read(final RecordType<R> recordType, final int offset, final int limit) {
        final SqlTable<R> table = this.sqlTable(recordType);
        return this.query(table.table, "reading " + recordType, List.of(), c -> table.page(c, offset, limit));
    }

    @Override
    public CompletableFuture<Void> beginImport() {
        return this.thread.run("starting the import into " + this.type.displayName(), () -> {
            this.checkWritable();
            if (this.connections == null) {
                throw new StorageException(this.type.displayName() + " storage is not open");
            }
            if (this.importConnection != null) {
                throw new StorageException("an import is already running");
            }
            final Connection c = this.connections.get();
            c.setAutoCommit(false);
            this.importConnection = c;
            for (final RecordType<?> recordType : RecordType.ALL) {
                this.tables.get(recordType).clear(c);
            }
        });
    }

    @Override
    public <R> CompletableFuture<Void> importBatch(final RecordType<R> recordType, final List<R> records) {
        final List<R> copy = List.copyOf(records);
        final SqlTable<R> table = this.sqlTable(recordType);
        return this.thread.run("importing " + copy.size() + " " + recordType, () -> {
            final Connection c = this.importConnection;
            if (c == null) {
                throw new StorageException("no import is running");
            }
            table.importAll(c, copy);
        });
    }

    @Override
    public CompletableFuture<Void> commitImport() {
        return this.thread.run("finishing the import into " + this.type.displayName(), () -> this.endImport(true));
    }

    @Override
    public CompletableFuture<Void> rollbackImport() {
        return this.thread.run("rolling back the import into " + this.type.displayName(), () -> this.endImport(false));
    }

    private void endImport(final boolean commit) throws SQLException {
        final Connection c = this.importConnection;
        if (c == null) {
            return;
        }
        try {
            if (commit) {
                c.commit();
            } else {
                c.rollback();
            }
        } finally {
            this.importConnection = null;
            c.setAutoCommit(true);
            if (this.connections != null) {
                this.connections.release(c);
            }
        }
    }
}
