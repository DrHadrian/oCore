package de.drhadrian.oShops.storage.sql;

import de.drhadrian.oShops.storage.NotificationRecord;
import de.drhadrian.oShops.storage.NotificationRepository;
import de.drhadrian.oShops.storage.PackedShopRecord;
import de.drhadrian.oShops.storage.PackedShopRepository;
import de.drhadrian.oShops.storage.RecordType;
import de.drhadrian.oShops.storage.ShopRecord;
import de.drhadrian.oShops.storage.ShopRepository;
import de.drhadrian.oShops.storage.StorageBackend;
import de.drhadrian.oShops.storage.StorageException;
import de.drhadrian.oShops.storage.StorageSettings;
import de.drhadrian.oShops.storage.StorageThread;
import de.drhadrian.oShops.storage.StorageType;
import de.drhadrian.oShops.storage.TransactionRecord;
import de.drhadrian.oShops.storage.TransactionRepository;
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
    public static final int SCHEMA_VERSION = 3;
    /** The oldest schema a read-only open (the source of a migration) can read as it is: v3 only added an index. */
    private static final int OLDEST_READABLE = 2;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final StorageType type;
    private final SqlDialect dialect;
    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final String prefix;
    private final String shops;
    private final String packed;
    private final String transactions;
    private final String notifications;
    private final String meta;
    private final StorageThread thread;
    private @Nullable ConnectionSource connections;
    /** Open only during a migration import: every operation uses it, inside one transaction. */
    private @Nullable Connection importConnection;
    /** Read-only open of storage that doesn't exist yet: everything reads as empty. */
    private boolean missing;
    private int version;

    private final Shops shopRepository = new Shops();
    private final Packed packedRepository = new Packed();
    private final Transactions transactionRepository = new Transactions();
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
        this.prefix = type == StorageType.SQLITE ? StorageSettings.SQLITE_PREFIX : settings.mysql().tablePrefix();
        this.shops = this.prefix + "shops";
        this.packed = this.prefix + "packed_shops";
        this.transactions = this.prefix + "transactions";
        this.notifications = this.prefix + "notifications";
        this.meta = this.prefix + "meta";
        this.thread = new StorageThread("oShops-Storage-" + type.configName() + (readOnly ? "-read" : ""), logger);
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
    // v0  early test builds: tables without prefix, no "frozen" column (SQLite only)
    // v1  prefixed tables, no "frozen" column
    // v2  "frozen" column, packed_shops table, meta table with the schema version
    // v3  index on the sales log by shop (shop_id, id), for a shop's own history

    private void ensureSchema(final Connection c) throws SQLException, StorageException {
        final int found = this.detectVersion(c);
        if (found > SCHEMA_VERSION) {
            throw new StorageException(this.type.displayName() + " uses schema version " + found + ", but this oShops version only knows "
                + SCHEMA_VERSION + ". Update oShops or restore a backup; nothing was changed.");
        }
        if (this.readOnly) {
            if (found < 0) {
                this.missing = true;
            } else if (found < OLDEST_READABLE) {
                throw new StorageException(this.type.displayName() + " still uses the old schema version " + found
                    + ". Start oShops once with this storage type so it upgrades it, then try again.");
            }
            this.version = SCHEMA_VERSION;
            return;
        }
        if (found == SCHEMA_VERSION) {
            this.createTables(c); // adds tables that might have been dropped by hand
            if (!this.versionStored(c)) {
                this.writeVersion(c); // databases from before versioning get their version stamp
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
        this.logger.info(this.type.displayName() + " schema version " + found + " is older than " + SCHEMA_VERSION + ", upgrading.");
        this.backupNow(c, "schema-v" + found);
        final boolean transactional = this.dialect.transactionalSchemaChanges();
        if (transactional) {
            c.setAutoCommit(false);
        }
        try {
            if (found == 0) {
                this.migrateUnprefixedTables(c);
            }
            this.createTables(c);
            if (!this.columnExists(c, this.shops, "frozen")) {
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE " + this.shops + " ADD COLUMN frozen INTEGER NOT NULL DEFAULT 0");
                }
            }
            // v3: MySQL creates indexes inside CREATE TABLE, so an existing sales log gets it here (SQLite above).
            if (!this.indexExists(c, this.transactions, "idx_tx_shop")) {
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE INDEX idx_tx_shop ON " + this.transactions + " (shop_id, id)");
                }
            }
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

    /** -1 = nothing there yet, otherwise the schema version (see the list above). */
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
        if (this.tableExists(c, this.shops)) {
            return this.columnExists(c, this.shops, "frozen") ? 2 : 1;
        }
        if (this.type == StorageType.SQLITE && !this.prefix.isEmpty() && this.tableExists(c, "shops")) {
            return 0;
        }
        return -1;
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

    private void migrateUnprefixedTables(final Connection c) throws SQLException {
        for (final String table : List.of("shops", "transactions", "notifications")) {
            if (this.tableExists(c, table) && !this.tableExists(c, this.prefix + table)) {
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE " + table + " RENAME TO " + this.prefix + table);
                }
                this.logger.info("Renamed table " + table + " to " + this.prefix + table + ".");
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute("DROP INDEX IF EXISTS idx_tx_owner");
            st.execute("DROP INDEX IF EXISTS idx_tx_buyer");
            st.execute("DROP INDEX IF EXISTS idx_notify_player");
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

    /** True if {@code table} has an index whose name ends with {@code suffix} (SQLite names carry the table prefix). */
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

    /** Creates every table that doesn't exist yet (all statements are idempotent). */
    private void createTables(final Connection c) throws SQLException {
        final SqlDialect d = this.dialect;
        final String uuid = d.uuidType();
        final String name = d.nameType();
        final String blob = d.blobType();
        final List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE IF NOT EXISTS " + this.shops + " ("
            + "id " + uuid + " PRIMARY KEY, owner " + uuid + " NOT NULL, owner_name " + name + " NOT NULL, type " + name + " NOT NULL, "
            + "world " + uuid + " NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, "
            + "ext_x INTEGER, ext_y INTEGER, ext_z INTEGER, item " + blob + ", amount INTEGER NOT NULL DEFAULT 0, "
            + "currency " + blob + ", price INTEGER NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, frozen INTEGER NOT NULL DEFAULT 0"
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.packed + " ("
            + "id " + uuid + " PRIMARY KEY, owner " + uuid + " NOT NULL, owner_name " + name + " NOT NULL, type " + name + " NOT NULL, "
            + "item " + blob + ", amount INTEGER NOT NULL DEFAULT 0, currency " + blob + ", price INTEGER NOT NULL DEFAULT 0, "
            + "created_at BIGINT NOT NULL, frozen INTEGER NOT NULL DEFAULT 0, contents " + blob + " NOT NULL, "
            + "packed_at BIGINT NOT NULL, packed_by " + name + " NOT NULL"
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.transactions + " ("
            + "id " + d.autoIdColumn() + ", shop_id " + uuid + " NOT NULL, time BIGINT NOT NULL, "
            + "buyer " + uuid + " NOT NULL, buyer_name " + name + " NOT NULL, owner " + uuid + " NOT NULL, "
            + "item " + blob + " NOT NULL, item_amount INTEGER NOT NULL, currency " + blob + " NOT NULL, "
            + "price_total INTEGER NOT NULL, trades INTEGER NOT NULL, world " + uuid + " NOT NULL, "
            + "x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL"
            + d.inlineIndex("idx_tx_owner", "owner, id") + d.inlineIndex("idx_tx_buyer", "buyer, id")
            + d.inlineIndex("idx_tx_shop", "shop_id, id")
            + ")" + d.tableOptions());
        statements.add("CREATE TABLE IF NOT EXISTS " + this.notifications + " ("
            + "id " + d.autoIdColumn() + ", player " + uuid + " NOT NULL, message TEXT NOT NULL, created_at BIGINT NOT NULL"
            + d.inlineIndex("idx_notify_player", "player")
            + ")" + d.tableOptions());
        statements.addAll(d.separateIndex(this.prefix + "idx_tx_owner", this.transactions, "owner, id"));
        statements.addAll(d.separateIndex(this.prefix + "idx_tx_buyer", this.transactions, "buyer, id"));
        statements.addAll(d.separateIndex(this.prefix + "idx_tx_shop", this.transactions, "shop_id, id"));
        statements.addAll(d.separateIndex(this.prefix + "idx_notify_player", this.notifications, "player"));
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
            final File target = new File(folder, "shops-" + reason + "-" + stamp + ".db");
            try (Statement st = c.createStatement()) {
                st.execute("VACUUM INTO '" + target.getAbsolutePath().replace("'", "''") + "'");
            }
            this.logger.info("Backed up SQLite to " + target.getPath() + ".");
            return target.getPath();
        }
        final String suffix = "_bak_" + stamp;
        final List<String> copied = new ArrayList<>();
        for (final String table : List.of(this.shops, this.packed, this.transactions, this.notifications)) {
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

    private static @Nullable Integer nullableInt(final ResultSet rs, final String column) throws SQLException {
        final Object value = rs.getObject(column);
        return value instanceof Number number ? number.intValue() : null;
    }

    private static void setNullableInt(final PreparedStatement ps, final int index, final @Nullable Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static void setNullableBytes(final PreparedStatement ps, final int index, final byte @Nullable [] value) throws SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.BLOB);
        } else {
            ps.setBytes(index, value);
        }
    }

    // ------------------------------------------------------------------ row mapping

    private static ShopRecord readShop(final ResultSet rs) throws SQLException {
        return new ShopRecord(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("owner")), rs.getString("owner_name"),
            rs.getString("type"), UUID.fromString(rs.getString("world")), rs.getInt("x"), rs.getInt("y"), rs.getInt("z"),
            nullableInt(rs, "ext_x"), nullableInt(rs, "ext_y"), nullableInt(rs, "ext_z"), rs.getBytes("item"), rs.getInt("amount"),
            rs.getBytes("currency"), rs.getInt("price"), rs.getLong("created_at"), rs.getInt("frozen") != 0);
    }

    private void writeShop(final Connection c, final ShopRecord r) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(this.dialect.upsert() + " " + this.shops
            + " (id, owner, owner_name, type, world, x, y, z, ext_x, ext_y, ext_z, item, amount, currency, price, created_at, frozen)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            this.bindShop(ps, r);
            ps.executeUpdate();
        }
    }

    private void bindShop(final PreparedStatement ps, final ShopRecord r) throws SQLException {
        ps.setString(1, r.id().toString());
        ps.setString(2, r.owner().toString());
        ps.setString(3, r.ownerName());
        ps.setString(4, r.type());
        ps.setString(5, r.world().toString());
        ps.setInt(6, r.x());
        ps.setInt(7, r.y());
        ps.setInt(8, r.z());
        setNullableInt(ps, 9, r.extX());
        setNullableInt(ps, 10, r.extY());
        setNullableInt(ps, 11, r.extZ());
        setNullableBytes(ps, 12, r.item());
        ps.setInt(13, r.amount());
        setNullableBytes(ps, 14, r.currency());
        ps.setInt(15, r.price());
        ps.setLong(16, r.createdAt());
        ps.setInt(17, r.frozen() ? 1 : 0);
    }

    private static PackedShopRecord readPacked(final ResultSet rs) throws SQLException {
        return new PackedShopRecord(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("owner")), rs.getString("owner_name"),
            rs.getString("type"), rs.getBytes("item"), rs.getInt("amount"), rs.getBytes("currency"), rs.getInt("price"),
            rs.getLong("created_at"), rs.getInt("frozen") != 0, rs.getBytes("contents"), rs.getLong("packed_at"), rs.getString("packed_by"));
    }

    private String packedInsert() {
        return this.dialect.upsert() + " " + this.packed
            + " (id, owner, owner_name, type, item, amount, currency, price, created_at, frozen, contents, packed_at, packed_by)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    private static void bindPacked(final PreparedStatement ps, final PackedShopRecord r) throws SQLException {
        ps.setString(1, r.id().toString());
        ps.setString(2, r.owner().toString());
        ps.setString(3, r.ownerName());
        ps.setString(4, r.type());
        setNullableBytes(ps, 5, r.item());
        ps.setInt(6, r.amount());
        setNullableBytes(ps, 7, r.currency());
        ps.setInt(8, r.price());
        ps.setLong(9, r.createdAt());
        ps.setInt(10, r.frozen() ? 1 : 0);
        ps.setBytes(11, r.contents());
        ps.setLong(12, r.packedAt());
        ps.setString(13, r.packedBy());
    }

    private static TransactionRecord readTransaction(final ResultSet rs) throws SQLException {
        return new TransactionRecord(rs.getLong("id"), UUID.fromString(rs.getString("shop_id")), rs.getLong("time"),
            UUID.fromString(rs.getString("buyer")), rs.getString("buyer_name"), UUID.fromString(rs.getString("owner")),
            rs.getBytes("item"), rs.getInt("item_amount"), rs.getBytes("currency"), rs.getInt("price_total"), rs.getInt("trades"),
            UUID.fromString(rs.getString("world")), rs.getInt("x"), rs.getInt("y"), rs.getInt("z"));
    }

    private String transactionInsert(final boolean withId) {
        return "INSERT INTO " + this.transactions + " (" + (withId ? "id, " : "")
            + "shop_id, time, buyer, buyer_name, owner, item, item_amount, currency, price_total, trades, world, x, y, z)"
            + " VALUES (" + (withId ? "?, " : "") + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    private static void bindTransaction(final PreparedStatement ps, final TransactionRecord r, final boolean withId) throws SQLException {
        int i = 1;
        if (withId) {
            ps.setLong(i++, r.id());
        }
        ps.setString(i++, r.shopId().toString());
        ps.setLong(i++, r.time());
        ps.setString(i++, r.buyer().toString());
        ps.setString(i++, r.buyerName());
        ps.setString(i++, r.owner().toString());
        ps.setBytes(i++, r.item());
        ps.setInt(i++, r.itemAmount());
        ps.setBytes(i++, r.currency());
        ps.setInt(i++, r.priceTotal());
        ps.setInt(i++, r.trades());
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
    public ShopRepository shops() {
        return this.shopRepository;
    }

    @Override
    public PackedShopRepository packedShops() {
        return this.packedRepository;
    }

    @Override
    public TransactionRepository transactions() {
        return this.transactionRepository;
    }

    @Override
    public NotificationRepository notifications() {
        return this.notificationRepository;
    }

    private final class Shops implements ShopRepository {

        @Override
        public CompletableFuture<List<ShopRecord>> findAll() {
            return SqlBackend.this.query("loading shops", List.of(), c -> {
                final List<ShopRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.shops); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try {
                            out.add(readShop(rs));
                        } catch (final RuntimeException e) {
                            // One broken row must not stop every other shop from loading.
                            SqlBackend.this.logger.warn("Skipping unreadable shop row '" + rs.getString("id") + "': " + e.getMessage());
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> save(final ShopRecord shop) {
            return SqlBackend.this.write("saving shop " + shop.id(), c -> {
                SqlBackend.this.writeShop(c, shop);
                return null;
            });
        }

        @Override
        public CompletableFuture<Void> delete(final UUID shopId) {
            return SqlBackend.this.write("deleting shop " + shopId, c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.shops + " WHERE id = ?")) {
                    ps.setString(1, shopId.toString());
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting shops", () -> SqlBackend.this.countOf(SqlBackend.this.shops));
        }

        @Override
        public CompletableFuture<Void> pack(final PackedShopRecord record) {
            return SqlBackend.this.thread.run("packing shop " + record.id(), () -> {
                SqlBackend.this.checkWritable();
                SqlBackend.this.inTransaction(c -> {
                    try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.packedInsert())) {
                        bindPacked(ps, record);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.shops + " WHERE id = ?")) {
                        ps.setString(1, record.id().toString());
                        ps.executeUpdate();
                    }
                    return null;
                });
            });
        }

        @Override
        public CompletableFuture<Void> unpack(final ShopRecord placed) {
            return SqlBackend.this.thread.run("placing packed shop " + placed.id(), () -> {
                SqlBackend.this.checkWritable();
                SqlBackend.this.inTransaction(c -> {
                    SqlBackend.this.writeShop(c, placed);
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.packed + " WHERE id = ?")) {
                        ps.setString(1, placed.id().toString());
                        ps.executeUpdate();
                    }
                    return null;
                });
            });
        }
    }

    private final class Packed implements PackedShopRepository {

        @Override
        public CompletableFuture<List<PackedShopRecord>> findAll() {
            return SqlBackend.this.query("loading packed shops", List.of(), c -> {
                final List<PackedShopRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.packed); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try {
                            out.add(readPacked(rs));
                        } catch (final RuntimeException e) {
                            SqlBackend.this.logger.warn("Skipping unreadable packed shop row '" + rs.getString("id") + "': " + e.getMessage());
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> delete(final UUID packedId) {
            return SqlBackend.this.write("deleting packed shop " + packedId, c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.packed + " WHERE id = ?")) {
                    ps.setString(1, packedId.toString());
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting packed shops", () -> SqlBackend.this.countOf(SqlBackend.this.packed));
        }
    }

    private final class Transactions implements TransactionRepository {

        @Override
        public CompletableFuture<Void> add(final TransactionRecord transaction) {
            return SqlBackend.this.write("logging a purchase", c -> {
                try (PreparedStatement ps = c.prepareStatement(SqlBackend.this.transactionInsert(false))) {
                    bindTransaction(ps, transaction, false);
                    ps.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> salesOf(final UUID owner, final int page, final int pageSize) {
            return this.page("owner", owner, page, pageSize);
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> purchasesOf(final UUID buyer, final int page, final int pageSize) {
            return this.page("buyer", buyer, page, pageSize);
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> salesOfShop(final UUID shopId, final int page, final int pageSize) {
            return this.page("shop_id", shopId, page, pageSize);
        }

        @Override
        public CompletableFuture<Long> deleteOlderThan(final long cutoff) {
            return SqlBackend.this.thread.supply("deleting old sales", () -> {
                SqlBackend.this.checkWritable();
                return SqlBackend.this.missing ? 0L : SqlBackend.this.withConnection(c -> {
                // In batches by id, so a big log never holds a long lock.
                long total = 0;
                while (true) {
                    final List<Long> ids = new ArrayList<>();
                    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + SqlBackend.this.transactions
                        + " WHERE time < ? ORDER BY id LIMIT 1000")) {
                        ps.setLong(1, cutoff);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                ids.add(rs.getLong(1));
                            }
                        }
                    }
                    if (ids.isEmpty()) {
                        return total;
                    }
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SqlBackend.this.transactions
                        + " WHERE id >= ? AND id <= ? AND time < ?")) {
                        ps.setLong(1, ids.getFirst());
                        ps.setLong(2, ids.getLast());
                        ps.setLong(3, cutoff);
                        total += ps.executeUpdate();
                    }
                }
                });
            });
        }

        private CompletableFuture<List<TransactionRecord>> page(final String column, final UUID player, final int page, final int pageSize) {
            return SqlBackend.this.query("reading the sales log", List.of(), c -> {
                final List<TransactionRecord> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + SqlBackend.this.transactions
                    + " WHERE " + column + " = ? ORDER BY id DESC LIMIT ? OFFSET ?")) {
                    ps.setString(1, player.toString());
                    ps.setInt(2, pageSize);
                    ps.setInt(3, Math.max(0, page - 1) * pageSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            try {
                                out.add(readTransaction(rs));
                            } catch (final RuntimeException e) {
                                SqlBackend.this.logger.warn("Skipping unreadable sales log row " + rs.getLong("id") + ": " + e.getMessage());
                            }
                        }
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return SqlBackend.this.thread.supply("counting the sales log", () -> SqlBackend.this.countOf(SqlBackend.this.transactions));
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
        if (type == RecordType.SHOPS) {
            return this.shops;
        }
        if (type == RecordType.PACKED_SHOPS) {
            return this.packed;
        }
        if (type == RecordType.TRANSACTIONS) {
            return this.transactions;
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
                        if (type == RecordType.SHOPS) {
                            record = readShop(rs);
                        } else if (type == RecordType.PACKED_SHOPS) {
                            record = readPacked(rs);
                        } else if (type == RecordType.TRANSACTIONS) {
                            record = readTransaction(rs);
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
                for (final String table : List.of(this.shops, this.packed, this.transactions, this.notifications)) {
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
            if (type == RecordType.SHOPS) {
                sql = this.dialect.upsert() + " " + this.shops
                    + " (id, owner, owner_name, type, world, x, y, z, ext_x, ext_y, ext_z, item, amount, currency, price, created_at, frozen)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            } else if (type == RecordType.PACKED_SHOPS) {
                sql = this.packedInsert();
            } else if (type == RecordType.TRANSACTIONS) {
                sql = this.transactionInsert(true);
            } else {
                sql = "INSERT INTO " + this.notifications + " (id, player, message, created_at) VALUES (?, ?, ?, ?)";
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (final R record : records) {
                    if (record instanceof ShopRecord r) {
                        this.bindShop(ps, r);
                    } else if (record instanceof PackedShopRecord r) {
                        bindPacked(ps, r);
                    } else if (record instanceof TransactionRecord r) {
                        bindTransaction(ps, r, true);
                    } else if (record instanceof NotificationRecord r) {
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
