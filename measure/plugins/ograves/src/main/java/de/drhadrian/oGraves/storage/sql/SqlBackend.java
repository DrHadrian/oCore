package de.drhadrian.oGraves.storage.sql;

import de.drhadrian.oGraves.storage.GraveRecord;
import de.drhadrian.oGraves.storage.GraveRepository;
import de.drhadrian.oGraves.storage.LootRecord;
import de.drhadrian.oGraves.storage.LootRepository;
import de.drhadrian.oGraves.storage.NotificationRecord;
import de.drhadrian.oGraves.storage.NotificationRepository;
import de.drhadrian.oGraves.storage.RecordType;
import de.drhadrian.oGraves.storage.StorageBackend;
import de.drhadrian.oGraves.storage.StorageException;
import de.drhadrian.oGraves.storage.StorageSettings;
import de.drhadrian.oGraves.storage.StorageThread;
import de.drhadrian.oGraves.storage.StorageType;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The SQL implementation shared by SQLite and MySQL/MariaDB; the differences live in {@link SqlDialect}
 * and the {@link ConnectionSource}. Statements are always prepared; only table names (validated
 * prefix + fixed names) are part of the SQL text.
 */
public final class SqlBackend implements StorageBackend {

    /** Current schema version, stored in the meta table. */
    public static final int SCHEMA_VERSION = 2;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String GRAVE_COLUMNS = "id, owner, owner_name, world, world_name, x, y, z, style, placed_base, original_base, "
        + "original_head, contents, xp, created_at, expires_at, state, placed, warned, trusted, snapshot, snapshot_xp, finished_at, "
        + "finished_by, finished_by_uuid";
    /** States of graves that are only history (see GraveRecord.FINISHED), for SQL. */
    private static final String FINISHED_STATES = "('looted', 'restored', 'removed')";
    private static final String LOOT_COLUMNS = "grave_id, time, looter, looter_name, owner, owner_name, kind, items, item_count, xp, "
        + "world, x, y, z";

    private final StorageType type;
    private final SqlDialect dialect;
    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final String graves;
    private final String loots;
    private final String notifications;
    private final String meta;
    private final List<String> dataTables;
    private final StorageThread thread;
    private @Nullable ConnectionSource connections;
    /** Open only during a migration import: every operation uses it, inside one transaction. */
    private @Nullable Connection importConnection;
    /** Read-only open of storage that doesn't exist yet: everything reads as empty. */
    private boolean missing;
    private int version;

    private final Graves graveRepository = new Graves();
    private final Loots lootRepository = new Loots();
    private final Notifications notificationRepository = new Notifications();

    public SqlBackend(final StorageType type, final StorageSettings settings, final Logger logger, final boolean readOnly) {
        if (type == StorageType.YAML) {
            throw new IllegalArgumentException("YAML is not an SQL backend");
        }
        this.type = type;
        this.dialect = type == StorageType.SQLITE ? SqlDialect.SQLITE : SqlDialect.MYSQL;
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        final String prefix = type == StorageType.SQLITE ? StorageSettings.SQLITE_PREFIX : settings.mysql().tablePrefix();
        this.graves = prefix + "graves";
        this.loots = prefix + "loot_log";
        this.notifications = prefix + "notifications";
        this.meta = prefix + "meta";
        this.dataTables = List.of(this.graves, this.loots, this.notifications);
        this.thread = new StorageThread("oGraves-Storage-" + type.configName() + (readOnly ? "-read" : ""), logger);
    }

    @Override
    public StorageType type() {
        return this.type;
    }

    @Override
    public int formatVersion() {
        return this.version;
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
    // v1  graves, loot_log, notifications and meta tables (first release)
    // v2  graves keep their contents at death (snapshot, snapshot_xp) and who finished them when
    //     (finished_at, finished_by, finished_by_uuid); finished graves stay as history; index by owner

    private void ensureSchema(final Connection c) throws SQLException, StorageException {
        final int found = this.detectVersion(c);
        if (found > SCHEMA_VERSION) {
            throw new StorageException(this.type.displayName() + " uses schema version " + found + ", but this oGraves version only knows "
                + SCHEMA_VERSION + ". Update oGraves or restore a backup; nothing was changed.");
        }
        if (this.readOnly) {
            if (found < 0) {
                this.missing = true;
            } else if (found < SCHEMA_VERSION) {
                throw new StorageException(this.type.displayName() + " still uses the old schema version " + found
                    + ". Start oGraves once with this storage type so it upgrades it, then try again.");
            }
            this.version = SCHEMA_VERSION;
            return;
        }
        if (found < 0) {
            this.createTables(c);
            this.writeVersion(c);
            this.version = SCHEMA_VERSION;
            this.logger.info("Created new " + this.type.displayName() + " storage (schema version " + SCHEMA_VERSION + ").");
            return;
        }
        if (found == SCHEMA_VERSION) {
            this.createTables(c); // adds tables that might have been dropped by hand
            if (!this.versionStored(c)) {
                this.writeVersion(c);
            }
            this.version = SCHEMA_VERSION;
            return;
        }
        this.logger.info(this.type.displayName() + " schema version " + found + " is older than " + SCHEMA_VERSION + ", upgrading.");
        this.backupNow(c, "schema-v" + found);
        final boolean transactional = this.dialect.transactionalSchemaChanges();
        if (transactional) {
            c.setAutoCommit(false);
        }
        try {
            this.createTables(c);
            this.upgradeToV2(c);
            this.writeVersion(c);
            if (transactional) {
                c.commit();
            }
        } catch (final SQLException | RuntimeException e) {
            if (transactional) {
                c.rollback();
                this.logger.error("Schema upgrade failed and was rolled back. The backup is in the backups folder.");
            } else {
                this.logger.error("Schema upgrade failed. The backup tables (suffix _bak_...) hold the old data.");
            }
            throw e;
        } finally {
            if (transactional) {
                c.setAutoCommit(true);
            }
        }
        this.version = SCHEMA_VERSION;
        this.logger.info(this.type.displayName() + " schema upgraded from version " + found + " to " + SCHEMA_VERSION + ".");
    }

    /** v1 → v2: the new grave columns; every grave's snapshot is what it holds now (the best there is). */
    private void upgradeToV2(final Connection c) throws SQLException {
        final SqlDialect d = this.dialect;
        final List<String> statements = new ArrayList<>();
        if (!this.columnExists(c, this.graves, "snapshot")) {
            statements.add("ALTER TABLE " + this.graves + " ADD COLUMN snapshot " + d.blobType());
            statements.add("UPDATE " + this.graves + " SET snapshot = contents");
        }
        if (!this.columnExists(c, this.graves, "snapshot_xp")) {
            statements.add("ALTER TABLE " + this.graves + " ADD COLUMN snapshot_xp INTEGER NOT NULL DEFAULT 0");
            statements.add("UPDATE " + this.graves + " SET snapshot_xp = xp");
        }
        if (!this.columnExists(c, this.graves, "finished_at")) {
            statements.add("ALTER TABLE " + this.graves + " ADD COLUMN finished_at BIGINT NOT NULL DEFAULT 0");
        }
        if (!this.columnExists(c, this.graves, "finished_by")) {
            statements.add("ALTER TABLE " + this.graves + " ADD COLUMN finished_by " + d.nameType() + " NOT NULL DEFAULT ''");
        }
        if (!this.columnExists(c, this.graves, "finished_by_uuid")) {
            statements.add("ALTER TABLE " + this.graves + " ADD COLUMN finished_by_uuid " + d.uuidType());
        }
        // MySQL creates indexes inside CREATE TABLE, so an existing table gets it here (SQLite: createTables).
        if (!this.indexExists(c, this.graves, "idx_graves_owner")) {
            statements.add("CREATE INDEX " + (this.type == StorageType.SQLITE ? this.prefix() : "") + "idx_graves_owner ON "
                + this.graves + " (owner, created_at)");
        }
        try (Statement st = c.createStatement()) {
            for (final String sql : statements) {
                st.execute(sql);
            }
        }
    }

    private String prefix() {
        return this.graves.substring(0, this.graves.length() - "graves".length());
    }

    private boolean indexExists(final Connection c, final String table, final String suffix) throws SQLException {
        try (ResultSet rs = c.getMetaData().getIndexInfo(c.getCatalog(), null, table, false, false)) {
            while (rs.next()) {
                final String name = rs.getString("INDEX_NAME");
                if (name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(suffix)) {
                    return true;
                }
            }
            return false;
        }
    }

    private boolean columnExists(final Connection c, final String table, final String column) throws SQLException {
        try (ResultSet rs = c.getMetaData().getColumns(c.getCatalog(), null, table, null)) {
            while (rs.next()) {
                if (rs.getString("COLUMN_NAME").equalsIgnoreCase(column)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** -1 = nothing there yet, otherwise the schema version. */
    private int detectVersion(final Connection c) throws SQLException {
        if (this.tableExists(c, this.meta)) {
            final String stored = this.storedVersion(c);
            if (stored != null) {
                try {
                    return Integer.parseInt(stored.trim());
                } catch (final NumberFormatException e) {
                    throw new SQLException("Unreadable schema version '" + stored + "' in " + this.meta, e);
                }
            }
        }
        return this.tableExists(c, this.graves) ? 1 : -1;
    }

    private @Nullable String storedVersion(final Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value FROM " + this.meta + " WHERE name = ?")) {
            ps.setString(1, "schema_version");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private boolean versionStored(final Connection c) throws SQLException {
        return this.tableExists(c, this.meta) && this.storedVersion(c) != null;
    }

    private void writeVersion(final Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(this.dialect.upsert() + " " + this.meta + " (name, value) VALUES (?, ?)")) {
            ps.setString(1, "schema_version");
            ps.setString(2, Integer.toString(SCHEMA_VERSION));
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

    /** Creates every table that doesn't exist yet (all statements are idempotent). */
    private void createTables(final Connection c) throws SQLException {
        final SqlDialect d = this.dialect;
        final String uuid = d.uuidType();
        final String name = d.nameType();
        final String blob = d.blobType();
        final String prefix = this.prefix();
        final List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE IF NOT EXISTS " + this.graves + " ("
            + "id " + uuid + " PRIMARY KEY, owner " + uuid + " NOT NULL, owner_name " + name + " NOT NULL, "
            + "world " + uuid + " NOT NULL, world_name TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, "
            + "style " + name + " NOT NULL, placed_base TEXT NOT NULL, original_base TEXT NOT NULL, original_head TEXT NOT NULL, "
            + "contents " + blob + " NOT NULL, xp INTEGER NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, "
            + "state " + name + " NOT NULL, placed INTEGER NOT NULL, warned INTEGER NOT NULL, trusted TEXT NOT NULL, "
            + "snapshot " + blob + ", snapshot_xp INTEGER NOT NULL DEFAULT 0, finished_at BIGINT NOT NULL DEFAULT 0, "
            + "finished_by " + name + " NOT NULL DEFAULT '', finished_by_uuid " + uuid
            + d.inlineIndex("idx_graves_owner", "owner, created_at")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.loots + " ("
            + "id " + d.autoIdColumn() + ", grave_id " + uuid + " NOT NULL, time BIGINT NOT NULL, "
            + "looter " + uuid + " NOT NULL, looter_name " + name + " NOT NULL, owner " + uuid + " NOT NULL, owner_name " + name + " NOT NULL, "
            + "kind " + name + " NOT NULL, items " + blob + " NOT NULL, item_count INTEGER NOT NULL, xp INTEGER NOT NULL, "
            + "world " + uuid + " NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL"
            + d.inlineIndex("idx_loot_owner", "owner, id") + d.inlineIndex("idx_loot_looter", "looter, id")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.notifications + " ("
            + "id " + d.autoIdColumn() + ", player " + uuid + " NOT NULL, message TEXT NOT NULL, created_at BIGINT NOT NULL"
            + d.inlineIndex("idx_notify_player", "player")
            + ")" + d.tableOptions());
        statements.addAll(d.separateIndex(prefix + "idx_graves_owner", this.graves, "owner, created_at"));
        statements.addAll(d.separateIndex(prefix + "idx_loot_owner", this.loots, "owner, id"));
        statements.addAll(d.separateIndex(prefix + "idx_loot_looter", this.loots, "looter, id"));
        statements.addAll(d.separateIndex(prefix + "idx_notify_player", this.notifications, "player"));
        statements.add("CREATE TABLE IF NOT EXISTS " + this.meta + " (name VARCHAR(64) PRIMARY KEY, value VARCHAR(255) NOT NULL)" + d.tableOptions());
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
            final File target = new File(folder, "graves-" + reason + "-" + stamp + ".db");
            try (Statement st = c.createStatement()) {
                st.execute("VACUUM INTO '" + target.getAbsolutePath().replace("'", "''") + "'");
            }
            this.logger.info("Backed up SQLite to " + target.getPath() + ".");
            return target.getPath();
        }
        final String suffix = "_bak_" + stamp;
        final List<String> copied = new ArrayList<>();
        for (final String table : this.dataTables) {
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
    private void inTransaction(final SqlWork<Void> work) throws SQLException, StorageException {
        this.withConnection(c -> {
            if (this.importConnection != null) {
                return work.apply(c);
            }
            c.setAutoCommit(false);
            try {
                work.apply(c);
                c.commit();
            } catch (final SQLException | StorageException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            return null;
        });
    }

    private void checkWritable() throws StorageException {
        if (this.readOnly) {
            throw new StorageException(this.type.displayName() + " was opened read-only");
        }
    }

    private CompletableFuture<Void> write(final String what, final SqlWork<Void> work) {
        return this.thread.run(what, () -> {
            this.checkWritable();
            this.withConnection(work);
        });
    }

    private <T> CompletableFuture<T> query(final String what, final T whenMissing, final SqlWork<T> work) {
        return this.thread.supply(what, () -> this.missing ? whenMissing : this.withConnection(work));
    }

    private long countOf(final String table) throws SQLException, StorageException {
        if (this.missing) {
            return 0;
        }
        return this.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + table); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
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

    // ------------------------------------------------------------------ row mapping

    private static GraveRecord readGrave(final ResultSet rs) throws SQLException {
        return new GraveRecord(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("owner")), rs.getString("owner_name"),
            UUID.fromString(rs.getString("world")), rs.getString("world_name"), rs.getInt("x"), rs.getInt("y"), rs.getInt("z"),
            rs.getString("style"), rs.getString("placed_base"), rs.getString("original_base"), rs.getString("original_head"),
            rs.getBytes("contents"), rs.getInt("xp"), rs.getLong("created_at"), rs.getLong("expires_at"), rs.getString("state"),
            rs.getInt("placed") != 0, rs.getInt("warned") != 0, rs.getString("trusted"),
            snapshotOf(rs), rs.getInt("snapshot_xp"), rs.getLong("finished_at"), rs.getString("finished_by"), uuidOrNull(rs.getString("finished_by_uuid")));
    }

    /** Rows from before schema 2 got their snapshot in the upgrade; a row written by hand without one falls back to its contents. */
    private static byte[] snapshotOf(final ResultSet rs) throws SQLException {
        final byte[] snapshot = rs.getBytes("snapshot");
        return snapshot != null ? snapshot : rs.getBytes("contents");
    }

    private static @Nullable UUID uuidOrNull(final @Nullable String raw) {
        return raw == null || raw.isEmpty() ? null : UUID.fromString(raw);
    }

    /** Runs the query; one broken row must not stop the others from loading (it is skipped with a warning). */
    private List<GraveRecord> readGraves(final PreparedStatement ps, final boolean skipBroken) throws SQLException {
        final List<GraveRecord> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                try {
                    out.add(readGrave(rs));
                } catch (final RuntimeException e) {
                    if (!skipBroken) {
                        throw new SQLException("Unreadable grave row '" + rs.getString("id") + "': " + e.getMessage(), e);
                    }
                    this.logger.warn("Skipping unreadable grave row '" + rs.getString("id") + "': " + e.getMessage());
                }
            }
        }
        return out;
    }

    private String graveUpsert() {
        return this.dialect.upsert() + " " + this.graves + " (" + GRAVE_COLUMNS + ")"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    private static void bindGrave(final PreparedStatement ps, final GraveRecord r) throws SQLException {
        int i = 1;
        ps.setString(i++, r.id().toString());
        ps.setString(i++, r.owner().toString());
        ps.setString(i++, r.ownerName());
        ps.setString(i++, r.world().toString());
        ps.setString(i++, r.worldName());
        ps.setInt(i++, r.x());
        ps.setInt(i++, r.y());
        ps.setInt(i++, r.z());
        ps.setString(i++, r.style());
        ps.setString(i++, r.placedBase());
        ps.setString(i++, r.originalBase());
        ps.setString(i++, r.originalHead());
        ps.setBytes(i++, r.contents());
        ps.setInt(i++, r.xp());
        ps.setLong(i++, r.createdAt());
        ps.setLong(i++, r.expiresAt());
        ps.setString(i++, r.state());
        ps.setInt(i++, r.placed() ? 1 : 0);
        ps.setInt(i++, r.warned() ? 1 : 0);
        ps.setString(i++, r.trusted());
        ps.setBytes(i++, r.snapshot());
        ps.setInt(i++, r.snapshotXp());
        ps.setLong(i++, r.finishedAt());
        ps.setString(i++, r.finishedBy());
        if (r.finishedById() == null) {
            ps.setNull(i, java.sql.Types.VARCHAR);
        } else {
            ps.setString(i, r.finishedById().toString());
        }
    }

    private static LootRecord readLoot(final ResultSet rs) throws SQLException {
        return new LootRecord(rs.getLong("id"), UUID.fromString(rs.getString("grave_id")), rs.getLong("time"),
            UUID.fromString(rs.getString("looter")), rs.getString("looter_name"), UUID.fromString(rs.getString("owner")),
            rs.getString("owner_name"), rs.getString("kind"), rs.getBytes("items"), rs.getInt("item_count"), rs.getInt("xp"),
            UUID.fromString(rs.getString("world")), rs.getInt("x"), rs.getInt("y"), rs.getInt("z"));
    }

    private String lootInsert(final boolean withId) {
        return "INSERT INTO " + this.loots + " (" + (withId ? "id, " : "") + LOOT_COLUMNS + ")"
            + " VALUES (" + (withId ? "?, " : "") + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    private static void bindLoot(final PreparedStatement ps, final LootRecord r, final boolean withId) throws SQLException {
        int i = 1;
        if (withId) {
            ps.setLong(i++, r.id());
        }
        ps.setString(i++, r.graveId().toString());
        ps.setLong(i++, r.time());
        ps.setString(i++, r.looter().toString());
        ps.setString(i++, r.looterName());
        ps.setString(i++, r.owner().toString());
        ps.setString(i++, r.ownerName());
        ps.setString(i++, r.kind());
        ps.setBytes(i++, r.items());
        ps.setInt(i++, r.itemCount());
        ps.setInt(i++, r.xp());
        ps.setString(i++, r.world().toString());
        ps.setInt(i++, r.x());
        ps.setInt(i++, r.y());
        ps.setInt(i, r.z());
    }

    private static NotificationRecord readNotification(final ResultSet rs) throws SQLException {
        return new NotificationRecord(rs.getLong("id"), UUID.fromString(rs.getString("player")), rs.getString("message"), rs.getLong("created_at"));
    }

    // ------------------------------------------------------------------ repositories

    @Override
    public GraveRepository graves() {
        return this.graveRepository;
    }

    @Override
    public LootRepository loots() {
        return this.lootRepository;
    }

    @Override
    public NotificationRepository notifications() {
        return this.notificationRepository;
    }

    private final class Graves implements GraveRepository {

        @Override
        public CompletableFuture<List<GraveRecord>> findAll() {
            return SqlBackend.this.query("loading graves", List.of(), c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.graves)) {
                    return SqlBackend.this.readGraves(ps, true);
                }
            });
        }

        @Override
        public CompletableFuture<List<GraveRecord>> findLive() {
            return SqlBackend.this.query("loading graves", List.of(), c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.graves
                    + " WHERE state NOT IN " + FINISHED_STATES)) {
                    return SqlBackend.this.readGraves(ps, true);
                }
            });
        }

        @Override
        public CompletableFuture<@Nullable GraveRecord> find(final UUID graveId) {
            return SqlBackend.this.query("reading grave " + graveId, null, c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.graves + " WHERE id = ?")) {
                    ps.setString(1, graveId.toString());
                    final List<GraveRecord> found = SqlBackend.this.readGraves(ps, false);
                    return found.isEmpty() ? null : found.getFirst();
                }
            });
        }

        @Override
        public CompletableFuture<List<GraveRecord>> ofOwner(final UUID owner, final int page, final int pageSize) {
            return SqlBackend.this.query("reading the graves of " + owner, List.of(), c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.graves
                    + " WHERE owner = ? ORDER BY created_at DESC, id LIMIT ? OFFSET ?")) {
                    ps.setString(1, owner.toString());
                    ps.setInt(2, pageSize);
                    ps.setInt(3, Math.max(0, page - 1) * pageSize);
                    return SqlBackend.this.readGraves(ps, true);
                }
            });
        }

        @Override
        public CompletableFuture<Long> countOfOwner(final UUID owner) {
            return SqlBackend.this.query("counting the graves of " + owner, 0L, c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + SqlBackend.this.graves + " WHERE owner = ?")) {
                    ps.setString(1, owner.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                }
            });
        }

        @Override
        public CompletableFuture<Integer> deleteFinishedBefore(final long time) {
            return SqlBackend.this.thread.supply("deleting old finished graves", () -> {
                SqlBackend.this.checkWritable();
                return SqlBackend.this.missing ? 0 : SqlBackend.this.withConnection(c -> {
                    // In batches, so a big history never holds a long lock.
                    int total = 0;
                    while (true) {
                        final List<String> ids = new ArrayList<>();
                        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + SqlBackend.this.graves
                            + " WHERE state IN " + FINISHED_STATES + " AND finished_at < ? LIMIT 500")) {
                            ps.setLong(1, time);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    ids.add(rs.getString(1));
                                }
                            }
                        }
                        if (ids.isEmpty()) {
                            return total;
                        }
                        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.graves
                            + " WHERE id = ? AND state IN " + FINISHED_STATES)) {
                            for (final String id : ids) {
                                ps.setString(1, id);
                                ps.addBatch();
                            }
                            for (final int deleted : ps.executeBatch()) {
                                total += Math.max(0, deleted);
                            }
                        }
                    }
                });
            });
        }

        @Override
        public CompletableFuture<Void> save(final GraveRecord grave) {
            return SqlBackend.this.write("saving grave " + grave.id(), c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.graveUpsert())) {
                    bindGrave(ps, grave);
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Void> delete(final UUID graveId) {
            return SqlBackend.this.write("deleting grave " + graveId, c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.graves + " WHERE id = ?")) {
                    ps.setString(1, graveId.toString());
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting graves", () -> SqlBackend.this.countOf(SqlBackend.this.graves));
        }
    }

    private final class Loots implements LootRepository {

        @Override
        public CompletableFuture<Void> add(final LootRecord entry) {
            return SqlBackend.this.write("logging a loot", c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.lootInsert(false))) {
                    bindLoot(ps, entry, false);
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<LootRecord>> ofPlayer(final UUID player, final int page, final int pageSize) {
            return SqlBackend.this.query("reading the loot log", List.of(), c -> {
                final List<LootRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.loots
                    + " WHERE owner = ? OR looter = ? ORDER BY id DESC LIMIT ? OFFSET ?")) {
                    ps.setString(1, player.toString());
                    ps.setString(2, player.toString());
                    ps.setInt(3, pageSize);
                    ps.setInt(4, Math.max(0, page - 1) * pageSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            try {
                                out.add(readLoot(rs));
                            } catch (final RuntimeException e) {
                                SqlBackend.this.logger.warn("Skipping unreadable loot log row " + rs.getLong("id") + ": " + e.getMessage());
                            }
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Integer> deleteOlderThan(final long time) {
            return SqlBackend.this.thread.supply("deleting old loot log entries", () -> {
                SqlBackend.this.checkWritable();
                return SqlBackend.this.missing ? 0 : SqlBackend.this.withConnection(c -> {
                    // In batches by id, so a big log never holds a long lock.
                    int total = 0;
                    while (true) {
                        final List<Long> ids = new ArrayList<>();
                        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + SqlBackend.this.loots
                            + " WHERE time < ? ORDER BY id LIMIT 1000")) {
                            ps.setLong(1, time);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    ids.add(rs.getLong(1));
                                }
                            }
                        }
                        if (ids.isEmpty()) {
                            return total;
                        }
                        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.loots
                            + " WHERE id >= ? AND id <= ? AND time < ?")) {
                            ps.setLong(1, ids.getFirst());
                            ps.setLong(2, ids.getLast());
                            ps.setLong(3, time);
                            total += ps.executeUpdate();
                        }
                    }
                });
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting the loot log", () -> SqlBackend.this.countOf(SqlBackend.this.loots));
        }
    }

    private final class Notifications implements NotificationRepository {

        @Override
        public CompletableFuture<Void> add(final UUID player, final String message) {
            return SqlBackend.this.write("queueing a notification", c -> {
                try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO " + SqlBackend.this.notifications + " (player, message, created_at) VALUES (?, ?, ?)")) {
                    ps.setString(1, player.toString());
                    ps.setString(2, message);
                    ps.setLong(3, System.currentTimeMillis());
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<String>> take(final UUID player) {
            return SqlBackend.this.thread.supply("delivering notifications", () -> {
                if (SqlBackend.this.missing) {
                    return List.of();
                }
                SqlBackend.this.checkWritable();
                final List<String> out = new ArrayList<>();
                SqlBackend.this.inTransaction(c -> {
                    try (PreparedStatement ps = c.prepareStatement("SELECT message FROM " + SqlBackend.this.notifications
                        + " WHERE player = ? ORDER BY id")) {
                        ps.setString(1, player.toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(rs.getString(1));
                            }
                        }
                    }
                    if (!out.isEmpty()) {
                        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.notifications + " WHERE player = ?")) {
                            ps.setString(1, player.toString());
                            ps.executeUpdate();
                        }
                    }
                    return null;
                });
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting notifications", () -> SqlBackend.this.countOf(SqlBackend.this.notifications));
        }
    }

    // ------------------------------------------------------------------ migration access

    private String tableOf(final RecordType<?> type) {
        if (type == RecordType.GRAVES) {
            return this.graves;
        }
        if (type == RecordType.LOOTS) {
            return this.loots;
        }
        if (type == RecordType.NOTIFICATIONS) {
            return this.notifications;
        }
        throw new IllegalArgumentException("Unknown record type " + type);
    }

    @Override
    public <R> CompletableFuture<Long> count(final RecordType<R> type) {
        return this.thread.supply("counting " + type, () -> this.countOf(this.tableOf(type)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> CompletableFuture<List<R>> read(final RecordType<R> type, final int offset, final int limit) {
        return this.query("reading " + type, List.of(), c -> {
            final List<R> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + this.tableOf(type) + " ORDER BY id LIMIT ? OFFSET ?")) {
                ps.setInt(1, limit);
                ps.setInt(2, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        final Object record;
                        if (type == RecordType.GRAVES) {
                            record = readGrave(rs);
                        } else if (type == RecordType.LOOTS) {
                            record = readLoot(rs);
                        } else {
                            record = readNotification(rs);
                        }
                        out.add((R) record);
                    }
                }
            }
            return out;
        });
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
            try (Statement st = c.createStatement()) {
                for (final String table : this.dataTables) {
                    st.executeUpdate("DELETE FROM " + table);
                }
            }
        });
    }

    @Override
    public <R> CompletableFuture<Void> importBatch(final RecordType<R> type, final List<R> records) {
        return this.thread.run("importing " + records.size() + " " + type, () -> {
            final Connection c = this.importConnection;
            if (c == null) {
                throw new StorageException("no import is running");
            }
            final String sql;
            if (type == RecordType.GRAVES) {
                sql = this.graveUpsert();
            } else if (type == RecordType.LOOTS) {
                sql = this.lootInsert(true);
            } else {
                sql = "INSERT INTO " + this.notifications + " (id, player, message, created_at) VALUES (?, ?, ?, ?)";
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (final R record : records) {
                    if (record instanceof final GraveRecord r) {
                        bindGrave(ps, r);
                    } else if (record instanceof final LootRecord r) {
                        bindLoot(ps, r, true);
                    } else if (record instanceof final NotificationRecord r) {
                        ps.setLong(1, r.id());
                        ps.setString(2, r.player().toString());
                        ps.setString(3, r.message());
                        ps.setLong(4, r.createdAt());
                    }
                    ps.addBatch();
                }
                ps.executeBatch();
            }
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
