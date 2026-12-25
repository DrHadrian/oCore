package de.drhadrian.oStats.storage.sql;

import de.drhadrian.oStats.storage.DailyRecord;
import de.drhadrian.oStats.storage.GoalRecord;
import de.drhadrian.oStats.storage.GoalRepository;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.MilestoneRepository;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.PlayerRepository;
import de.drhadrian.oStats.storage.RecordType;
import de.drhadrian.oStats.storage.SessionRecord;
import de.drhadrian.oStats.storage.SessionRepository;
import de.drhadrian.oStats.storage.SettingRecord;
import de.drhadrian.oStats.storage.SettingsRepository;
import de.drhadrian.oStats.storage.StatDelta;
import de.drhadrian.oStats.storage.StatRecord;
import de.drhadrian.oStats.storage.StatRepository;
import de.drhadrian.oStats.storage.StorageBackend;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageSettings;
import de.drhadrian.oStats.storage.StorageThread;
import de.drhadrian.oStats.storage.StorageType;
import de.drhadrian.oStats.storage.StatKey;
import de.drhadrian.oStats.storage.VanillaRecord;
import de.drhadrian.oStats.storage.VanillaRepository;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The SQL implementation shared by SQLite and MySQL/MariaDB; the differences live in {@link SqlDialect}
 * and the {@link ConnectionSource}. Statements are always prepared; only table names (validated
 * prefix + fixed names) and fixed column lists are part of the SQL text.
 */
public final class SqlBackend implements StorageBackend {

    /** Current schema version, stored in the meta table. */
    public static final int SCHEMA_VERSION = 1;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String PLAYER_COLUMNS = "id, name, first_seen, last_seen, last_day";
    private static final String SESSION_COLUMNS = "id, player, started, ended, active_ms, afk_ms";

    private final StorageType type;
    private final SqlDialect dialect;
    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final String players;
    private final String stats;
    private final String daily;
    private final String sessions;
    private final String settingsTable;
    private final String milestonesTable;
    private final String goalsTable;
    private final String vanillaTable;
    private final String meta;
    private final List<String> dataTables;
    private final StorageThread thread;
    private @Nullable ConnectionSource connections;
    /** Open only during a migration import: every operation uses it, inside one transaction. */
    private @Nullable Connection importConnection;
    /** Read-only open of storage that doesn't exist yet: everything reads as empty. */
    private boolean missing;
    private int version;

    private final Players playerRepository = new Players();
    private final Stats statRepository = new Stats();
    private final Sessions sessionRepository = new Sessions();
    private final Settings settingsRepository = new Settings();
    private final Milestones milestoneRepository = new Milestones();
    private final Goals goalRepository = new Goals();
    private final Vanilla vanillaRepository = new Vanilla();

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
        this.players = prefix + "players";
        this.stats = prefix + "stats";
        this.daily = prefix + "daily";
        this.sessions = prefix + "sessions";
        this.settingsTable = prefix + "settings";
        this.milestonesTable = prefix + "milestones";
        this.goalsTable = prefix + "goals";
        this.vanillaTable = prefix + "vanilla";
        this.meta = prefix + "meta";
        this.dataTables = List.of(this.players, this.stats, this.daily, this.sessions, this.settingsTable, this.milestonesTable, this.goalsTable,
            this.vanillaTable);
        this.thread = new StorageThread("oStats-Storage-" + type.configName() + (readOnly ? "-read" : ""), logger);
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
    // v1  players, stats, daily, sessions, settings and meta tables (first release)

    private void ensureSchema(final Connection c) throws SQLException, StorageException {
        final int found = this.detectVersion(c);
        if (found > SCHEMA_VERSION) {
            throw new StorageException(this.type.displayName() + " uses schema version " + found + ", but this oStats version only knows "
                + SCHEMA_VERSION + ". Update oStats or restore a backup; nothing was changed.");
        }
        if (this.readOnly) {
            if (found < 0) {
                this.missing = true;
            }
            this.version = SCHEMA_VERSION;
            return;
        }
        if (found < 0) {
            this.createTables(c);
            this.writeMeta(c, "schema_version", Integer.toString(SCHEMA_VERSION));
            this.version = SCHEMA_VERSION;
            this.logger.info("Created new " + this.type.displayName() + " storage (schema version " + SCHEMA_VERSION + ").");
            return;
        }
        // found == SCHEMA_VERSION. Future upgrades go here: back up first (backupNow), then change
        // the schema inside a transaction where the dialect allows it, then write the new version.
        this.createTables(c); // adds tables that might have been dropped by hand
        if (!this.versionStored(c)) {
            this.writeMeta(c, "schema_version", Integer.toString(SCHEMA_VERSION));
        }
        this.version = SCHEMA_VERSION;
    }

    /** -1 = nothing there yet, otherwise the schema version. */
    private int detectVersion(final Connection c) throws SQLException {
        if (this.tableExists(c, this.meta)) {
            final String stored = this.readMeta(c, "schema_version");
            if (stored != null) {
                try {
                    return Integer.parseInt(stored.trim());
                } catch (final NumberFormatException e) {
                    throw new SQLException("Unreadable schema version '" + stored + "' in " + this.meta, e);
                }
            }
        }
        return this.tableExists(c, this.players) ? 1 : -1;
    }

    private @Nullable String readMeta(final Connection c, final String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value FROM " + this.meta + " WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private boolean versionStored(final Connection c) throws SQLException {
        return this.tableExists(c, this.meta) && this.readMeta(c, "schema_version") != null;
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

    /** Creates every table that doesn't exist yet (all statements are idempotent). */
    private void createTables(final Connection c) throws SQLException {
        final SqlDialect d = this.dialect;
        final String uuid = d.uuidType();
        final String name = d.nameType();
        final String prefix = this.players.substring(0, this.players.length() - "players".length());
        final List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE IF NOT EXISTS " + this.players + " ("
            + "id " + uuid + " PRIMARY KEY, name " + name + " NOT NULL, first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, "
            + "last_day INTEGER NOT NULL"
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.stats + " ("
            + "player " + uuid + " NOT NULL, stat " + name + " NOT NULL, value BIGINT NOT NULL, "
            + "PRIMARY KEY (player, stat)" + d.inlineIndex("idx_stats_stat", "stat")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.daily + " ("
            + "player " + uuid + " NOT NULL, day INTEGER NOT NULL, stat " + name + " NOT NULL, value BIGINT NOT NULL, "
            + "PRIMARY KEY (player, day, stat)" + d.inlineIndex("idx_daily_day", "day")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.sessions + " ("
            + "id " + uuid + " PRIMARY KEY, player " + uuid + " NOT NULL, started BIGINT NOT NULL, ended BIGINT NOT NULL, "
            + "active_ms BIGINT NOT NULL, afk_ms BIGINT NOT NULL"
            + d.inlineIndex("idx_sessions_player", "player, started")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.settingsTable + " ("
            + "player " + uuid + " NOT NULL, name " + name + " NOT NULL, value VARCHAR(" + SettingRecord.MAX_VALUE + ") NOT NULL, "
            + "PRIMARY KEY (player, name)" + d.inlineIndex("idx_settings_name", "name")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.milestonesTable + " ("
            + "player " + uuid + " NOT NULL, milestone " + name + " NOT NULL, reached BIGINT NOT NULL, "
            + "PRIMARY KEY (player, milestone)"
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.vanillaTable + " ("
            + "player " + uuid + " NOT NULL, stat " + name + " NOT NULL, value BIGINT NOT NULL, "
            + "PRIMARY KEY (player, stat)"
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.goalsTable + " ("
            + "goal " + name + " PRIMARY KEY, reached BIGINT NOT NULL"
            + ")" + d.tableOptions());
        statements.addAll(d.separateIndex(prefix + "idx_stats_stat", this.stats, "stat"));
        statements.addAll(d.separateIndex(prefix + "idx_daily_day", this.daily, "day"));
        statements.addAll(d.separateIndex(prefix + "idx_settings_name", this.settingsTable, "name"));
        statements.addAll(d.separateIndex(prefix + "idx_sessions_player", this.sessions, "player, started"));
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
            final File target = new File(folder, "stats-" + reason + "-" + stamp + ".db");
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
    public CompletableFuture<Optional<String>> meta(final String name) {
        return this.query("reading " + name, Optional.empty(), c -> Optional.ofNullable(this.readMeta(c, name)));
    }

    @Override
    public CompletableFuture<Void> setMeta(final String name, final String value) {
        return this.write("saving " + name, c -> {
            this.writeMeta(c, name, value);
            return null;
        });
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

    private static PlayerRecord readPlayer(final ResultSet rs) throws SQLException {
        return new PlayerRecord(UUID.fromString(rs.getString("id")), rs.getString("name"), rs.getLong("first_seen"),
            rs.getLong("last_seen"), rs.getInt("last_day"));
    }

    private static void bindPlayer(final PreparedStatement ps, final PlayerRecord r) throws SQLException {
        int i = 1;
        ps.setString(i++, r.id().toString());
        ps.setString(i++, r.name());
        ps.setLong(i++, r.firstSeen());
        ps.setLong(i++, r.lastSeen());
        ps.setInt(i, r.lastDay());
    }

    private String playerUpsert() {
        return this.dialect.upsert() + " " + this.players + " (" + PLAYER_COLUMNS + ") VALUES (?, ?, ?, ?, ?)";
    }

    private static StatRecord readStat(final ResultSet rs) throws SQLException {
        return new StatRecord(UUID.fromString(rs.getString("player")), rs.getString("stat"), rs.getLong("value"));
    }

    private static DailyRecord readDaily(final ResultSet rs) throws SQLException {
        return new DailyRecord(UUID.fromString(rs.getString("player")), rs.getInt("day"), rs.getString("stat"), rs.getLong("value"));
    }

    private static SessionRecord readSession(final ResultSet rs) throws SQLException {
        return new SessionRecord(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("player")), rs.getLong("started"),
            rs.getLong("ended"), rs.getLong("active_ms"), rs.getLong("afk_ms"));
    }

    private static void bindSession(final PreparedStatement ps, final SessionRecord r) throws SQLException {
        int i = 1;
        ps.setString(i++, r.id().toString());
        ps.setString(i++, r.player().toString());
        ps.setLong(i++, r.started());
        ps.setLong(i++, r.ended());
        ps.setLong(i++, r.activeMillis());
        ps.setLong(i, r.afkMillis());
    }

    private String sessionUpsert() {
        return this.dialect.upsert() + " " + this.sessions + " (" + SESSION_COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?)";
    }

    // ------------------------------------------------------------------ repositories

    @Override
    public PlayerRepository players() {
        return this.playerRepository;
    }

    @Override
    public StatRepository stats() {
        return this.statRepository;
    }

    @Override
    public SessionRepository sessions() {
        return this.sessionRepository;
    }

    @Override
    public SettingsRepository playerSettings() {
        return this.settingsRepository;
    }

    @Override
    public MilestoneRepository milestones() {
        return this.milestoneRepository;
    }

    @Override
    public GoalRepository goals() {
        return this.goalRepository;
    }

    @Override
    public VanillaRepository vanilla() {
        return this.vanillaRepository;
    }

    @Override
    public CompletableFuture<Void> resetPlayer(final UUID player) {
        return this.write("resetting " + player, c -> {
            this.deleteOf(c, player, this.stats, this.daily, this.sessions, this.milestonesTable);
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> removePlayer(final UUID player) {
        return this.write("removing " + player, c -> {
            this.deleteOf(c, player, this.stats, this.daily, this.sessions, this.settingsTable, this.milestonesTable, this.vanillaTable);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + this.players + " WHERE id = ?")) {
                ps.setString(1, player.toString());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** Deletes the player's rows from tables that have a {@code player} column. */
    private void deleteOf(final Connection c, final UUID player, final String... tables) throws SQLException {
        for (final String table : tables) {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE player = ?")) {
                ps.setString(1, player.toString());
                ps.executeUpdate();
            }
        }
    }

    private final class Players implements PlayerRepository {

        @Override
        public CompletableFuture<Optional<PlayerRecord>> find(final UUID id) {
            return SqlBackend.this.query("loading player " + id, Optional.empty(), c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.players + " WHERE id = ?")) {
                    ps.setString(1, id.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? Optional.of(readPlayer(rs)) : Optional.empty();
                    }
                }
            });
        }

        @Override
        public CompletableFuture<List<PlayerRecord>> findAll() {
            return SqlBackend.this.query("loading players", List.of(), c -> {
                final List<PlayerRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.players); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try {
                            out.add(readPlayer(rs));
                        } catch (final RuntimeException e) {
                            // One broken row must not stop every other player from loading.
                            SqlBackend.this.logger.warn("Skipping unreadable player row '" + rs.getString("id") + "': " + e.getMessage());
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> saveAll(final List<PlayerRecord> records) {
            final List<PlayerRecord> copy = List.copyOf(records);
            return SqlBackend.this.write("saving " + copy.size() + " players", c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.playerUpsert())) {
                    for (final PlayerRecord r : copy) {
                        bindPlayer(ps, r);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Integer> insertMissing(final List<PlayerRecord> records) {
            final List<PlayerRecord> copy = List.copyOf(records);
            return SqlBackend.this.write("adding " + copy.size() + " players", c -> {
                int inserted = 0;
                // Check, then insert, in one transaction on the one storage thread: nothing else writes in between.
                try (PreparedStatement exists = c.prepareStatement("SELECT 1 FROM " + SqlBackend.this.players + " WHERE id = ?");
                     PreparedStatement insert = c.prepareStatement("INSERT INTO " + SqlBackend.this.players + " (" + PLAYER_COLUMNS
                         + ") VALUES (?, ?, ?, ?, ?)")) {
                    for (final PlayerRecord r : copy) {
                        exists.setString(1, r.id().toString());
                        try (ResultSet rs = exists.executeQuery()) {
                            if (rs.next()) {
                                continue;
                            }
                        }
                        bindPlayer(insert, r);
                        insert.executeUpdate();
                        inserted++;
                    }
                }
                return inserted;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting players", () -> SqlBackend.this.countOf(SqlBackend.this.players));
        }
    }

    private final class Stats implements StatRepository {

        @Override
        public CompletableFuture<Void> add(final List<StatDelta> deltas) {
            final List<StatDelta> copy = List.copyOf(deltas);
            return SqlBackend.this.write("saving " + copy.size() + " stat changes", c -> {
                final SqlDialect d = SqlBackend.this.dialect;
                try (PreparedStatement total = c.prepareStatement("INSERT INTO " + SqlBackend.this.stats + " (player, stat, value) VALUES (?, ?, ?)"
                    + d.onConflictAdd("player, stat", "value"));
                     PreparedStatement day = c.prepareStatement("INSERT INTO " + SqlBackend.this.daily + " (player, day, stat, value) VALUES (?, ?, ?, ?)"
                         + d.onConflictAdd("player, day, stat", "value"))) {
                    boolean anyDaily = false;
                    for (final StatDelta delta : copy) {
                        total.setString(1, delta.player().toString());
                        total.setString(2, delta.stat());
                        total.setLong(3, delta.amount());
                        total.setLong(4, delta.amount());
                        total.addBatch();
                        if (delta.daily()) {
                            day.setString(1, delta.player().toString());
                            day.setInt(2, delta.day());
                            day.setString(3, delta.stat());
                            day.setLong(4, delta.amount());
                            day.setLong(5, delta.amount());
                            day.addBatch();
                            anyDaily = true;
                        }
                    }
                    total.executeBatch();
                    if (anyDaily) {
                        day.executeBatch();
                    }
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Map<String, Long>> totals(final UUID player) {
            return SqlBackend.this.query("loading the stats of " + player, Map.of(), c -> {
                final Map<String, Long> out = new LinkedHashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT stat, value FROM " + SqlBackend.this.stats + " WHERE player = ? ORDER BY stat")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(rs.getString(1), rs.getLong(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> sumSince(final UUID player, final String stat, final int fromDay) {
            return SqlBackend.this.query("adding up " + stat + " of " + player, 0L, c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(SUM(value), 0) FROM " + SqlBackend.this.daily
                    + " WHERE player = ? AND stat = ? AND day >= ?")) {
                    ps.setString(1, player.toString());
                    ps.setString(2, stat);
                    ps.setInt(3, fromDay);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getLong(1) : 0L;
                    }
                }
            });
        }

        @Override
        public CompletableFuture<Map<String, Long>> sumsSince(final UUID player, final int fromDay) {
            return SqlBackend.this.query("adding up the daily values of " + player, Map.of(), c -> {
                final Map<String, Long> out = new LinkedHashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT stat, SUM(value) FROM " + SqlBackend.this.daily
                    + " WHERE player = ? AND day >= ? GROUP BY stat ORDER BY stat")) {
                    ps.setString(1, player.toString());
                    ps.setInt(2, fromDay);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(rs.getString(1), rs.getLong(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, Long>> valuesOf(final String stat) {
            return SqlBackend.this.query("loading every value of " + stat, Map.of(), c -> {
                final Map<UUID, Long> out = new HashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT player, value FROM " + SqlBackend.this.stats + " WHERE stat = ?")) {
                    ps.setString(1, stat);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(UUID.fromString(rs.getString(1)), rs.getLong(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, Long>> sumsOf(final String stat, final int fromDay) {
            return SqlBackend.this.query("adding up " + stat + " of every player", Map.of(), c -> {
                final Map<UUID, Long> out = new HashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT player, SUM(value) FROM " + SqlBackend.this.daily
                    + " WHERE stat = ? AND day >= ? GROUP BY player")) {
                    ps.setString(1, stat);
                    ps.setInt(2, fromDay);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(UUID.fromString(rs.getString(1)), rs.getLong(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> set(final UUID player, final String stat, final long value) {
            StatKey.check(stat);
            return SqlBackend.this.write("setting " + stat + " of " + player, c -> {
                try (PreparedStatement daily = c.prepareStatement("DELETE FROM " + SqlBackend.this.daily + " WHERE player = ? AND stat = ?");
                     PreparedStatement total = c.prepareStatement("DELETE FROM " + SqlBackend.this.stats + " WHERE player = ? AND stat = ?")) {
                    daily.setString(1, player.toString());
                    daily.setString(2, stat);
                    daily.executeUpdate();
                    total.setString(1, player.toString());
                    total.setString(2, stat);
                    total.executeUpdate();
                }
                if (value != 0) {
                    try (PreparedStatement insert = c.prepareStatement("INSERT INTO " + SqlBackend.this.stats + " (player, stat, value) VALUES (?, ?, ?)")) {
                        insert.setString(1, player.toString());
                        insert.setString(2, stat);
                        insert.setLong(3, value);
                        insert.executeUpdate();
                    }
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<DailyRecord>> dailyOf(final UUID player) {
            return SqlBackend.this.query("loading the daily values of " + player, List.of(), c -> {
                final List<DailyRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.daily + " WHERE player = ? ORDER BY day, stat")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(readDaily(rs));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> pruneDaily(final int beforeDay) {
            return SqlBackend.this.write("removing old daily values", c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.daily + " WHERE day < ?")) {
                    ps.setInt(1, beforeDay);
                    return (long) ps.executeUpdate();
                }
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting stat values", () -> SqlBackend.this.countOf(SqlBackend.this.stats));
        }
    }

    private final class Sessions implements SessionRepository {

        @Override
        public CompletableFuture<Void> saveAll(final List<SessionRecord> records) {
            final List<SessionRecord> copy = List.copyOf(records);
            return SqlBackend.this.write("saving " + copy.size() + " sessions", c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.sessionUpsert())) {
                    for (final SessionRecord r : copy) {
                        bindSession(ps, r);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<SessionRecord>> ofPlayer(final UUID player, final int page, final int pageSize) {
            return SqlBackend.this.query("reading the sessions of " + player, List.of(), c -> {
                final List<SessionRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.sessions
                    + " WHERE player = ? ORDER BY started DESC, id DESC LIMIT ? OFFSET ?")) {
                    ps.setString(1, player.toString());
                    ps.setInt(2, pageSize);
                    ps.setInt(3, Math.max(0, page - 1) * pageSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            try {
                                out.add(readSession(rs));
                            } catch (final RuntimeException e) {
                                SqlBackend.this.logger.warn("Skipping unreadable session row '" + rs.getString("id") + "': " + e.getMessage());
                            }
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> countOf(final UUID player) {
            return SqlBackend.this.query("counting the sessions of " + player, 0L, c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + SqlBackend.this.sessions + " WHERE player = ?")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                }
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting sessions", () -> SqlBackend.this.countOf(SqlBackend.this.sessions));
        }
    }

    private String settingUpsert() {
        return this.dialect.upsert() + " " + this.settingsTable + " (player, name, value) VALUES (?, ?, ?)";
    }

    private static SettingRecord readSetting(final ResultSet rs) throws SQLException {
        return new SettingRecord(UUID.fromString(rs.getString("player")), rs.getString("name"), rs.getString("value"));
    }

    private final class Settings implements SettingsRepository {

        @Override
        public CompletableFuture<Map<String, String>> of(final UUID player) {
            return SqlBackend.this.query("loading the settings of " + player, Map.of(), c -> {
                final Map<String, String> out = new LinkedHashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT name, value FROM " + SqlBackend.this.settingsTable
                    + " WHERE player = ? ORDER BY name")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(rs.getString(1), rs.getString(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, String>> valuesOf(final String name) {
            return SqlBackend.this.query("loading setting " + name + " of every player", Map.of(), c -> {
                final Map<UUID, String> out = new HashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT player, value FROM " + SqlBackend.this.settingsTable + " WHERE name = ?")) {
                    ps.setString(1, name);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(UUID.fromString(rs.getString(1)), rs.getString(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> set(final SettingRecord setting) {
            return SqlBackend.this.write("saving setting " + setting.name() + " of " + setting.player(), c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.settingUpsert())) {
                    ps.setString(1, setting.player().toString());
                    ps.setString(2, setting.name());
                    ps.setString(3, setting.value());
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting settings", () -> SqlBackend.this.countOf(SqlBackend.this.settingsTable));
        }
    }

    private static MilestoneRecord readMilestone(final ResultSet rs) throws SQLException {
        return new MilestoneRecord(UUID.fromString(rs.getString("player")), rs.getString("milestone"), rs.getLong("reached"));
    }

    private static GoalRecord readGoal(final ResultSet rs) throws SQLException {
        return new GoalRecord(rs.getString("goal"), rs.getLong("reached"));
    }

    private String milestoneInsert() {
        return "INSERT INTO " + this.milestonesTable + " (player, milestone, reached) VALUES (?, ?, ?)";
    }

    private String goalInsert() {
        return "INSERT INTO " + this.goalsTable + " (goal, reached) VALUES (?, ?)";
    }

    private final class Milestones implements MilestoneRepository {

        @Override
        public CompletableFuture<List<MilestoneRecord>> of(final UUID player) {
            return SqlBackend.this.query("loading the milestones of " + player, List.of(), c -> {
                final List<MilestoneRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT player, milestone, reached FROM " + SqlBackend.this.milestonesTable
                    + " WHERE player = ? ORDER BY milestone")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(readMilestone(rs));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Integer> add(final List<MilestoneRecord> records) {
            final List<MilestoneRecord> copy = List.copyOf(records);
            return SqlBackend.this.write("saving " + copy.size() + " milestones", c -> {
                int added = 0;
                // Check, then insert, in one transaction on the one storage thread: nothing else writes in between.
                try (PreparedStatement exists = c.prepareStatement("SELECT 1 FROM " + SqlBackend.this.milestonesTable
                    + " WHERE player = ? AND milestone = ?");
                     PreparedStatement insert = c.prepareStatement(SqlBackend.this.milestoneInsert())) {
                    for (final MilestoneRecord r : copy) {
                        exists.setString(1, r.player().toString());
                        exists.setString(2, r.milestone());
                        try (ResultSet rs = exists.executeQuery()) {
                            if (rs.next()) {
                                continue;
                            }
                        }
                        insert.setString(1, r.player().toString());
                        insert.setString(2, r.milestone());
                        insert.setLong(3, r.reached());
                        insert.executeUpdate();
                        added++;
                    }
                }
                return added;
            });
        }

        @Override
        public CompletableFuture<Integer> remove(final UUID player, final List<String> milestones) {
            final List<String> copy = List.copyOf(milestones);
            return SqlBackend.this.write("removing " + copy.size() + " milestones of " + player, c -> {
                int removed = 0;
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.milestonesTable + " WHERE player = ? AND milestone = ?")) {
                    for (final String milestone : copy) {
                        ps.setString(1, player.toString());
                        ps.setString(2, milestone);
                        removed += ps.executeUpdate();
                    }
                }
                return removed;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting milestones", () -> SqlBackend.this.countOf(SqlBackend.this.milestonesTable));
        }
    }

    private final class Goals implements GoalRepository {

        @Override
        public CompletableFuture<List<GoalRecord>> all() {
            return SqlBackend.this.query("loading the community goals", List.of(), c -> {
                final List<GoalRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT goal, reached FROM " + SqlBackend.this.goalsTable + " ORDER BY goal");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(readGoal(rs));
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Boolean> add(final GoalRecord record) {
            return SqlBackend.this.write("saving community goal " + record.goal(), c -> {
                try (PreparedStatement exists = c.prepareStatement("SELECT 1 FROM " + SqlBackend.this.goalsTable + " WHERE goal = ?")) {
                    exists.setString(1, record.goal());
                    try (ResultSet rs = exists.executeQuery()) {
                        if (rs.next()) {
                            return false;
                        }
                    }
                }
                try (PreparedStatement insert = c.prepareStatement(SqlBackend.this.goalInsert())) {
                    insert.setString(1, record.goal());
                    insert.setLong(2, record.reached());
                    insert.executeUpdate();
                }
                return true;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting community goals", () -> SqlBackend.this.countOf(SqlBackend.this.goalsTable));
        }
    }

    private static VanillaRecord readVanilla(final ResultSet rs) throws SQLException {
        return new VanillaRecord(UUID.fromString(rs.getString("player")), rs.getString("stat"), rs.getLong("value"));
    }

    private String vanillaUpsert() {
        return this.dialect.upsert() + " " + this.vanillaTable + " (player, stat, value) VALUES (?, ?, ?)";
    }

    private final class Vanilla implements VanillaRepository {

        @Override
        public CompletableFuture<Map<String, Long>> of(final UUID player) {
            return SqlBackend.this.query("loading the vanilla readings of " + player, Map.of(), c -> {
                final Map<String, Long> out = new HashMap<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT stat, value FROM " + SqlBackend.this.vanillaTable + " WHERE player = ?")) {
                    ps.setString(1, player.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.put(rs.getString(1), rs.getLong(2));
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> saveAll(final List<VanillaRecord> records) {
            final List<VanillaRecord> copy = List.copyOf(records);
            return SqlBackend.this.write("saving " + copy.size() + " vanilla readings", c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.vanillaUpsert())) {
                    for (final VanillaRecord r : copy) {
                        ps.setString(1, r.player().toString());
                        ps.setString(2, r.stat());
                        ps.setLong(3, r.value());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting vanilla readings", () -> SqlBackend.this.countOf(SqlBackend.this.vanillaTable));
        }
    }

    // ------------------------------------------------------------------ migration access

    private String tableOf(final RecordType<?> type) {
        if (type == RecordType.PLAYERS) {
            return this.players;
        }
        if (type == RecordType.STATS) {
            return this.stats;
        }
        if (type == RecordType.DAILY) {
            return this.daily;
        }
        if (type == RecordType.SESSIONS) {
            return this.sessions;
        }
        if (type == RecordType.SETTINGS) {
            return this.settingsTable;
        }
        if (type == RecordType.MILESTONES) {
            return this.milestonesTable;
        }
        if (type == RecordType.GOALS) {
            return this.goalsTable;
        }
        if (type == RecordType.VANILLA) {
            return this.vanillaTable;
        }
        throw new IllegalArgumentException("Unknown record type " + type);
    }

    /** A total order over the table's primary key, so paging reads every row exactly once. */
    private static String orderOf(final RecordType<?> type) {
        if (type == RecordType.STATS) {
            return "player, stat";
        }
        if (type == RecordType.DAILY) {
            return "player, day, stat";
        }
        if (type == RecordType.SETTINGS) {
            return "player, name";
        }
        if (type == RecordType.MILESTONES) {
            return "player, milestone";
        }
        if (type == RecordType.GOALS) {
            return "goal";
        }
        if (type == RecordType.VANILLA) {
            return "player, stat";
        }
        return "id";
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
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + this.tableOf(type) + " ORDER BY " + orderOf(type)
                + " LIMIT ? OFFSET ?")) {
                ps.setInt(1, limit);
                ps.setInt(2, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        final Object record;
                        if (type == RecordType.PLAYERS) {
                            record = readPlayer(rs);
                        } else if (type == RecordType.STATS) {
                            record = readStat(rs);
                        } else if (type == RecordType.DAILY) {
                            record = readDaily(rs);
                        } else if (type == RecordType.SETTINGS) {
                            record = readSetting(rs);
                        } else if (type == RecordType.MILESTONES) {
                            record = readMilestone(rs);
                        } else if (type == RecordType.GOALS) {
                            record = readGoal(rs);
                        } else if (type == RecordType.VANILLA) {
                            record = readVanilla(rs);
                        } else {
                            record = readSession(rs);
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
        final List<R> copy = List.copyOf(records);
        return this.thread.run("importing " + copy.size() + " " + type, () -> {
            final Connection c = this.importConnection;
            if (c == null) {
                throw new StorageException("no import is running");
            }
            final String sql;
            if (type == RecordType.PLAYERS) {
                sql = this.playerUpsert();
            } else if (type == RecordType.STATS) {
                sql = "INSERT INTO " + this.stats + " (player, stat, value) VALUES (?, ?, ?)";
            } else if (type == RecordType.DAILY) {
                sql = "INSERT INTO " + this.daily + " (player, day, stat, value) VALUES (?, ?, ?, ?)";
            } else if (type == RecordType.SETTINGS) {
                sql = this.settingUpsert();
            } else if (type == RecordType.MILESTONES) {
                sql = this.milestoneInsert();
            } else if (type == RecordType.GOALS) {
                sql = this.goalInsert();
            } else if (type == RecordType.VANILLA) {
                sql = this.vanillaUpsert();
            } else {
                sql = this.sessionUpsert();
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (final R record : copy) {
                    if (record instanceof final PlayerRecord r) {
                        bindPlayer(ps, r);
                    } else if (record instanceof final StatRecord r) {
                        ps.setString(1, r.player().toString());
                        ps.setString(2, r.stat());
                        ps.setLong(3, r.value());
                    } else if (record instanceof final DailyRecord r) {
                        ps.setString(1, r.player().toString());
                        ps.setInt(2, r.day());
                        ps.setString(3, r.stat());
                        ps.setLong(4, r.value());
                    } else if (record instanceof final SessionRecord r) {
                        bindSession(ps, r);
                    } else if (record instanceof final SettingRecord r) {
                        ps.setString(1, r.player().toString());
                        ps.setString(2, r.name());
                        ps.setString(3, r.value());
                    } else if (record instanceof final MilestoneRecord r) {
                        ps.setString(1, r.player().toString());
                        ps.setString(2, r.milestone());
                        ps.setLong(3, r.reached());
                    } else if (record instanceof final GoalRecord r) {
                        ps.setString(1, r.goal());
                        ps.setLong(2, r.reached());
                    } else if (record instanceof final VanillaRecord r) {
                        ps.setString(1, r.player().toString());
                        ps.setString(2, r.stat());
                        ps.setLong(3, r.value());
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
