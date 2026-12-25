package de.drhadrian.oStats.storage.yaml;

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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Human-readable files in {@code plugins/oStats/data/}: {@code players.yml}, {@code stats.yml}
 * (all-time values), {@code settings.yml} (players' personal settings), the daily values and the session log split by month ({@code daily/2026-10.yml},
 * {@code sessions/2026-10.yml}) and {@code meta.yml} with the format version.
 *
 * <p>Everything is kept in memory; each change rewrites only the affected files, atomically (temp
 * file, then move). Each file's YAML document is the source of truth, so entries this version can't
 * read are kept as they are instead of being lost on the next save. Stat names contain dots, so the
 * documents use {@code /} as their path separator.
 *
 * <p>YAML is meant for small servers: {@code stats.yml} is rewritten on every save, which gets slow
 * with many players (the status check warns about that).
 */
public final class YamlBackend implements StorageBackend {

    public static final int FORMAT_VERSION = 1;
    /** Above this many players the storage check suggests SQLite or MySQL. */
    public static final long RECOMMENDED_MAX_PLAYERS = 500;

    private static final char SEPARATOR = '/';
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String MONTH_FILE = "\\d{4}-\\d{2}\\.yml";

    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final File folder;
    private final StorageThread thread;

    private State state = new State();
    /** The state before {@link #beginImport}, restored on rollback. */
    private @Nullable State beforeImport;
    /** meta.yml values other than the format version (not part of the data, so not replaced by an import). */
    private final Map<String, String> metaValues = new TreeMap<>();
    private boolean missing;

    /** All data plus the documents it was read from. */
    private static final class State {
        final TreeMap<String, PlayerRecord> players = new TreeMap<>();
        /** Key: {@code uuid/stat}. */
        final TreeMap<String, StatRecord> stats = new TreeMap<>();
        /** Key: {@code uuid/day/stat} (day zero-padded so the order is stable). */
        final TreeMap<String, DailyRecord> daily = new TreeMap<>();
        final TreeMap<String, SessionRecord> sessions = new TreeMap<>();
        /** Key: {@code uuid/name}. */
        final TreeMap<String, SettingRecord> settings = new TreeMap<>();
        /** Key: {@code uuid/milestone}. */
        final TreeMap<String, MilestoneRecord> milestones = new TreeMap<>();
        final TreeMap<String, GoalRecord> goals = new TreeMap<>();
        /** Key: {@code uuid/stat}. */
        final TreeMap<String, VanillaRecord> vanilla = new TreeMap<>();
        YamlConfiguration playersDoc = newDoc();
        YamlConfiguration settingsDoc = newDoc();
        YamlConfiguration milestonesDoc = newDoc();
        YamlConfiguration goalsDoc = newDoc();
        YamlConfiguration vanillaDoc = newDoc();
        YamlConfiguration statsDoc = newDoc();
        /** Month ({@code 2026-10}) to document. */
        final Map<String, YamlConfiguration> dailyMonths = new TreeMap<>();
        final Map<String, YamlConfiguration> sessionMonths = new TreeMap<>();
    }

    private final Players playerRepository = new Players();
    private final Stats statRepository = new Stats();
    private final Sessions sessionRepository = new Sessions();
    private final Settings settingsRepository = new Settings();
    private final Milestones milestoneRepository = new Milestones();
    private final Goals goalRepository = new Goals();
    private final Vanilla vanillaRepository = new Vanilla();

    public YamlBackend(final StorageSettings settings, final Logger logger, final boolean readOnly) {
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        this.folder = settings.yamlFolder();
        this.thread = new StorageThread("oStats-Storage-yaml" + (readOnly ? "-read" : ""), logger);
    }

    private static YamlConfiguration newDoc() {
        final YamlConfiguration doc = new YamlConfiguration();
        doc.options().pathSeparator(SEPARATOR);
        doc.options().width(100_000);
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

    private File dailyFile(final String month) {
        return new File(this.folder, "daily/" + month + ".yml");
    }

    private File sessionFile(final String month) {
        return new File(this.folder, "sessions/" + month + ".yml");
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
        meta.options().setHeader(List.of("oStats YAML storage. Don't edit while the server is running."));
        meta.set("format-version", FORMAT_VERSION);
        for (final Map.Entry<String, String> value : this.metaValues.entrySet()) {
            meta.set("values" + SEPARATOR + value.getKey(), value.getValue());
        }
        this.writeDoc(this.file("meta.yml"), meta);
    }

    /** The month files in a sub folder, by month. */
    private Map<String, YamlConfiguration> readMonths(final String sub) throws IOException, StorageException {
        final Map<String, YamlConfiguration> out = new TreeMap<>();
        final File dir = this.file(sub);
        if (dir.isDirectory()) {
            try (Stream<Path> files = Files.list(dir.toPath())) {
                for (final Path path : files.filter(p -> p.getFileName().toString().matches(MONTH_FILE)).sorted().toList()) {
                    out.put(path.getFileName().toString().substring(0, 7), this.readDoc(path.toFile()));
                }
            }
        }
        return out;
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
                throw new StorageException("data/meta.yml says format version " + version + ", but this oStats version only knows "
                    + FORMAT_VERSION + ". Update oStats or restore a backup; nothing was changed.");
            }
            final ConfigurationSection values = meta.getConfigurationSection("values");
            if (values != null) {
                for (final String key : values.getKeys(false)) {
                    final String value = values.getString(key);
                    if (value != null) {
                        this.metaValues.put(key, value);
                    }
                }
            }
            loaded.playersDoc = this.readDoc(this.file("players.yml"));
            loaded.statsDoc = this.readDoc(this.file("stats.yml"));
            loaded.settingsDoc = this.readDoc(this.file("settings.yml"));
            loaded.milestonesDoc = this.readDoc(this.file("milestones.yml"));
            loaded.goalsDoc = this.readDoc(this.file("goals.yml"));
            loaded.vanillaDoc = this.readDoc(this.file("vanilla.yml"));
            loaded.dailyMonths.putAll(this.readMonths("daily"));
            loaded.sessionMonths.putAll(this.readMonths("sessions"));

            this.eachSection("players.yml", loaded.playersDoc, (id, s) -> loaded.players.put(id, readPlayer(id, s)));
            this.eachSection("stats.yml", loaded.statsDoc, (id, s) -> {
                final UUID player = UUID.fromString(id);
                for (final String stat : s.getKeys(false)) {
                    try {
                        final StatRecord r = new StatRecord(player, stat, reqLong(s, stat));
                        loaded.stats.put(statKey(player, stat), r);
                    } catch (final RuntimeException e) {
                        this.logger.warn("Skipping unreadable value '" + stat + "' of " + id + " in data/stats.yml: " + e.getMessage());
                    }
                }
            });
            this.eachSection("settings.yml", loaded.settingsDoc, (id, s) -> {
                final UUID player = UUID.fromString(id);
                for (final String name : s.getKeys(false)) {
                    try {
                        loaded.settings.put(player + "/" + name, new SettingRecord(player, name, req(s, name)));
                    } catch (final RuntimeException e) {
                        this.logger.warn("Skipping unreadable setting '" + name + "' of " + id + " in data/settings.yml: " + e.getMessage());
                    }
                }
            });
            this.eachSection("milestones.yml", loaded.milestonesDoc, (id, s) -> {
                final UUID player = UUID.fromString(id);
                for (final String milestone : s.getKeys(false)) {
                    try {
                        loaded.milestones.put(player + "/" + milestone, new MilestoneRecord(player, milestone, reqLong(s, milestone)));
                    } catch (final RuntimeException e) {
                        this.logger.warn("Skipping unreadable milestone '" + milestone + "' of " + id + " in data/milestones.yml: " + e.getMessage());
                    }
                }
            });
            this.eachSection("vanilla.yml", loaded.vanillaDoc, (id, s) -> {
                final UUID player = UUID.fromString(id);
                for (final String stat : s.getKeys(false)) {
                    try {
                        loaded.vanilla.put(statKey(player, stat), new VanillaRecord(player, stat, reqLong(s, stat)));
                    } catch (final RuntimeException e) {
                        this.logger.warn("Skipping unreadable vanilla reading '" + stat + "' of " + id + " in data/vanilla.yml: " + e.getMessage());
                    }
                }
            });
            for (final String goal : loaded.goalsDoc.getKeys(false)) {
                try {
                    loaded.goals.put(goal, new GoalRecord(goal, reqLong(loaded.goalsDoc, goal)));
                } catch (final RuntimeException e) {
                    this.logger.warn("Skipping unreadable community goal '" + goal + "' in data/goals.yml: " + e.getMessage());
                }
            }
            for (final Map.Entry<String, YamlConfiguration> month : loaded.dailyMonths.entrySet()) {
                final String name = "daily/" + month.getKey() + ".yml";
                this.eachSection(name, month.getValue(), (id, s) -> {
                    final UUID player = UUID.fromString(id);
                    for (final String date : s.getKeys(false)) {
                        final ConfigurationSection day = s.getConfigurationSection(date);
                        if (day == null) {
                            this.logger.warn("Skipping unreadable day '" + date + "' of " + id + " in data/" + name);
                            continue;
                        }
                        final int epochDay;
                        try {
                            epochDay = (int) LocalDate.parse(date).toEpochDay();
                        } catch (final RuntimeException e) {
                            this.logger.warn("Skipping unreadable day '" + date + "' of " + id + " in data/" + name + ": " + e.getMessage());
                            continue;
                        }
                        for (final String stat : day.getKeys(false)) {
                            try {
                                final DailyRecord r = new DailyRecord(player, epochDay, stat, reqLong(day, stat));
                                loaded.daily.put(dailyKey(player, epochDay, stat), r);
                            } catch (final RuntimeException e) {
                                this.logger.warn("Skipping unreadable value '" + stat + "' on " + date + " of " + id + " in data/" + name
                                    + ": " + e.getMessage());
                            }
                        }
                    }
                });
            }
            for (final Map.Entry<String, YamlConfiguration> month : loaded.sessionMonths.entrySet()) {
                this.eachSection("sessions/" + month.getKey() + ".yml", month.getValue(),
                    (id, s) -> loaded.sessions.put(id, readSession(id, s)));
            }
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

    /** Reads every top-level entry; one broken entry is skipped (and kept in the file), the rest still loads. */
    private void eachSection(final String fileName, final YamlConfiguration doc, final EntryReader reader) {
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
        final Object raw = s.get(key);
        if (!(raw instanceof Integer || raw instanceof Long)) {
            throw new IllegalArgumentException("missing or invalid " + key);
        }
        return ((Number) raw).longValue();
    }

    private static PlayerRecord readPlayer(final String id, final ConfigurationSection s) {
        return new PlayerRecord(UUID.fromString(id), req(s, "name"), reqLong(s, "first-seen"), reqLong(s, "last-seen"),
            reqInt(s, "last-day"));
    }

    private static void writePlayer(final YamlConfiguration doc, final PlayerRecord r) {
        final String id = r.id().toString();
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("name", r.name());
        s.set("first-seen", r.firstSeen());
        s.set("last-seen", r.lastSeen());
        s.set("last-day", r.lastDay());
    }

    private static SessionRecord readSession(final String id, final ConfigurationSection s) {
        return new SessionRecord(UUID.fromString(id), UUID.fromString(req(s, "player")), reqLong(s, "started"), reqLong(s, "ended"),
            reqLong(s, "active-ms"), reqLong(s, "afk-ms"));
    }

    private static void writeSession(final YamlConfiguration doc, final SessionRecord r) {
        final String id = r.id().toString();
        doc.set(id, null);
        final ConfigurationSection s = doc.createSection(id);
        s.set("player", r.player().toString());
        s.set("started", r.started());
        s.set("ended", r.ended());
        s.set("active-ms", r.activeMillis());
        s.set("afk-ms", r.afkMillis());
    }

    private static String statKey(final UUID player, final String stat) {
        return player + "/" + stat;
    }

    private static String dailyKey(final UUID player, final int day, final String stat) {
        return player + "/" + String.format("%08d", day) + "/" + stat;
    }

    private static String dateOf(final int day) {
        return LocalDate.ofEpochDay(day).toString();
    }

    private static String monthOfDay(final int day) {
        return dateOf(day).substring(0, 7);
    }

    private static String monthOf(final SessionRecord r) {
        return MONTH.format(Instant.ofEpochMilli(r.started()));
    }

    private static String path(final String... parts) {
        return String.join(String.valueOf(SEPARATOR), parts);
    }

    private void putStat(final State s, final StatRecord r) {
        s.stats.put(statKey(r.player(), r.stat()), r);
        s.statsDoc.set(path(r.player().toString(), r.stat()), r.value());
    }

    /** Puts the daily value; returns its month. */
    private String putDaily(final State s, final DailyRecord r) {
        final String month = monthOfDay(r.day());
        s.daily.put(dailyKey(r.player(), r.day(), r.stat()), r);
        s.dailyMonths.computeIfAbsent(month, m -> newDoc()).set(path(r.player().toString(), dateOf(r.day()), r.stat()), r.value());
        return month;
    }

    /** Puts the session; returns its month. */
    private String putSession(final State s, final SessionRecord r) {
        final String month = monthOf(r);
        s.sessions.put(r.id().toString(), r);
        writeSession(s.sessionMonths.computeIfAbsent(month, m -> newDoc()), r);
        return month;
    }

    // ------------------------------------------------------------------ plumbing

    @FunctionalInterface
    private interface Change<T> {
        T apply() throws Exception;
    }

    private <T> CompletableFuture<T> write(final String what, final Change<T> change) {
        return this.thread.supply(what, () -> {
            if (this.readOnly) {
                throw new StorageException("YAML was opened read-only");
            }
            return change.apply();
        });
    }

    /** Writes immediately, unless an import is running (then everything is written on commit). */
    private void save(final File file, final YamlConfiguration doc) throws IOException {
        if (this.beforeImport == null) {
            this.writeDoc(file, doc);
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
    public CompletableFuture<Optional<String>> meta(final String name) {
        return this.thread.supply("reading " + name, () -> Optional.ofNullable(this.metaValues.get(name)));
    }

    @Override
    public CompletableFuture<Void> setMeta(final String name, final String value) {
        return this.write("saving " + name, () -> {
            this.metaValues.put(name, value);
            this.writeMeta();
            return null;
        });
    }

    @Override
    public void close() {
        this.thread.shutdown();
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

    private void putVanilla(final State s, final VanillaRecord r) {
        s.vanilla.put(statKey(r.player(), r.stat()), r);
        s.vanillaDoc.set(path(r.player().toString(), r.stat()), r.value());
    }

    private final class Vanilla implements VanillaRepository {

        @Override
        public CompletableFuture<Map<String, Long>> of(final UUID player) {
            return YamlBackend.this.thread.supply("loading the vanilla readings of " + player, () -> {
                final Map<String, Long> out = new HashMap<>();
                final String prefix = player + "/";
                for (final VanillaRecord r : YamlBackend.this.state.vanilla.subMap(prefix, prefix + Character.MAX_VALUE).values()) {
                    out.put(r.stat(), r.value());
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> saveAll(final List<VanillaRecord> records) {
            final List<VanillaRecord> copy = List.copyOf(records);
            return YamlBackend.this.write("saving " + copy.size() + " vanilla readings", () -> {
                final State s = YamlBackend.this.state;
                copy.forEach(r -> YamlBackend.this.putVanilla(s, r));
                if (!copy.isEmpty()) {
                    YamlBackend.this.save(YamlBackend.this.file("vanilla.yml"), s.vanillaDoc);
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.VANILLA);
        }
    }

    // ------------------------------------------------------------------ resetting and removing players

    /** Removes the player's entries of a {@code uuid/...} keyed map and their section of the file; true if there were any. */
    private static boolean removeOf(final TreeMap<String, ?> map, final YamlConfiguration doc, final UUID player) {
        final String prefix = player + "/";
        final java.util.SortedMap<String, ?> mine = map.subMap(prefix, prefix + Character.MAX_VALUE);
        final boolean any = !mine.isEmpty() || doc.contains(player.toString());
        mine.clear();
        doc.set(player.toString(), null);
        return any;
    }

    /** Removes these daily values and saves (or deletes) the month files they were in. */
    private void removeDaily(final State s, final List<DailyRecord> records) throws IOException {
        final Set<String> months = new HashSet<>();
        for (final DailyRecord r : records) {
            s.daily.remove(dailyKey(r.player(), r.day(), r.stat()));
            final String month = monthOfDay(r.day());
            final YamlConfiguration doc = s.dailyMonths.get(month);
            if (doc != null) {
                doc.set(path(r.player().toString(), dateOf(r.day()), r.stat()), null);
                removeEmpty(doc, path(r.player().toString(), dateOf(r.day())));
                removeEmpty(doc, r.player().toString());
                months.add(month);
            }
        }
        for (final String month : months) {
            final YamlConfiguration doc = s.dailyMonths.get(month);
            if (doc.getKeys(false).isEmpty()) {
                s.dailyMonths.remove(month);
                if (this.beforeImport == null) {
                    Files.deleteIfExists(this.dailyFile(month).toPath());
                }
            } else {
                this.save(this.dailyFile(month), doc);
            }
        }
    }

    /** Removes the player's sessions and saves (or deletes) the month files they were in. */
    private void removeSessions(final State s, final UUID player) throws IOException {
        final Set<String> months = new HashSet<>();
        for (final SessionRecord r : List.copyOf(s.sessions.values())) {
            if (!r.player().equals(player)) {
                continue;
            }
            s.sessions.remove(r.id().toString());
            final String month = monthOf(r);
            final YamlConfiguration doc = s.sessionMonths.get(month);
            if (doc != null) {
                doc.set(r.id().toString(), null);
                months.add(month);
            }
        }
        for (final String month : months) {
            final YamlConfiguration doc = s.sessionMonths.get(month);
            if (doc.getKeys(false).isEmpty()) {
                s.sessionMonths.remove(month);
                if (this.beforeImport == null) {
                    Files.deleteIfExists(this.sessionFile(month).toPath());
                }
            } else {
                this.save(this.sessionFile(month), doc);
            }
        }
    }

    private List<DailyRecord> dailyOfPlayer(final State s, final UUID player) {
        final String prefix = player + "/";
        return List.copyOf(s.daily.subMap(prefix, prefix + Character.MAX_VALUE).values());
    }

    @Override
    public CompletableFuture<Void> resetPlayer(final UUID player) {
        return this.write("resetting " + player, () -> {
            final State s = this.state;
            if (removeOf(s.stats, s.statsDoc, player)) {
                this.save(this.file("stats.yml"), s.statsDoc);
            }
            this.removeDaily(s, this.dailyOfPlayer(s, player));
            this.removeSessions(s, player);
            if (removeOf(s.milestones, s.milestonesDoc, player)) {
                this.save(this.file("milestones.yml"), s.milestonesDoc);
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> removePlayer(final UUID player) {
        return this.write("removing " + player, () -> {
            final State s = this.state;
            if (removeOf(s.stats, s.statsDoc, player)) {
                this.save(this.file("stats.yml"), s.statsDoc);
            }
            this.removeDaily(s, this.dailyOfPlayer(s, player));
            this.removeSessions(s, player);
            if (removeOf(s.milestones, s.milestonesDoc, player)) {
                this.save(this.file("milestones.yml"), s.milestonesDoc);
            }
            if (removeOf(s.settings, s.settingsDoc, player)) {
                this.save(this.file("settings.yml"), s.settingsDoc);
            }
            if (removeOf(s.vanilla, s.vanillaDoc, player)) {
                this.save(this.file("vanilla.yml"), s.vanillaDoc);
            }
            if (s.players.remove(player.toString()) != null || s.playersDoc.contains(player.toString())) {
                s.playersDoc.set(player.toString(), null);
                this.save(this.file("players.yml"), s.playersDoc);
            }
            return null;
        });
    }

    private void putMilestone(final State s, final MilestoneRecord r) {
        s.milestones.put(r.player() + "/" + r.milestone(), r);
        s.milestonesDoc.set(path(r.player().toString(), r.milestone()), r.reached());
    }

    private void putGoal(final State s, final GoalRecord r) {
        s.goals.put(r.goal(), r);
        s.goalsDoc.set(r.goal(), r.reached());
    }

    private final class Milestones implements MilestoneRepository {

        @Override
        public CompletableFuture<List<MilestoneRecord>> of(final UUID player) {
            return YamlBackend.this.thread.supply("loading the milestones of " + player, () -> {
                final String prefix = player + "/";
                return List.copyOf(YamlBackend.this.state.milestones.subMap(prefix, prefix + Character.MAX_VALUE).values());
            });
        }

        @Override
        public CompletableFuture<Integer> add(final List<MilestoneRecord> records) {
            final List<MilestoneRecord> copy = List.copyOf(records);
            return YamlBackend.this.write("saving " + copy.size() + " milestones", () -> {
                final State s = YamlBackend.this.state;
                int added = 0;
                for (final MilestoneRecord r : copy) {
                    if (!s.milestones.containsKey(r.player() + "/" + r.milestone())) {
                        YamlBackend.this.putMilestone(s, r);
                        added++;
                    }
                }
                if (added > 0) {
                    YamlBackend.this.save(YamlBackend.this.file("milestones.yml"), s.milestonesDoc);
                }
                return added;
            });
        }

        @Override
        public CompletableFuture<Integer> remove(final UUID player, final List<String> milestones) {
            final List<String> copy = List.copyOf(milestones);
            return YamlBackend.this.write("removing " + copy.size() + " milestones of " + player, () -> {
                final State s = YamlBackend.this.state;
                int removed = 0;
                for (final String milestone : copy) {
                    if (s.milestones.remove(player + "/" + milestone) != null) {
                        s.milestonesDoc.set(path(player.toString(), milestone), null);
                        removed++;
                    }
                }
                if (removed > 0) {
                    removeEmpty(s.milestonesDoc, player.toString());
                    YamlBackend.this.save(YamlBackend.this.file("milestones.yml"), s.milestonesDoc);
                }
                return removed;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.MILESTONES);
        }
    }

    private final class Goals implements GoalRepository {

        @Override
        public CompletableFuture<List<GoalRecord>> all() {
            return YamlBackend.this.thread.supply("loading the community goals", () -> List.copyOf(YamlBackend.this.state.goals.values()));
        }

        @Override
        public CompletableFuture<Boolean> add(final GoalRecord record) {
            return YamlBackend.this.write("saving community goal " + record.goal(), () -> {
                final State s = YamlBackend.this.state;
                if (s.goals.containsKey(record.goal())) {
                    return false;
                }
                YamlBackend.this.putGoal(s, record);
                YamlBackend.this.save(YamlBackend.this.file("goals.yml"), s.goalsDoc);
                return true;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.GOALS);
        }
    }

    private final class Players implements PlayerRepository {

        @Override
        public CompletableFuture<Optional<PlayerRecord>> find(final UUID id) {
            return YamlBackend.this.thread.supply("loading player " + id, () -> Optional.ofNullable(YamlBackend.this.state.players.get(id.toString())));
        }

        @Override
        public CompletableFuture<List<PlayerRecord>> findAll() {
            return YamlBackend.this.thread.supply("loading players", () -> List.copyOf(YamlBackend.this.state.players.values()));
        }

        @Override
        public CompletableFuture<Void> saveAll(final List<PlayerRecord> records) {
            final List<PlayerRecord> copy = List.copyOf(records);
            return YamlBackend.this.write("saving " + copy.size() + " players", () -> {
                final State s = YamlBackend.this.state;
                for (final PlayerRecord r : copy) {
                    s.players.put(r.id().toString(), r);
                    writePlayer(s.playersDoc, r);
                }
                YamlBackend.this.save(YamlBackend.this.file("players.yml"), s.playersDoc);
                return null;
            });
        }

        @Override
        public CompletableFuture<Integer> insertMissing(final List<PlayerRecord> records) {
            final List<PlayerRecord> copy = List.copyOf(records);
            return YamlBackend.this.write("adding " + copy.size() + " players", () -> {
                final State s = YamlBackend.this.state;
                int inserted = 0;
                for (final PlayerRecord r : copy) {
                    final String id = r.id().toString();
                    // An entry that exists but can't be read counts as known: it is never overwritten.
                    if (s.players.containsKey(id) || s.playersDoc.contains(id)) {
                        continue;
                    }
                    s.players.put(id, r);
                    writePlayer(s.playersDoc, r);
                    inserted++;
                }
                if (inserted > 0) {
                    YamlBackend.this.save(YamlBackend.this.file("players.yml"), s.playersDoc);
                }
                return inserted;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.PLAYERS);
        }
    }

    private final class Stats implements StatRepository {

        @Override
        public CompletableFuture<Void> add(final List<StatDelta> deltas) {
            final List<StatDelta> copy = List.copyOf(deltas);
            return YamlBackend.this.write("saving " + copy.size() + " stat changes", () -> {
                final State s = YamlBackend.this.state;
                final Set<String> months = new HashSet<>();
                for (final StatDelta delta : copy) {
                    final StatRecord old = s.stats.get(statKey(delta.player(), delta.stat()));
                    YamlBackend.this.putStat(s, new StatRecord(delta.player(), delta.stat(), (old == null ? 0 : old.value()) + delta.amount()));
                    if (delta.daily()) {
                        final DailyRecord oldDay = s.daily.get(dailyKey(delta.player(), delta.day(), delta.stat()));
                        months.add(YamlBackend.this.putDaily(s, new DailyRecord(delta.player(), delta.day(), delta.stat(),
                            (oldDay == null ? 0 : oldDay.value()) + delta.amount())));
                    }
                }
                YamlBackend.this.save(YamlBackend.this.file("stats.yml"), s.statsDoc);
                for (final String month : months) {
                    YamlBackend.this.save(YamlBackend.this.dailyFile(month), s.dailyMonths.get(month));
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Map<String, Long>> totals(final UUID player) {
            return YamlBackend.this.thread.supply("loading the stats of " + player, () -> {
                final Map<String, Long> out = new LinkedHashMap<>();
                final String prefix = player + "/";
                for (final StatRecord r : YamlBackend.this.state.stats.subMap(prefix, prefix + Character.MAX_VALUE).values()) {
                    out.put(r.stat(), r.value());
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Long> sumSince(final UUID player, final String stat, final int fromDay) {
            return YamlBackend.this.thread.supply("adding up " + stat + " of " + player, () -> {
                final String prefix = player + "/";
                long sum = 0;
                for (final DailyRecord r : YamlBackend.this.state.daily.subMap(prefix, prefix + Character.MAX_VALUE).values()) {
                    if (r.day() >= fromDay && r.stat().equals(stat)) {
                        sum += r.value();
                    }
                }
                return sum;
            });
        }

        @Override
        public CompletableFuture<Map<String, Long>> sumsSince(final UUID player, final int fromDay) {
            return YamlBackend.this.thread.supply("adding up the daily values of " + player, () -> {
                final Map<String, Long> out = new TreeMap<>();
                final String prefix = player + "/";
                for (final DailyRecord r : YamlBackend.this.state.daily.subMap(prefix, prefix + Character.MAX_VALUE).values()) {
                    if (r.day() >= fromDay) {
                        out.merge(r.stat(), r.value(), Long::sum);
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, Long>> valuesOf(final String stat) {
            return YamlBackend.this.thread.supply("loading every value of " + stat, () -> {
                final Map<UUID, Long> out = new HashMap<>();
                for (final StatRecord r : YamlBackend.this.state.stats.values()) {
                    if (r.stat().equals(stat)) {
                        out.put(r.player(), r.value());
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, Long>> sumsOf(final String stat, final int fromDay) {
            return YamlBackend.this.thread.supply("adding up " + stat + " of every player", () -> {
                final Map<UUID, Long> out = new HashMap<>();
                for (final DailyRecord r : YamlBackend.this.state.daily.values()) {
                    if (r.day() >= fromDay && r.stat().equals(stat)) {
                        out.merge(r.player(), r.value(), Long::sum);
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> set(final UUID player, final String stat, final long value) {
            StatKey.check(stat);
            return YamlBackend.this.write("setting " + stat + " of " + player, () -> {
                final State s = YamlBackend.this.state;
                YamlBackend.this.removeDaily(s, YamlBackend.this.dailyOfPlayer(s, player).stream().filter(r -> r.stat().equals(stat)).toList());
                if (value == 0) {
                    s.stats.remove(statKey(player, stat));
                    s.statsDoc.set(path(player.toString(), stat), null);
                    removeEmpty(s.statsDoc, player.toString());
                } else {
                    YamlBackend.this.putStat(s, new StatRecord(player, stat, value));
                }
                YamlBackend.this.save(YamlBackend.this.file("stats.yml"), s.statsDoc);
                return null;
            });
        }

        @Override
        public CompletableFuture<List<DailyRecord>> dailyOf(final UUID player) {
            return YamlBackend.this.thread.supply("loading the daily values of " + player,
                () -> YamlBackend.this.dailyOfPlayer(YamlBackend.this.state, player));
        }

        @Override
        public CompletableFuture<Long> pruneDaily(final int beforeDay) {
            return YamlBackend.this.write("removing old daily values", () -> {
                final State s = YamlBackend.this.state;
                final List<DailyRecord> old = s.daily.values().stream().filter(r -> r.day() < beforeDay).toList();
                YamlBackend.this.removeDaily(s, old);
                return (long) old.size();
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.STATS);
        }
    }

    private static void removeEmpty(final YamlConfiguration doc, final String sectionPath) {
        final ConfigurationSection section = doc.getConfigurationSection(sectionPath);
        if (section != null && section.getKeys(false).isEmpty()) {
            doc.set(sectionPath, null);
        }
    }

    private final class Sessions implements SessionRepository {

        @Override
        public CompletableFuture<Void> saveAll(final List<SessionRecord> records) {
            final List<SessionRecord> copy = List.copyOf(records);
            return YamlBackend.this.write("saving " + copy.size() + " sessions", () -> {
                final State s = YamlBackend.this.state;
                final Set<String> months = new HashSet<>();
                for (final SessionRecord r : copy) {
                    months.add(YamlBackend.this.putSession(s, r));
                }
                for (final String month : months) {
                    YamlBackend.this.save(YamlBackend.this.sessionFile(month), s.sessionMonths.get(month));
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<List<SessionRecord>> ofPlayer(final UUID player, final int page, final int pageSize) {
            return YamlBackend.this.thread.supply("reading the sessions of " + player, () -> YamlBackend.this.state.sessions.values().stream()
                .filter(r -> r.player().equals(player))
                .sorted(Comparator.comparingLong(SessionRecord::started).thenComparing(r -> r.id().toString()).reversed())
                .skip((long) Math.max(0, page - 1) * pageSize)
                .limit(pageSize)
                .toList());
        }

        @Override
        public CompletableFuture<Long> countOf(final UUID player) {
            return YamlBackend.this.thread.supply("counting the sessions of " + player,
                () -> YamlBackend.this.state.sessions.values().stream().filter(r -> r.player().equals(player)).count());
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.SESSIONS);
        }
    }

    private void putSetting(final State s, final SettingRecord r) {
        s.settings.put(r.player() + "/" + r.name(), r);
        s.settingsDoc.set(path(r.player().toString(), r.name()), r.value());
    }

    private final class Settings implements SettingsRepository {

        @Override
        public CompletableFuture<Map<String, String>> of(final UUID player) {
            return YamlBackend.this.thread.supply("loading the settings of " + player, () -> {
                final Map<String, String> out = new TreeMap<>();
                final String prefix = player + "/";
                for (final SettingRecord r : YamlBackend.this.state.settings.subMap(prefix, prefix + Character.MAX_VALUE).values()) {
                    out.put(r.name(), r.value());
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Map<UUID, String>> valuesOf(final String name) {
            return YamlBackend.this.thread.supply("loading setting " + name + " of every player", () -> {
                final Map<UUID, String> out = new HashMap<>();
                for (final SettingRecord r : YamlBackend.this.state.settings.values()) {
                    if (r.name().equals(name)) {
                        out.put(r.player(), r.value());
                    }
                }
                return out;
            });
        }

        @Override
        public CompletableFuture<Void> set(final SettingRecord setting) {
            return YamlBackend.this.write("saving setting " + setting.name() + " of " + setting.player(), () -> {
                final State s = YamlBackend.this.state;
                YamlBackend.this.putSetting(s, setting);
                YamlBackend.this.save(YamlBackend.this.file("settings.yml"), s.settingsDoc);
                return null;
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.count(RecordType.SETTINGS);
        }
    }

    // ------------------------------------------------------------------ migration access

    private TreeMap<String, ?> mapOf(final RecordType<?> type) {
        if (type == RecordType.PLAYERS) {
            return this.state.players;
        }
        if (type == RecordType.STATS) {
            return this.state.stats;
        }
        if (type == RecordType.DAILY) {
            return this.state.daily;
        }
        if (type == RecordType.SESSIONS) {
            return this.state.sessions;
        }
        if (type == RecordType.SETTINGS) {
            return this.state.settings;
        }
        if (type == RecordType.MILESTONES) {
            return this.state.milestones;
        }
        if (type == RecordType.GOALS) {
            return this.state.goals;
        }
        if (type == RecordType.VANILLA) {
            return this.state.vanilla;
        }
        throw new IllegalArgumentException("Unknown record type " + type);
    }

    /** Leaves two levels down (uuid / stat) or three (uuid / date / stat). */
    private static long leaves(final YamlConfiguration doc, final int depth) {
        long count = 0;
        for (final String top : doc.getKeys(false)) {
            final ConfigurationSection section = doc.getConfigurationSection(top);
            if (section == null) {
                count++;
                continue;
            }
            for (final String key : section.getKeys(false)) {
                final ConfigurationSection inner = depth > 2 ? section.getConfigurationSection(key) : null;
                count += inner == null ? 1 : inner.getKeys(false).size();
            }
        }
        return count;
    }

    /**
     * Counts the entries in the files, including ones that can't be read, so a migration notices
     * them instead of silently leaving them behind.
     */
    @Override
    public <R> CompletableFuture<Long> count(final RecordType<R> type) {
        return this.thread.supply("counting " + type, () -> {
            final State s = this.state;
            if (type == RecordType.PLAYERS) {
                return (long) s.playersDoc.getKeys(false).size();
            }
            if (type == RecordType.STATS) {
                return leaves(s.statsDoc, 2);
            }
            if (type == RecordType.DAILY) {
                return s.dailyMonths.values().stream().mapToLong(doc -> leaves(doc, 3)).sum();
            }
            if (type == RecordType.SESSIONS) {
                return s.sessionMonths.values().stream().mapToLong(doc -> doc.getKeys(false).size()).sum();
            }
            if (type == RecordType.SETTINGS) {
                return leaves(s.settingsDoc, 2);
            }
            if (type == RecordType.MILESTONES) {
                return leaves(s.milestonesDoc, 2);
            }
            if (type == RecordType.GOALS) {
                return (long) s.goalsDoc.getKeys(false).size();
            }
            if (type == RecordType.VANILLA) {
                return leaves(s.vanillaDoc, 2);
            }
            throw new IllegalArgumentException("Unknown record type " + type);
        });
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> CompletableFuture<List<R>> read(final RecordType<R> type, final int offset, final int limit) {
        return this.thread.supply("reading " + type, () -> new ArrayList<>(this.mapOf(type).values()).stream()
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
            return null;
        });
    }

    @Override
    public <R> CompletableFuture<Void> importBatch(final RecordType<R> type, final List<R> records) {
        final List<R> copy = List.copyOf(records);
        return this.write("importing " + copy.size() + " " + type, () -> {
            if (this.beforeImport == null) {
                throw new StorageException("no import is running");
            }
            final State s = this.state;
            for (final R record : copy) {
                if (record instanceof final PlayerRecord r) {
                    s.players.put(r.id().toString(), r);
                    writePlayer(s.playersDoc, r);
                } else if (record instanceof final StatRecord r) {
                    this.putStat(s, r);
                } else if (record instanceof final DailyRecord r) {
                    this.putDaily(s, r);
                } else if (record instanceof final SessionRecord r) {
                    this.putSession(s, r);
                } else if (record instanceof final SettingRecord r) {
                    this.putSetting(s, r);
                } else if (record instanceof final MilestoneRecord r) {
                    this.putMilestone(s, r);
                } else if (record instanceof final GoalRecord r) {
                    this.putGoal(s, r);
                } else if (record instanceof final VanillaRecord r) {
                    this.putVanilla(s, r);
                }
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> commitImport() {
        return this.write("finishing the import into YAML", () -> {
            final State previous = this.beforeImport;
            if (previous == null) {
                return null;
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
            return null;
        });
    }

    /** Writes every file of {@code now} and removes month files that only {@code before} had. */
    private void writeEverything(final State now, final State before) throws IOException {
        this.writeDoc(this.file("players.yml"), now.playersDoc);
        this.writeDoc(this.file("stats.yml"), now.statsDoc);
        this.writeDoc(this.file("settings.yml"), now.settingsDoc);
        this.writeDoc(this.file("milestones.yml"), now.milestonesDoc);
        this.writeDoc(this.file("goals.yml"), now.goalsDoc);
        this.writeDoc(this.file("vanilla.yml"), now.vanillaDoc);
        for (final Map.Entry<String, YamlConfiguration> month : now.dailyMonths.entrySet()) {
            this.writeDoc(this.dailyFile(month.getKey()), month.getValue());
        }
        for (final String month : before.dailyMonths.keySet()) {
            if (!now.dailyMonths.containsKey(month)) {
                Files.deleteIfExists(this.dailyFile(month).toPath());
            }
        }
        for (final Map.Entry<String, YamlConfiguration> month : now.sessionMonths.entrySet()) {
            this.writeDoc(this.sessionFile(month.getKey()), month.getValue());
        }
        for (final String month : before.sessionMonths.keySet()) {
            if (!now.sessionMonths.containsKey(month)) {
                Files.deleteIfExists(this.sessionFile(month).toPath());
            }
        }
        this.writeMeta();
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
