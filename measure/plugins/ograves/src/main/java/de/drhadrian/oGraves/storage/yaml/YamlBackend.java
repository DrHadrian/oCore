package de.drhadrian.oGraves.storage.yaml;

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
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Human-readable files in {@code plugins/oGraves/data/}: {@code graves.yml}, {@code notifications.yml},
 * the loot log split by month ({@code loot/2026-10.yml}) and {@code meta.yml} with the format version
 * and the next log ids.
 *
 * <p>Everything is kept in memory; each change rewrites only the affected file, atomically (temp
 * file, then move). Each file's YAML document is the source of truth, so entries this version can't
 * read are kept as they are instead of being lost on the next save.
 */
public final class YamlBackend implements StorageBackend {

    public static final int FORMAT_VERSION = 2;
    // Format versions:
    // 1  graves.yml, notifications.yml, loot/yyyy-MM.yml, meta.yml (first release)
    // 2  graves keep snapshot, snapshot-xp, finished-at, finished-by(-uuid); finished graves stay as history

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
        final TreeMap<String, GraveRecord> graves = new TreeMap<>();
        final TreeMap<Long, LootRecord> loots = new TreeMap<>();
        final TreeMap<Long, NotificationRecord> notifications = new TreeMap<>();
        YamlConfiguration gravesDoc = newDoc();
        YamlConfiguration notificationsDoc = newDoc();
        final Map<String, YamlConfiguration> months = new TreeMap<>();
        long nextLootId = 1;
        long nextNotificationId = 1;
    }

    private final Graves graveRepository = new Graves();
    private final Loots lootRepository = new Loots();
    private final Notifications notificationRepository = new Notifications();

    public YamlBackend(final StorageSettings settings, final Logger logger, final boolean readOnly) {
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        this.folder = settings.yamlFolder();
        this.thread = new StorageThread("oGraves-Storage-yaml" + (readOnly ? "-read" : ""), logger);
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
        return new File(this.folder, "loot/" + month + ".yml");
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
        meta.options().setHeader(List.of("oGraves YAML storage. Don't edit while the server is running."));
        meta.set("format-version", FORMAT_VERSION);
        meta.set("next-loot-id", this.state.nextLootId);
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
                throw new StorageException("data/meta.yml says format version " + version + ", but this oGraves version only knows "
                    + FORMAT_VERSION + ". Update oGraves or restore a backup; nothing was changed.");
            }
            loaded.gravesDoc = this.readDoc(this.file("graves.yml"));
            loaded.notificationsDoc = this.readDoc(this.file("notifications.yml"));
            final File lootFolder = this.file("loot");
            if (lootFolder.isDirectory()) {
                try (Stream<Path> files = Files.list(lootFolder.toPath())) {
                    for (final Path path : files.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}\\.yml")).sorted().toList()) {
                        final String month = path.getFileName().toString().substring(0, 7);
                        loaded.months.put(month, this.readDoc(path.toFile()));
                    }
                }
            }
            this.parse("graves.yml", loaded.gravesDoc, (id, s) -> loaded.graves.put(id, readGrave(id, s)));
            this.parse("notifications.yml", loaded.notificationsDoc, (id, s) -> {
                final NotificationRecord r = readNotification(id, s);
                loaded.notifications.put(r.id(), r);
            });
            for (final Map.Entry<String, YamlConfiguration> month : loaded.months.entrySet()) {
                this.parse("loot/" + month.getKey() + ".yml", month.getValue(), (id, s) -> {
                    final LootRecord r = readLoot(id, s);
                    loaded.loots.put(r.id(), r);
                });
            }
            final long maxLoot = loaded.loots.isEmpty() ? 0 : loaded.loots.lastKey();
            final long maxNote = loaded.notifications.isEmpty() ? 0 : loaded.notifications.lastKey();
            loaded.nextLootId = Math.max(meta.getLong("next-loot-id", 1), maxLoot + 1);
            loaded.nextNotificationId = Math.max(meta.getLong("next-notification-id", 1), maxNote + 1);
            this.state = loaded;
            if (!this.readOnly && !this.file("meta.yml").isFile()) {
                this.writeMeta();
                this.logger.info("Created new YAML storage in " + this.folder.getPath() + " (format version " + FORMAT_VERSION + ").");
            } else if (!this.readOnly && version < FORMAT_VERSION) {
                // v1 → v2: the reader already filled in the new fields (snapshot = the contents now); write them out.
                this.logger.info("YAML format version " + version + " is older than " + FORMAT_VERSION + ", upgrading.");
                this.backupNow("format-v" + version);
                for (final GraveRecord grave : loaded.graves.values()) {
                    writeGrave(loaded.gravesDoc, grave);
                }
                this.writeDoc(this.file("graves.yml"), loaded.gravesDoc);
                this.writeMeta();
                this.logger.info("YAML storage upgraded from format version " + version + " to " + FORMAT_VERSION + ".");
            }
        });
    }

    @FunctionalInterface
    private interface EntryReader {
        void read(String id, ConfigurationSection section);
    }

    /** Reads every entry; one broken entry is skipped (and kept in the file), the rest still loads. */
    private void parse(final String fileName, final YamlConfiguration doc, final EntryReader reader) {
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

    private static boolean reqBool(final ConfigurationSection s, final String key) {
        if (!s.isBoolean(key)) {
            throw new IllegalArgumentException("missing or invalid " + key);
        }
        return s.getBoolean(key);
    }

    private static byte[] reqBytes(final ConfigurationSection s, final String key) {
        return Base64.getDecoder().decode(req(s, key));
    }

    private static String b64(final byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static GraveRecord readGrave(final String id, final ConfigurationSection s) {
        return new GraveRecord(UUID.fromString(id), UUID.fromString(req(s, "owner")), req(s, "owner-name"),
            UUID.fromString(req(s, "world")), req(s, "world-name"), reqInt(s, "x"), reqInt(s, "y"), reqInt(s, "z"),
            req(s, "style"), req(s, "placed-base"), req(s, "original-base"), req(s, "original-head"),
            reqBytes(s, "contents"), reqInt(s, "xp"), reqLong(s, "created-at"), reqLong(s, "expires-at"), req(s, "state"),
            reqBool(s, "placed"), reqBool(s, "warned"), s.getString("trusted", ""),
            // Format 1 had no snapshot: the contents at that time are the best there is.
            s.isString("snapshot") ? reqBytes(s, "snapshot") : reqBytes(s, "contents"),
            s.isInt("snapshot-xp") ? s.getInt("snapshot-xp") : reqInt(s, "xp"),
            s.getLong("finished-at", 0L), s.getString("finished-by", ""),
            s.isString("finished-by-uuid") ? UUID.fromString(req(s, "finished-by-uuid")) : null);
    }

    private static void writeGrave(final YamlConfiguration doc, final GraveRecord r) {
        final String id = r.id().toString();
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("owner", r.owner().toString());
        s.set("owner-name", r.ownerName());
        s.set("world", r.world().toString());
        s.set("world-name", r.worldName());
        s.set("x", r.x());
        s.set("y", r.y());
        s.set("z", r.z());
        s.set("style", r.style());
        s.set("placed-base", r.placedBase());
        s.set("original-base", r.originalBase());
        s.set("original-head", r.originalHead());
        s.set("contents", b64(r.contents()));
        s.set("xp", r.xp());
        s.set("created-at", r.createdAt());
        s.set("expires-at", r.expiresAt());
        s.set("state", r.state());
        s.set("placed", r.placed());
        s.set("warned", r.warned());
        s.set("trusted", r.trusted());
        s.set("snapshot", b64(r.snapshot()));
        s.set("snapshot-xp", r.snapshotXp());
        s.set("finished-at", r.finishedAt());
        s.set("finished-by", r.finishedBy());
        if (r.finishedById() != null) {
            s.set("finished-by-uuid", r.finishedById().toString());
        }
    }

    private static LootRecord readLoot(final String id, final ConfigurationSection s) {
        return new LootRecord(Long.parseLong(id), UUID.fromString(req(s, "grave")), reqLong(s, "time"),
            UUID.fromString(req(s, "looter")), req(s, "looter-name"), UUID.fromString(req(s, "owner")), req(s, "owner-name"),
            req(s, "kind"), reqBytes(s, "items"), reqInt(s, "item-count"), reqInt(s, "xp"),
            UUID.fromString(req(s, "world")), reqInt(s, "x"), reqInt(s, "y"), reqInt(s, "z"));
    }

    private static void writeLoot(final YamlConfiguration doc, final LootRecord r) {
        final String id = Long.toString(r.id());
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("grave", r.graveId().toString());
        s.set("time", r.time());
        s.set("looter", r.looter().toString());
        s.set("looter-name", r.looterName());
        s.set("owner", r.owner().toString());
        s.set("owner-name", r.ownerName());
        s.set("kind", r.kind());
        s.set("items", b64(r.items()));
        s.set("item-count", r.itemCount());
        s.set("xp", r.xp());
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

    private static String monthOf(final LootRecord r) {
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
            return YamlBackend.this.thread.supply("loading graves", () -> List.copyOf(YamlBackend.this.state.graves.values()));
        }

        @Override
        public CompletableFuture<List<GraveRecord>> findLive() {
            return YamlBackend.this.thread.supply("loading graves", () -> YamlBackend.this.state.graves.values().stream()
                .filter(r -> !r.finished()).toList());
        }

        @Override
        public CompletableFuture<@Nullable GraveRecord> find(final UUID graveId) {
            return YamlBackend.this.thread.supply("reading grave " + graveId, () -> YamlBackend.this.state.graves.get(graveId.toString()));
        }

        @Override
        public CompletableFuture<List<GraveRecord>> ofOwner(final UUID owner, final int page, final int pageSize) {
            return YamlBackend.this.thread.supply("reading the graves of " + owner, () -> YamlBackend.this.state.graves.values().stream()
                .filter(r -> r.owner().equals(owner))
                .sorted(java.util.Comparator.comparingLong(GraveRecord::createdAt).reversed().thenComparing(r -> r.id().toString()))
                .skip((long) Math.max(0, page - 1) * pageSize).limit(pageSize).toList());
        }

        @Override
        public CompletableFuture<Long> countOfOwner(final UUID owner) {
            return YamlBackend.this.thread.supply("counting the graves of " + owner, () -> YamlBackend.this.state.graves.values().stream()
                .filter(r -> r.owner().equals(owner)).count());
        }

        @Override
        public CompletableFuture<Integer> deleteFinishedBefore(final long time) {
            return YamlBackend.this.thread.supply("deleting old finished graves", () -> {
                final State s = YamlBackend.this.state;
                final List<String> old = s.graves.values().stream().filter(r -> r.finished() && r.finishedAt() < time)
                    .map(r -> r.id().toString()).toList();
                if (old.isEmpty()) {
                    return 0;
                }
                if (YamlBackend.this.readOnly) {
                    throw new StorageException("YAML was opened read-only");
                }
                for (final String id : old) {
                    s.graves.remove(id);
                    s.gravesDoc.set(id, null);
                }
                YamlBackend.this.save(YamlBackend.this.file("graves.yml"), s.gravesDoc);
                return old.size();
            });
        }

        @Override
        public CompletableFuture<Void> save(final GraveRecord grave) {
            return YamlBackend.this.write("saving grave " + grave.id(), () -> {
                final State s = YamlBackend.this.state;
                s.graves.put(grave.id().toString(), grave);
                writeGrave(s.gravesDoc, grave);
                YamlBackend.this.save(YamlBackend.this.file("graves.yml"), s.gravesDoc);
            });
        }

        @Override
        public CompletableFuture<Void> delete(final UUID graveId) {
            return YamlBackend.this.write("deleting grave " + graveId, () -> {
                final State s = YamlBackend.this.state;
                s.graves.remove(graveId.toString());
                s.gravesDoc.set(graveId.toString(), null);
                YamlBackend.this.save(YamlBackend.this.file("graves.yml"), s.gravesDoc);
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.GRAVES);
        }
    }

    private final class Loots implements LootRepository {

        @Override
        public CompletableFuture<Void> add(final LootRecord entry) {
            return YamlBackend.this.write("logging a loot", () -> {
                final State s = YamlBackend.this.state;
                final LootRecord record = entry.withId(s.nextLootId++);
                YamlBackend.this.putLoot(record);
                YamlBackend.this.saveMeta();
            });
        }

        @Override
        public CompletableFuture<List<LootRecord>> ofPlayer(final UUID player, final int page, final int pageSize) {
            final Predicate<LootRecord> filter = r -> r.owner().equals(player) || r.looter().equals(player);
            return YamlBackend.this.thread.supply("reading the loot log", () -> YamlBackend.this.state.loots.descendingMap().values()
                .stream().filter(filter).skip((long) Math.max(0, page - 1) * pageSize).limit(pageSize).toList());
        }

        @Override
        public CompletableFuture<Integer> deleteOlderThan(final long time) {
            return YamlBackend.this.thread.supply("deleting old loot log entries", () -> {
                final State s = YamlBackend.this.state;
                final List<LootRecord> old = s.loots.values().stream().filter(r -> r.time() < time).toList();
                if (old.isEmpty()) {
                    return 0;
                }
                if (YamlBackend.this.readOnly) {
                    throw new StorageException("YAML was opened read-only");
                }
                final java.util.Set<String> changed = new java.util.TreeSet<>();
                for (final LootRecord r : old) {
                    final String month = monthOf(r);
                    s.loots.remove(r.id());
                    final YamlConfiguration doc = s.months.get(month);
                    if (doc != null) {
                        doc.set(Long.toString(r.id()), null);
                        changed.add(month);
                    }
                }
                for (final String month : changed) {
                    final YamlConfiguration doc = s.months.get(month);
                    if (doc.getKeys(false).isEmpty()) {
                        // A month with nothing left: the file goes (only files this backend wrote, yyyy-MM.yml in data/loot).
                        s.months.remove(month);
                        Files.deleteIfExists(YamlBackend.this.monthFile(month).toPath());
                    } else {
                        YamlBackend.this.save(YamlBackend.this.monthFile(month), doc);
                    }
                }
                return old.size();
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.LOOTS);
        }
    }

    private void putLoot(final LootRecord record) throws IOException {
        final String month = monthOf(record);
        final YamlConfiguration doc = this.state.months.computeIfAbsent(month, m -> newDoc());
        this.state.loots.put(record.id(), record);
        writeLoot(doc, record);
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
        if (type == RecordType.GRAVES) {
            return this.state.graves;
        }
        if (type == RecordType.LOOTS) {
            return this.state.loots;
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
            if (type == RecordType.GRAVES) {
                return (long) s.gravesDoc.getKeys(false).size();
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
        return this.thread.supply("backing up YAML", () -> this.backupNow(reason));
    }

    /** Copies the whole data folder to backups/yaml-reason-stamp; on the storage thread. */
    private String backupNow(final String reason) throws IOException {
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
                if (record instanceof final GraveRecord r) {
                    s.graves.put(r.id().toString(), r);
                    writeGrave(s.gravesDoc, r);
                } else if (record instanceof final LootRecord r) {
                    this.putLoot(r);
                    s.nextLootId = Math.max(s.nextLootId, r.id() + 1);
                } else if (record instanceof final NotificationRecord r) {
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
            this.writeDoc(this.file("graves.yml"), now.gravesDoc);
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
