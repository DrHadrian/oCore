package de.drhadrian.oModControl.storage.yaml;

import de.drhadrian.oModControl.storage.Field;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageBackend;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageSettings;
import de.drhadrian.oModControl.storage.StorageThread;
import de.drhadrian.oModControl.storage.StorageType;
import de.drhadrian.oModControl.storage.Table;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Human-readable files in {@code plugins/oModControl/data/}: one file per data type
 * ({@code <table>.yml}, a list of entries with one key per field) and {@code meta.yml} with the
 * format version.
 *
 * <p>Everything is kept in memory; each change rewrites that type's file atomically (temp file,
 * then move). Entries this version can't read are kept exactly as they are and written back, so
 * nothing is lost on the next save.
 *
 * <p>YAML is meant for small servers: a type's whole file is rewritten on every change.
 */
public final class YamlBackend implements StorageBackend {

    public static final int FORMAT_VERSION = 1;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String META = "meta.yml";
    private static final String RECORDS = "records";
    /**
     * Key order of the SQL backends: field by field; texts and UUIDs (stored as text) by their
     * characters, numbers by value, false before true.
     */
    private static final Comparator<List<Object>> KEY_ORDER = (a, b) -> {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            final int c = compareValues(a.get(i), b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    };

    private static int compareValues(final Object a, final Object b) {
        if (a instanceof final Number x && b instanceof final Number y) {
            return Long.compare(x.longValue(), y.longValue());
        }
        if (a instanceof final Boolean x && b instanceof final Boolean y) {
            return Boolean.compare(x, y);
        }
        return a.toString().compareTo(b.toString());
    }

    private final Logger logger;
    private final StorageSettings settings;
    private final boolean readOnly;
    private final File folder;
    private final StorageThread thread;
    private final Map<RecordType<?>, YamlTable<?>> tables = new LinkedHashMap<>();
    /** Read-only open of a folder that doesn't exist yet: everything reads as empty. */
    private boolean missing;
    /** True between {@link #beginImport} and its commit or rollback: changes stay in memory. */
    private boolean importing;

    public YamlBackend(final StorageSettings settings, final Logger logger, final boolean readOnly) {
        this.settings = settings;
        this.logger = logger;
        this.readOnly = readOnly;
        this.folder = settings.yamlFolder();
        this.thread = new StorageThread("oModControl-Storage-yaml" + (readOnly ? "-read" : ""), logger);
        for (final RecordType<?> type : RecordType.ALL) {
            this.tables.put(type, new YamlTable<>(type));
        }
    }

    @Override
    public StorageType type() {
        return StorageType.YAML;
    }

    @Override
    public int formatVersion() {
        return FORMAT_VERSION;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> Table<R> table(final RecordType<R> type) {
        final YamlTable<?> table = this.tables.get(type);
        if (table == null) {
            throw new IllegalArgumentException(type + " is not listed in RecordType.ALL");
        }
        return (Table<R>) table;
    }

    @SuppressWarnings("unchecked")
    private <R> YamlTable<R> yamlTable(final RecordType<R> type) {
        return (YamlTable<R>) this.table(type);
    }

    // ------------------------------------------------------------------ files

    private static YamlConfiguration newDoc() {
        final YamlConfiguration doc = new YamlConfiguration();
        doc.options().width(100_000);
        return doc;
    }

    private File file(final String name) {
        return new File(this.folder, name);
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
            throw new StorageException("data/" + file.getName() + " can't be read (" + StorageException.reason(e)
                + "). Fix or restore the file, then reload.", e);
        }
        return doc;
    }

    private static void writeDoc(final File file, final YamlConfiguration doc) throws IOException {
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
            final File metaFile = this.file(META);
            final YamlConfiguration meta = this.readDoc(metaFile);
            final int found = meta.getInt("format-version", metaFile.isFile() ? 0 : -1);
            if (found > FORMAT_VERSION) {
                throw new StorageException("YAML storage has format version " + found + ", this oModControl knows up to " + FORMAT_VERSION
                    + ". Update oModControl or restore a backup; nothing was changed.");
            }
            for (final YamlTable<?> table : this.tables.values()) {
                table.load();
            }
            if (!this.readOnly && found < FORMAT_VERSION) {
                // Future upgrades go here: back up first (backupNow), then convert, then write the new version.
                final YamlConfiguration fresh = newDoc();
                fresh.set("format-version", FORMAT_VERSION);
                writeDoc(metaFile, fresh);
                if (found < 0) {
                    this.logger.info("Created new YAML storage in " + this.folder.getPath() + " (format version " + FORMAT_VERSION + ").");
                }
            }
        });
    }

    // ------------------------------------------------------------------ plumbing

    @FunctionalInterface
    private interface Work<T> {
        T get() throws Exception;
    }

    private <T> CompletableFuture<T> read(final String what, final Work<T> work) {
        return this.thread.supply(what, work::get);
    }

    private <T> CompletableFuture<T> write(final String what, final Work<T> work) {
        return this.thread.supply(what, () -> {
            if (this.readOnly) {
                throw new StorageException("YAML was opened read-only");
            }
            return work.get();
        });
    }

    @Override
    public CompletableFuture<Duration> ping() {
        return this.thread.supply("checking YAML", () -> {
            final long start = System.nanoTime();
            if (!this.missing && !this.folder.isDirectory()) {
                throw new StorageException("the folder " + this.folder.getPath() + " is gone");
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
        if (this.importing) {
            // The import was never committed: drop it, the files on disk are unchanged.
            this.thread.run("rolling back an unfinished import", () -> this.endImport(false));
        }
        this.thread.shutdown();
    }

    // ------------------------------------------------------------------ backups

    @Override
    public CompletableFuture<String> backup(final String reason) {
        return this.thread.supply("backing up YAML", () -> {
            if (this.missing || !this.folder.isDirectory()) {
                return "nothing to back up";
            }
            final Path target = new File(this.settings.dataFolder(), "backups/yaml-" + reason + "-" + LocalDateTime.now().format(STAMP)).toPath();
            final Path source = this.folder.toPath();
            try (Stream<Path> files = Files.walk(source)) {
                for (final Path path : files.toList()) {
                    final Path copy = target.resolve(source.relativize(path));
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copy);
                    } else {
                        Files.createDirectories(copy.getParent());
                        Files.copy(path, copy, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            this.logger.info("Backed up YAML to " + target + ".");
            return target.toString();
        });
    }

    // ------------------------------------------------------------------ migration

    @Override
    public <R> CompletableFuture<List<R>> read(final RecordType<R> type, final int offset, final int limit) {
        final YamlTable<R> table = this.yamlTable(type);
        return this.read("reading " + type, () -> {
            final List<R> all = new ArrayList<>(table.records.values());
            final int from = Math.min(all.size(), Math.max(0, offset));
            return List.copyOf(all.subList(from, Math.min(all.size(), from + Math.max(0, limit))));
        });
    }

    @Override
    public CompletableFuture<Void> beginImport() {
        return this.write("starting the import into YAML", () -> {
            if (this.importing) {
                throw new StorageException("an import is already running");
            }
            for (final YamlTable<?> table : this.tables.values()) {
                table.saveAside();
                table.records.clear();
                table.unreadable.clear();
            }
            this.importing = true;
            return null;
        });
    }

    @Override
    public <R> CompletableFuture<Void> importBatch(final RecordType<R> type, final List<R> records) {
        final List<R> copy = List.copyOf(records);
        final YamlTable<R> table = this.yamlTable(type);
        return this.write("importing " + copy.size() + " " + type, () -> {
            if (!this.importing) {
                throw new StorageException("no import is running");
            }
            for (final R record : copy) {
                if (table.records.putIfAbsent(table.keyOf(record), record) != null) {
                    throw new StorageException("the source has " + type + " entry " + type.key(record) + " twice");
                }
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> commitImport() {
        return this.write("finishing the import into YAML", () -> {
            this.endImport(true);
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> rollbackImport() {
        return this.thread.run("rolling back the import into YAML", () -> this.endImport(false));
    }

    private void endImport(final boolean commit) throws IOException {
        if (!this.importing) {
            return;
        }
        this.importing = false;
        if (commit) {
            for (final YamlTable<?> table : this.tables.values()) {
                table.save();
                table.dropAside();
            }
        } else {
            for (final YamlTable<?> table : this.tables.values()) {
                table.restoreAside();
            }
        }
    }

    // ------------------------------------------------------------------ tables

    /** The records of one type, in memory, with the file they are saved to. */
    private final class YamlTable<R> implements Table<R> {

        private final RecordType<R> recordType;
        private final File file;
        /** By key values, in the same order as the SQL backends (field by field), so files and reads have a stable order. */
        private final TreeMap<List<Object>, R> records = new TreeMap<>(KEY_ORDER);
        /** Entries this version can't read, kept as they are and written back. */
        private final List<Map<?, ?>> unreadable = new ArrayList<>();
        private @Nullable TreeMap<List<Object>, R> asideRecords;
        private @Nullable List<Map<?, ?>> asideUnreadable;

        YamlTable(final RecordType<R> recordType) {
            this.recordType = recordType;
            this.file = YamlBackend.this.file(recordType.table() + ".yml");
        }

        @Override
        public RecordType<R> type() {
            return this.recordType;
        }

        void load() throws StorageException {
            this.records.clear();
            this.unreadable.clear();
            final YamlConfiguration doc = YamlBackend.this.readDoc(this.file);
            final List<Field> fields = this.recordType.fields();
            for (final Map<?, ?> entry : doc.getMapList(RECORDS)) {
                final Object[] values = new Object[fields.size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = entry.get(fields.get(i).name());
                }
                try {
                    final R record = this.recordType.fromValues(values);
                    this.records.put(this.keyOf(record), record);
                } catch (final IllegalArgumentException e) {
                    this.unreadable.add(entry);
                    YamlBackend.this.logger.warn("Kept an unreadable entry in data/" + this.file.getName() + " as it is: " + e.getMessage());
                }
            }
        }

        void save() throws IOException {
            if (YamlBackend.this.importing) {
                return; // written by the commit
            }
            final List<Field> fields = this.recordType.fields();
            final List<Map<String, Object>> out = new ArrayList<>();
            for (final R record : this.records.values()) {
                final Object[] values = this.recordType.values(record);
                final Map<String, Object> entry = new LinkedHashMap<>();
                for (int i = 0; i < values.length; i++) {
                    if (values[i] != null) {
                        entry.put(fields.get(i).name(), values[i] instanceof java.util.UUID ? values[i].toString() : values[i]);
                    }
                }
                out.add(entry);
            }
            final List<Object> all = new ArrayList<>(out);
            all.addAll(this.unreadable);
            final YamlConfiguration doc = newDoc();
            doc.set(RECORDS, all);
            writeDoc(this.file, doc);
        }

        void saveAside() {
            this.asideRecords = new TreeMap<>(this.records);
            this.asideUnreadable = new ArrayList<>(this.unreadable);
        }

        void restoreAside() {
            if (this.asideRecords != null) {
                this.records.clear();
                this.records.putAll(this.asideRecords);
            }
            if (this.asideUnreadable != null) {
                this.unreadable.clear();
                this.unreadable.addAll(this.asideUnreadable);
            }
            this.dropAside();
        }

        void dropAside() {
            this.asideRecords = null;
            this.asideUnreadable = null;
        }

        private Stream<R> matching(final String field, final Object value) {
            final int index = this.recordType.index(field);
            final Object wanted = this.recordType.field(field).convert(value);
            return this.records.values().stream().filter(r -> Objects.equals(this.recordType.values(r)[index], wanted));
        }

        private List<Object> keyOf(final R record) {
            return List.of(this.recordType.keyOf(record));
        }

        @Override
        public CompletableFuture<Optional<R>> find(final Object... key) {
            final List<Object> checked = List.of(this.recordType.checkKey(key));
            return YamlBackend.this.read("reading " + this.recordType, () -> Optional.ofNullable(this.records.get(checked)));
        }

        @Override
        public CompletableFuture<List<R>> all() {
            return YamlBackend.this.read("reading " + this.recordType, () -> List.copyOf(this.records.values()));
        }

        @Override
        public CompletableFuture<List<R>> where(final String field, final Object value) {
            this.recordType.field(field).convert(value); // a wrong value type fails here, on the caller's thread
            return YamlBackend.this.read("reading " + this.recordType, () -> this.matching(field, value).toList());
        }

        @Override
        public CompletableFuture<List<R>> newest(final String timeField, final int offset, final int limit) {
            final int index = this.numberField(timeField);
            return YamlBackend.this.read("reading " + this.recordType, () -> this.records.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<List<Object>, R> e) -> number(this.recordType.values(e.getValue())[index])).reversed()
                    .thenComparing(Map.Entry::getKey, KEY_ORDER))
                .skip(Math.max(0, offset))
                .limit(Math.max(0, limit))
                .map(Map.Entry::getValue)
                .toList());
        }

        private int numberField(final String timeField) {
            final Field.Kind kind = this.recordType.field(timeField).kind();
            if (kind != Field.Kind.LONG && kind != Field.Kind.INT) {
                throw new IllegalArgumentException(timeField + " is not a number field");
            }
            return this.recordType.index(timeField);
        }

        private static long number(final @Nullable Object value) {
            return value == null ? Long.MIN_VALUE : ((Number) value).longValue();
        }

        @Override
        public CompletableFuture<Void> put(final R record) {
            return this.putAll(List.of(record));
        }

        @Override
        public CompletableFuture<Void> putAll(final List<R> records) {
            final List<R> copy = List.copyOf(records);
            final List<List<Object>> keys = copy.stream().map(this::keyOf).toList(); // a bad record fails here
            return YamlBackend.this.write("saving " + copy.size() + " " + this.recordType, () -> {
                for (int i = 0; i < copy.size(); i++) {
                    this.records.put(keys.get(i), copy.get(i));
                }
                if (!copy.isEmpty()) {
                    this.save();
                }
                return null;
            });
        }

        @Override
        public CompletableFuture<Integer> remove(final Object... key) {
            final List<Object> checked = List.of(this.recordType.checkKey(key));
            return YamlBackend.this.write("removing from " + this.recordType, () -> {
                if (this.records.remove(checked) == null) {
                    return 0;
                }
                this.save();
                return 1;
            });
        }

        @Override
        public CompletableFuture<Integer> removeWhere(final String field, final Object value) {
            this.recordType.field(field).convert(value);
            return YamlBackend.this.write("removing from " + this.recordType, () -> {
                final List<List<Object>> keys = this.matching(field, value).map(this::keyOf).toList();
                keys.forEach(this.records::remove);
                if (!keys.isEmpty()) {
                    this.save();
                }
                return keys.size();
            });
        }

        @Override
        public CompletableFuture<Integer> removeOlderThan(final String timeField, final long cutoff) {
            final int index = this.numberField(timeField);
            return YamlBackend.this.write("removing old " + this.recordType, () -> {
                final List<List<Object>> keys = this.records.entrySet().stream()
                    .filter(e -> number(this.recordType.values(e.getValue())[index]) < cutoff)
                    .map(Map.Entry::getKey)
                    .toList();
                keys.forEach(this.records::remove);
                if (!keys.isEmpty()) {
                    this.save();
                }
                return keys.size();
            });
        }

        @Override
        public CompletableFuture<Long> count() {
            return YamlBackend.this.read("counting " + this.recordType, () -> (long) this.records.size());
        }
    }
}
