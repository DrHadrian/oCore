package de.drhadrian.oShops.storage.yaml;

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
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Human-readable files in {@code plugins/oShops/data/}: {@code shops.yml}, {@code packed.yml},
 * {@code notifications.yml}, the sales log split by month ({@code transactions/2026-10.yml}) and
 * {@code meta.yml} with the format version and the next log ids.
 *
 * <p>Everything is kept in memory; each change rewrites only the affected file, atomically (temp
 * file, then move). Each file's YAML document is the source of truth, so entries this version can't
 * read are kept as they are instead of being lost on the next save.
 */
public final class YamlBackend implements StorageBackend {

    public static final int FORMAT_VERSION = 1;

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final File folder;
    private final StorageThread thread;

    private State state = new State();
    /** The state before {@link #beginImport}, restored on rollback. */
    private @Nullable State beforeImport;
    private boolean missing;

    /** All data plus the documents it was read from. */
    private static final class State {
        final TreeMap<String, ShopRecord> shops = new TreeMap<>();
        final TreeMap<String, PackedShopRecord> packed = new TreeMap<>();
        final TreeMap<Long, TransactionRecord> transactions = new TreeMap<>();
        final TreeMap<Long, NotificationRecord> notifications = new TreeMap<>();
        YamlConfiguration shopsDoc = newDoc();
        YamlConfiguration packedDoc = newDoc();
        YamlConfiguration notificationsDoc = newDoc();
        final Map<String, YamlConfiguration> months = new TreeMap<>();
        long nextTransactionId = 1;
        long nextNotificationId = 1;
    }

    private final Shops shopRepository = new Shops();
    private final Packed packedRepository = new Packed();
    private final Transactions transactionRepository = new Transactions();
    private final Notifications notificationRepository = new Notifications();

    public YamlBackend(final StorageSettings settings, final Logger logger, final boolean readOnly) {
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        this.folder = settings.yamlFolder();
        this.thread = new StorageThread("oShops-Storage-yaml" + (readOnly ? "-read" : ""), logger);
    }

    private static YamlConfiguration newDoc() {
        final YamlConfiguration doc = new YamlConfiguration();
        doc.options().width(100_000); // keep long item data on one line
        return doc;
    }

    @Override
    public StorageType type() {
        return StorageType.YAML;
    }

    @Override
    public int formatVersion() {
        return FORMAT_VERSION;
    }

    // ------------------------------------------------------------------ files

    private File file(final String name) {
        return new File(this.folder, name);
    }

    private File monthFile(final String month) {
        return new File(this.folder, "transactions/" + month + ".yml");
    }

    private YamlConfiguration readDoc(final File file) throws StorageException {
        final YamlConfiguration doc = newDoc();
        if (!file.isFile()) {
            return doc;
        }
        try {
            doc.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        } catch (final IOException | InvalidConfigurationException e) {
            // Never continue with an empty document: the next save would wipe the file.
            throw new StorageException("data/" + this.relative(file) + " can't be read (" + StorageException.reason(e)
                + "). Fix or restore the file, then reload.", e);
        }
        return doc;
    }

    private String relative(final File file) {
        return this.folder.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/');
    }

    private void writeDoc(final File file, final YamlConfiguration doc) throws IOException {
        final Path target = file.toPath();
        Files.createDirectories(target.getParent());
        final Path temp = Files.createTempFile(target.getParent(), file.getName(), ".tmp");
        try {
            Files.writeString(temp, doc.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void writeMeta() throws IOException {
        final YamlConfiguration meta = newDoc();
        meta.options().setHeader(List.of("oShops YAML storage. Don't edit while the server is running."));
        meta.set("format-version", FORMAT_VERSION);
        meta.set("next-transaction-id", this.state.nextTransactionId);
        meta.set("next-notification-id", this.state.nextNotificationId);
        this.writeDoc(this.file("meta.yml"), meta);
    }

    // ------------------------------------------------------------------ opening

    @Override
    public CompletableFuture<Void> open() {
        return this.thread.run("opening YAML", () -> {
            if (!this.folder.isDirectory()) {
                if (this.readOnly) {
                    this.missing = true;
                    return;
                }
                Files.createDirectories(this.folder.toPath());
            }
            final State loaded = new State();
            final YamlConfiguration meta = this.readDoc(this.file("meta.yml"));
            final int version = meta.getInt("format-version", FORMAT_VERSION);
            if (version > FORMAT_VERSION) {
                throw new StorageException("data/meta.yml says format version " + version + ", but this oShops version only knows "
                    + FORMAT_VERSION + ". Update oShops or restore a backup; nothing was changed.");
            }
            loaded.shopsDoc = this.readDoc(this.file("shops.yml"));
            loaded.packedDoc = this.readDoc(this.file("packed.yml"));
            loaded.notificationsDoc = this.readDoc(this.file("notifications.yml"));
            final File txFolder = this.file("transactions");
            if (txFolder.isDirectory()) {
                try (Stream<Path> files = Files.list(txFolder.toPath())) {
                    for (final Path path : files.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}\\.yml")).sorted().toList()) {
                        final String month = path.getFileName().toString().substring(0, 7);
                        loaded.months.put(month, this.readDoc(path.toFile()));
                    }
                }
            }
            this.parse(loaded, "shops.yml", loaded.shopsDoc, (id, s) -> loaded.shops.put(id, readShop(id, s)));
            this.parse(loaded, "packed.yml", loaded.packedDoc, (id, s) -> loaded.packed.put(id, readPacked(id, s)));
            this.parse(loaded, "notifications.yml", loaded.notificationsDoc, (id, s) -> {
                final NotificationRecord r = readNotification(id, s);
                loaded.notifications.put(r.id(), r);
            });
            for (final Map.Entry<String, YamlConfiguration> month : loaded.months.entrySet()) {
                this.parse(loaded, "transactions/" + month.getKey() + ".yml", month.getValue(), (id, s) -> {
                    final TransactionRecord r = readTransaction(id, s);
                    loaded.transactions.put(r.id(), r);
                });
            }
            final long maxTx = loaded.transactions.isEmpty() ? 0 : loaded.transactions.lastKey();
            final long maxNote = loaded.notifications.isEmpty() ? 0 : loaded.notifications.lastKey();
            loaded.nextTransactionId = Math.max(meta.getLong("next-transaction-id", 1), maxTx + 1);
            loaded.nextNotificationId = Math.max(meta.getLong("next-notification-id", 1), maxNote + 1);
            this.state = loaded;
            if (!this.readOnly && !this.file("meta.yml").isFile()) {
                this.writeMeta();
                this.logger.info("Created new YAML storage in " + this.folder.getPath() + " (format version " + FORMAT_VERSION + ").");
            }
        });
    }

    @FunctionalInterface
    private interface EntryReader {
        void read(String id, ConfigurationSection section);
    }

    /** Reads every entry; one broken entry is skipped (and kept in the file), the rest still loads. */
    private void parse(final State into, final String fileName, final YamlConfiguration doc, final EntryReader reader) {
        for (final String id : doc.getKeys(false)) {
            final ConfigurationSection section = doc.getConfigurationSection(id);
            try {
                if (section == null) {
                    throw new IllegalArgumentException("not a section");
                }
                reader.read(id, section);
            } catch (final RuntimeException e) {
                this.logger.warn("Skipping unreadable entry '" + id + "' in data/" + fileName + ": " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ entry mapping

    private static String req(final ConfigurationSection s, final String key) {
        final String value = s.getString(key);
        if (value == null) {
            throw new IllegalArgumentException("missing " + key);
        }
        return value;
    }

    private static int reqInt(final ConfigurationSection s, final String key) {
        if (!s.isInt(key)) {
            throw new IllegalArgumentException("missing or invalid " + key);
        }
        return s.getInt(key);
    }

    private static long reqLong(final ConfigurationSection s, final String key) {
        if (!(s.get(key) instanceof Number)) {
            throw new IllegalArgumentException("missing or invalid " + key);
        }
        return s.getLong(key);
    }

    private static byte @Nullable [] bytes(final ConfigurationSection s, final String key) {
        final String value = s.getString(key);
        return value == null ? null : Base64.getDecoder().decode(value);
    }

    private static void putBytes(final ConfigurationSection s, final String key, final byte @Nullable [] value) {
        if (value != null) {
            s.set(key, Base64.getEncoder().encodeToString(value));
        }
    }

    private static ShopRecord readShop(final String id, final ConfigurationSection s) {
        final ConfigurationSection ext = s.getConfigurationSection("extension");
        return new ShopRecord(UUID.fromString(id), UUID.fromString(req(s, "owner")), req(s, "owner-name"), req(s, "type"),
            UUID.fromString(req(s, "world")), reqInt(s, "x"), reqInt(s, "y"), reqInt(s, "z"),
            ext == null ? null : reqInt(ext, "x"), ext == null ? null : reqInt(ext, "y"), ext == null ? null : reqInt(ext, "z"),
            bytes(s, "item"), reqInt(s, "amount"), bytes(s, "currency"), reqInt(s, "price"), reqLong(s, "created-at"),
            s.getBoolean("frozen", false));
    }

    private static void writeShop(final YamlConfiguration doc, final ShopRecord r) {
        final String id = r.id().toString();
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("owner", r.owner().toString());
        s.set("owner-name", r.ownerName());
        s.set("type", r.type());
        s.set("world", r.world().toString());
        s.set("x", r.x());
        s.set("y", r.y());
        s.set("z", r.z());
        if (r.extX() != null && r.extY() != null && r.extZ() != null) {
            final ConfigurationSection ext = s.createSection("extension");
            ext.set("x", r.extX());
            ext.set("y", r.extY());
            ext.set("z", r.extZ());
        }
        putBytes(s, "item", r.item());
        s.set("amount", r.amount());
        putBytes(s, "currency", r.currency());
        s.set("price", r.price());
        s.set("created-at", r.createdAt());
        s.set("frozen", r.frozen());
    }

    private static PackedShopRecord readPacked(final String id, final ConfigurationSection s) {
        final byte[] contents = bytes(s, "contents");
        if (contents == null) {
            throw new IllegalArgumentException("missing contents");
        }
        return new PackedShopRecord(UUID.fromString(id), UUID.fromString(req(s, "owner")), req(s, "owner-name"), req(s, "type"),
            bytes(s, "item"), reqInt(s, "amount"), bytes(s, "currency"), reqInt(s, "price"), reqLong(s, "created-at"),
            s.getBoolean("frozen", false), contents, reqLong(s, "packed-at"), req(s, "packed-by"));
    }

    private static void writePacked(final YamlConfiguration doc, final PackedShopRecord r) {
        final String id = r.id().toString();
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("owner", r.owner().toString());
        s.set("owner-name", r.ownerName());
        s.set("type", r.type());
        putBytes(s, "item", r.item());
        s.set("amount", r.amount());
        putBytes(s, "currency", r.currency());
        s.set("price", r.price());
        s.set("created-at", r.createdAt());
        s.set("frozen", r.frozen());
        putBytes(s, "contents", r.contents());
        s.set("packed-at", r.packedAt());
        s.set("packed-by", r.packedBy());
    }

    private static TransactionRecord readTransaction(final String id, final ConfigurationSection s) {
        final byte[] item = bytes(s, "item");
        final byte[] currency = bytes(s, "currency");
        if (item == null || currency == null) {
            throw new IllegalArgumentException("missing item or currency");
        }
        return new TransactionRecord(Long.parseLong(id), UUID.fromString(req(s, "shop")), reqLong(s, "time"),
            UUID.fromString(req(s, "buyer")), req(s, "buyer-name"), UUID.fromString(req(s, "owner")), item, reqInt(s, "item-amount"),
            currency, reqInt(s, "price-total"), reqInt(s, "trades"), UUID.fromString(req(s, "world")), reqInt(s, "x"), reqInt(s, "y"),
            reqInt(s, "z"));
    }

    private static void writeTransaction(final YamlConfiguration doc, final TransactionRecord r) {
        final String id = Long.toString(r.id());
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("shop", r.shopId().toString());
        s.set("time", r.time());
        s.set("buyer", r.buyer().toString());
        s.set("buyer-name", r.buyerName());
        s.set("owner", r.owner().toString());
        putBytes(s, "item", r.item());
        s.set("item-amount", r.itemAmount());
        putBytes(s, "currency", r.currency());
        s.set("price-total", r.priceTotal());
        s.set("trades", r.trades());
        s.set("world", r.world().toString());
        s.set("x", r.x());
        s.set("y", r.y());
        s.set("z", r.z());
    }

    private static NotificationRecord readNotification(final String id, final ConfigurationSection s) {
        return new NotificationRecord(Long.parseLong(id), UUID.fromString(req(s, "player")), req(s, "message"), reqLong(s, "created-at"));
    }

    private static void writeNotification(final YamlConfiguration doc, final NotificationRecord r) {
        final String id = Long.toString(r.id());
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("player", r.player().toString());
        s.set("message", r.message());
        s.set("created-at", r.createdAt());
    }

    private static String monthOf(final TransactionRecord r) {
        return MONTH.format(Instant.ofEpochMilli(r.time()));
    }

    // ------------------------------------------------------------------ plumbing

    @FunctionalInterface
    private interface Change {
        void apply() throws Exception;
    }

    private CompletableFuture<Void> write(final String what, final Change change) {
        return this.thread.run(what, () -> {
            if (this.readOnly) {
                throw new StorageException("YAML was opened read-only");
            }
            change.apply();
        });
    }

    /** Writes immediately, unless an import is running (then everything is written on commit). */
    private void save(final File file, final YamlConfiguration doc) throws IOException {
        if (this.beforeImport == null) {
            this.writeDoc(file, doc);
        }
    }

    private void saveMeta() throws IOException {
        if (this.beforeImport == null) {
            this.writeMeta();
        }
    }

    @Override
    public CompletableFuture<Duration> ping() {
        return this.thread.supply("checking YAML", () -> {
            final long start = System.nanoTime();
            if (!this.missing && !Files.isWritable(this.folder.toPath()) && !this.readOnly) {
                throw new StorageException("data folder " + this.folder.getPath() + " is not writable");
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
            return YamlBackend.this.thread.supply("loading shops", () -> List.copyOf(YamlBackend.this.state.shops.values()));
        }

        @Override
        public CompletableFuture<Void> save(final ShopRecord shop) {
            return YamlBackend.this.write("saving shop " + shop.id(), () -> {
                final State s = YamlBackend.this.state;
                s.shops.put(shop.id().toString(), shop);
                writeShop(s.shopsDoc, shop);
                YamlBackend.this.save(YamlBackend.this.file("shops.yml"), s.shopsDoc);
            });
        }

        @Override
        public CompletableFuture<Void> delete(final UUID shopId) {
            return YamlBackend.this.write("deleting shop " + shopId, () -> {
                final State s = YamlBackend.this.state;
                s.shops.remove(shopId.toString());
                s.shopsDoc.set(shopId.toString(), null);
                YamlBackend.this.save(YamlBackend.this.file("shops.yml"), s.shopsDoc);
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.SHOPS);
        }

        /** Packed file first: a crash in between leaves the shop in both files, and loading keeps the placed one. */
        @Override
        public CompletableFuture<Void> pack(final PackedShopRecord packed) {
            return YamlBackend.this.write("packing shop " + packed.id(), () -> {
                final State s = YamlBackend.this.state;
                s.packed.put(packed.id().toString(), packed);
                writePacked(s.packedDoc, packed);
                YamlBackend.this.save(YamlBackend.this.file("packed.yml"), s.packedDoc);
                s.shops.remove(packed.id().toString());
                s.shopsDoc.set(packed.id().toString(), null);
                YamlBackend.this.save(YamlBackend.this.file("shops.yml"), s.shopsDoc);
            });
        }

        /** Shop file first, for the same reason as {@link #pack}. */
        @Override
        public CompletableFuture<Void> unpack(final ShopRecord placed) {
            return YamlBackend.this.write("placing packed shop " + placed.id(), () -> {
                final State s = YamlBackend.this.state;
                s.shops.put(placed.id().toString(), placed);
                writeShop(s.shopsDoc, placed);
                YamlBackend.this.save(YamlBackend.this.file("shops.yml"), s.shopsDoc);
                s.packed.remove(placed.id().toString());
                s.packedDoc.set(placed.id().toString(), null);
                YamlBackend.this.save(YamlBackend.this.file("packed.yml"), s.packedDoc);
            });
        }
    }

    private final class Packed implements PackedShopRepository {

        @Override
        public CompletableFuture<List<PackedShopRecord>> findAll() {
            return YamlBackend.this.thread.supply("loading packed shops", () -> List.copyOf(YamlBackend.this.state.packed.values()));
        }

        @Override
        public CompletableFuture<Void> delete(final UUID packedId) {
            return YamlBackend.this.write("deleting packed shop " + packedId, () -> {
                final State s = YamlBackend.this.state;
                s.packed.remove(packedId.toString());
                s.packedDoc.set(packedId.toString(), null);
                YamlBackend.this.save(YamlBackend.this.file("packed.yml"), s.packedDoc);
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.PACKED_SHOPS);
        }
    }

    private final class Transactions implements TransactionRepository {

        @Override
        public CompletableFuture<Void> add(final TransactionRecord transaction) {
            return YamlBackend.this.write("logging a purchase", () -> {
                final State s = YamlBackend.this.state;
                final TransactionRecord record = transaction.withId(s.nextTransactionId++);
                YamlBackend.this.putTransaction(record);
                YamlBackend.this.saveMeta();
            });
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> salesOf(final UUID owner, final int page, final int pageSize) {
            return this.page(r -> r.owner().equals(owner), page, pageSize);
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> purchasesOf(final UUID buyer, final int page, final int pageSize) {
            return this.page(r -> r.buyer().equals(buyer), page, pageSize);
        }

        @Override
        public CompletableFuture<List<TransactionRecord>> salesOfShop(final UUID shopId, final int page, final int pageSize) {
            return this.page(r -> r.shopId().equals(shopId), page, pageSize);
        }

        @Override
        public CompletableFuture<Long> deleteOlderThan(final long cutoff) {
            final CompletableFuture<Long> deleted = new CompletableFuture<>();
            YamlBackend.this.write("deleting old sales", () -> {
                final State s = YamlBackend.this.state;
                final List<TransactionRecord> old = s.transactions.values().stream().filter(r -> r.time() < cutoff).toList();
                final java.util.Set<String> touched = new java.util.TreeSet<>();
                for (final TransactionRecord r : old) {
                    s.transactions.remove(r.id());
                    final String month = monthOf(r);
                    final YamlConfiguration doc = s.months.get(month);
                    if (doc != null) {
                        doc.set(Long.toString(r.id()), null);
                        touched.add(month);
                    }
                }
                for (final String month : touched) {
                    final YamlConfiguration doc = s.months.get(month);
                    if (doc.getKeys(false).isEmpty()) {
                        s.months.remove(month);
                        if (YamlBackend.this.beforeImport == null) {
                            Files.deleteIfExists(YamlBackend.this.monthFile(month).toPath());
                        }
                    } else {
                        YamlBackend.this.save(YamlBackend.this.monthFile(month), doc);
                    }
                }
                deleted.complete((long) old.size());
            }).whenComplete((done, error) -> {
                if (error != null) {
                    deleted.completeExceptionally(error);
                }
            });
            return deleted;
        }

        private CompletableFuture<List<TransactionRecord>> page(final java.util.function.Predicate<TransactionRecord> filter,
                                                                final int page, final int pageSize) {
            return YamlBackend.this.thread.supply("reading the sales log", () -> YamlBackend.this.state.transactions.descendingMap().values()
                .stream().filter(filter).skip((long) Math.max(0, page - 1) * pageSize).limit(pageSize).toList());
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.TRANSACTIONS);
        }
    }

    private void putTransaction(final TransactionRecord record) throws IOException {
        final String month = monthOf(record);
        final YamlConfiguration doc = this.state.months.computeIfAbsent(month, m -> newDoc());
        this.state.transactions.put(record.id(), record);
        writeTransaction(doc, record);
        this.save(this.monthFile(month), doc);
    }

    private final class Notifications implements NotificationRepository {

        @Override
        public CompletableFuture<Void> add(final UUID player, final String message) {
            return YamlBackend.this.write("queueing a notification", () -> {
                final State s = YamlBackend.this.state;
                final NotificationRecord record = new NotificationRecord(s.nextNotificationId++, player, message, System.currentTimeMillis());
                s.notifications.put(record.id(), record);
                writeNotification(s.notificationsDoc, record);
                YamlBackend.this.save(YamlBackend.this.file("notifications.yml"), s.notificationsDoc);
                YamlBackend.this.saveMeta();
            });
        }

        @Override
        public CompletableFuture<List<String>> take(final UUID player) {
            return YamlBackend.this.thread.supply("delivering notifications", () -> {
                final State s = YamlBackend.this.state;
                final List<NotificationRecord> mine = s.notifications.values().stream().filter(r -> r.player().equals(player)).toList();
                if (mine.isEmpty()) {
                    return List.of();
                }
                if (YamlBackend.this.readOnly) {
                    throw new StorageException("YAML was opened read-only");
                }
                for (final NotificationRecord r : mine) {
                    s.notifications.remove(r.id());
                    s.notificationsDoc.set(Long.toString(r.id()), null);
                }
                YamlBackend.this.save(YamlBackend.this.file("notifications.yml"), s.notificationsDoc);
                return mine.stream().map(NotificationRecord::message).toList();
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.NOTIFICATIONS);
        }
    }

    // ------------------------------------------------------------------ migration access

    private TreeMap<?, ?> mapOf(final RecordType<?> type) {
        if (type == RecordType.SHOPS) {
            return this.state.shops;
        }
        if (type == RecordType.PACKED_SHOPS) {
            return this.state.packed;
        }
        if (type == RecordType.TRANSACTIONS) {
            return this.state.transactions;
        }
        if (type == RecordType.NOTIFICATIONS) {
            return this.state.notifications;
        }
        throw new IllegalArgumentException("Unknown record type " + type);
    }

    /**
     * Counts the entries in the files, including ones that can't be read, so a migration notices
     * them instead of silently leaving them behind.
     */
    @Override
    public <R> CompletableFuture<Long> count(final RecordType<R> type) {
        return this.thread.supply("counting " + type, () -> {
            final State s = this.state;
            if (type == RecordType.SHOPS) {
                return (long) s.shopsDoc.getKeys(false).size();
            }
            if (type == RecordType.PACKED_SHOPS) {
                return (long) s.packedDoc.getKeys(false).size();
            }
            if (type == RecordType.NOTIFICATIONS) {
                return (long) s.notificationsDoc.getKeys(false).size();
            }
            this.mapOf(type); // rejects unknown types
            return s.months.values().stream().mapToLong(doc -> doc.getKeys(false).size()).sum();
        });
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> CompletableFuture<List<R>> read(final RecordType<R> type, final int offset, final int limit) {
        return this.thread.supply("reading " + type, () -> this.mapOf(type).values().stream()
            .skip(offset).limit(limit).map(r -> (R) r).toList());
    }

    @Override
    public CompletableFuture<String> backup(final String reason) {
        return this.thread.supply("backing up YAML", () -> {
            if (this.missing || !this.folder.isDirectory()) {
                return "nothing to back up";
            }
            final Path target = new File(this.settings.dataFolder(), "backups/yaml-" + reason + "-" + LocalDateTime.now().format(STAMP)).toPath();
            final Path source = this.folder.toPath();
            try (Stream<Path> walk = Files.walk(source)) {
                for (final Path path : walk.toList()) {
                    final Path copy = target.resolve(source.relativize(path).toString());
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copy);
                    } else {
                        Files.copy(path, copy, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            }
            this.logger.info("Backed up YAML storage to " + target + ".");
            return target.toString();
        });
    }

    @Override
    public CompletableFuture<Void> beginImport() {
        return this.write("starting the import into YAML", () -> {
            if (this.beforeImport != null) {
                throw new StorageException("an import is already running");
            }
            this.beforeImport = this.state;
            this.state = new State();
        });
    }

    @Override
    public <R> CompletableFuture<Void> importBatch(final RecordType<R> type, final List<R> records) {
        return this.write("importing " + records.size() + " " + type, () -> {
            if (this.beforeImport == null) {
                throw new StorageException("no import is running");
            }
            final State s = this.state;
            for (final R record : records) {
                if (record instanceof ShopRecord r) {
                    s.shops.put(r.id().toString(), r);
                    writeShop(s.shopsDoc, r);
                } else if (record instanceof PackedShopRecord r) {
                    s.packed.put(r.id().toString(), r);
                    writePacked(s.packedDoc, r);
                } else if (record instanceof TransactionRecord r) {
                    this.putTransaction(r);
                    s.nextTransactionId = Math.max(s.nextTransactionId, r.id() + 1);
                } else if (record instanceof NotificationRecord r) {
                    s.notifications.put(r.id(), r);
                    writeNotification(s.notificationsDoc, r);
                    s.nextNotificationId = Math.max(s.nextNotificationId, r.id() + 1);
                }
            }
        });
    }

    @Override
    public CompletableFuture<Void> commitImport() {
        return this.write("finishing the import into YAML", () -> {
            final State previous = this.beforeImport;
            if (previous == null) {
                return;
            }
            this.beforeImport = null;
            try {
                this.writeEverything(this.state, previous);
            } catch (final IOException e) {
                // Put the old files back so YAML matches what it was before the migration.
                final State failed = this.state;
                this.state = previous;
                try {
                    this.writeEverything(previous, failed);
                } catch (final IOException again) {
                    e.addSuppressed(again);
                }
                throw e;
            }
        });
    }

    /** Writes every file of {@code now} and removes month files that only {@code before} had. */
    private void writeEverything(final State now, final State before) throws IOException {
        final State current = this.state;
        this.state = now;
        try {
            this.writeDoc(this.file("shops.yml"), now.shopsDoc);
            this.writeDoc(this.file("packed.yml"), now.packedDoc);
            this.writeDoc(this.file("notifications.yml"), now.notificationsDoc);
            for (final Map.Entry<String, YamlConfiguration> month : now.months.entrySet()) {
                this.writeDoc(this.monthFile(month.getKey()), month.getValue());
            }
            for (final String month : before.months.keySet()) {
                if (!now.months.containsKey(month)) {
                    Files.deleteIfExists(this.monthFile(month).toPath());
                }
            }
            this.writeMeta();
        } finally {
            this.state = current;
        }
    }

    @Override
    public CompletableFuture<Void> rollbackImport() {
        return this.thread.run("rolling back the import into YAML", () -> {
            if (this.beforeImport != null) {
                this.state = this.beforeImport;
                this.beforeImport = null;
            }
        });
    }
}
