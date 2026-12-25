package de.drhadrian.oModControl.storage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * One kind of stored data: its fields, which of them form the key, and how a record turns into
 * field values and back. Every backend stores every type in {@link #ALL} the same way (an SQL
 * table, a YAML file), and the storage migration copies and verifies them, so a new data type only
 * needs a constant here, listed in {@link #ALL}.
 *
 * @param <R> the record class
 */
public final class RecordType<R> {

    // ------------------------------------------------------------------ every kind of data oModControl stores

    /** Settings the plugin changes itself while it runs (rule version, target Minecraft version, ...). */
    public static final RecordType<StateRecord> STATE = new RecordType<>("state values", "state",
        List.of(Field.id("name"), Field.text("value")), 1, List.of(),
        r -> new Object[]{r.name(), r.value()},
        v -> new StateRecord((String) v[0], (String) v[1]));

    /** Staff decisions about mods and packs. */
    public static final RecordType<RuleRecord> RULES = new RecordType<>("rules", "rules",
        List.of(Field.id("subject"), Field.text("name"), Field.id("decision"), Field.id("min_version").optional(), Field.number("min_published"),
            Field.number("grace_until"), Field.uuid("by_id").optional(), Field.id("by_name"), Field.number("changed")), 1, List.of(),
        r -> new Object[]{r.subject(), r.name(), r.decision(), r.minVersion(), r.minPublished(), r.graceUntil(), r.by(), r.byName(), r.changed()},
        v -> new RuleRecord((String) v[0], (String) v[1], (String) v[2], (String) v[3], (Long) v[4], (Long) v[5], (java.util.UUID) v[6],
            (String) v[7], (Long) v[8]));

    /** What Modrinth said about each file hash. */
    public static final RecordType<FileRecord> FILES = new RecordType<>("known files", "files",
        List.of(Field.id("sha512"), Field.bool("on_modrinth"), Field.id("project").optional(), Field.id("version").optional(),
            Field.id("version_number"), Field.id("version_type"), Field.number("published"), Field.id("mod_id"), Field.id("mod_version"),
            Field.id("file_name"),
            Field.number("checked")), 1, List.of(List.of("project")),
        r -> new Object[]{r.sha512(), r.onModrinth(), r.project(), r.version(), r.versionNumber(), r.versionType(), r.published(), r.modId(),
            r.modVersion(), r.fileName(), r.checked()},
        v -> new FileRecord((String) v[0], (Boolean) v[1], (String) v[2], (String) v[3], (String) v[4], (String) v[5], (Long) v[6],
            (String) v[7], (String) v[8], (String) v[9], (Long) v[10]));

    /** Names of Modrinth projects. */
    public static final RecordType<ProjectRecord> PROJECTS = new RecordType<>("projects", "projects",
        List.of(Field.id("id"), Field.id("slug"), Field.id("title"), Field.id("type"), Field.number("checked")), 1, List.of(),
        r -> new Object[]{r.id(), r.slug(), r.title(), r.type(), r.checked()},
        v -> new ProjectRecord((String) v[0], (String) v[1], (String) v[2], (String) v[3], (Long) v[4]));

    /** Which player was seen with which mod or pack. */
    public static final RecordType<SightingRecord> SIGHTINGS = new RecordType<>("sightings", "sightings",
        List.of(Field.id("subject"), Field.uuid("player"), Field.id("player_name"), Field.id("kind"), Field.id("mod_id"), Field.id("version"),
            Field.id("file_name"), Field.number("first_seen"), Field.number("last_seen")), 2, List.of(List.of("player"), List.of("last_seen")),
        r -> new Object[]{r.subject(), r.player(), r.playerName(), r.kind(), r.modId(), r.version(), r.fileName(), r.first(), r.last()},
        v -> new SightingRecord((String) v[0], (java.util.UUID) v[1], (String) v[2], (String) v[3], (String) v[4], (String) v[5], (String) v[6],
            (Long) v[7], (Long) v[8]));

    /** Each player's last check. */
    public static final RecordType<ReportRecord> REPORTS = new RecordType<>("reports", "reports",
        List.of(Field.uuid("player"), Field.id("name"), Field.number("checked_at"), Field.id("result"), Field.number("rule_version"),
            Field.id("companion"), Field.text("entries"), Field.text("actions")), 1, List.of(List.of("checked_at")),
        r -> new Object[]{r.player(), r.name(), r.at(), r.result(), r.ruleVersion(), r.companion(), r.entries(), r.actions()},
        v -> new ReportRecord((java.util.UUID) v[0], (String) v[1], (Long) v[2], (String) v[3], (Long) v[4], (String) v[5], (String) v[6],
            (String) v[7]));

    /** Logged staff actions ({@code /mods history}). */
    public static final RecordType<HistoryRecord> HISTORY = new RecordType<>("history entries", "history",
        List.of(Field.uuid("id"), Field.number("at"), Field.id("action"), Field.id("actor_name"), Field.uuid("actor_id").optional(),
            Field.id("target_name"), Field.uuid("target_id").optional(), Field.text("details")), 1, List.of(List.of("at")),
        r -> new Object[]{r.id(), r.at(), r.action(), r.actorName(), r.actorId(), r.targetName(), r.targetId(), r.details()},
        v -> new HistoryRecord((java.util.UUID) v[0], (Long) v[1], (String) v[2], (String) v[3], (java.util.UUID) v[4], (String) v[5],
            (java.util.UUID) v[6], (String) v[7]));

    /** Players who may join without being refused, until a time. */
    public static final RecordType<ExemptionRecord> EXEMPTIONS = new RecordType<>("exemptions", "exemptions",
        List.of(Field.uuid("player"), Field.id("name"), Field.number("until_at"), Field.uuid("by_id").optional(), Field.id("by_name"),
            Field.text("reason"), Field.number("created")), 1, List.of(),
        r -> new Object[]{r.player(), r.name(), r.until(), r.by(), r.byName(), r.reason(), r.created()},
        v -> new ExemptionRecord((java.util.UUID) v[0], (String) v[1], (Long) v[2], (java.util.UUID) v[3], (String) v[4], (String) v[5],
            (Long) v[6]));

    /** Players the mod check has seen (names for commands). */
    public static final RecordType<PlayerRecord> PLAYERS = new RecordType<>("players", "players",
        List.of(Field.uuid("id"), Field.id("name"), Field.number("last_check")), 1, List.of(List.of("name")),
        r -> new Object[]{r.id(), r.name(), r.lastCheck()},
        v -> new PlayerRecord((java.util.UUID) v[0], (String) v[1], (Long) v[2]));

    /** The server's modpack: one exact version per project. */
    public static final RecordType<PackFileRecord> PACK = new RecordType<>("pack files", "pack",
        List.of(Field.id("project"), Field.id("name"), Field.id("folder"), Field.id("version"), Field.id("version_number"), Field.text("file_name"),
            Field.text("url"), Field.id("sha1"), Field.id("sha512"), Field.number("size"), Field.id("client"), Field.bool("pinned"),
            Field.number("published")), 1, List.of(),
        r -> new Object[]{r.project(), r.name(), r.folder(), r.version(), r.versionNumber(), r.fileName(), r.url(), r.sha1(), r.sha512(), r.size(),
            r.client(), r.pinned(), r.published()},
        v -> new PackFileRecord((String) v[0], (String) v[1], (String) v[2], (String) v[3], (String) v[4], (String) v[5], (String) v[6],
            (String) v[7], (String) v[8], (Long) v[9], (String) v[10], (Boolean) v[11], (Long) v[12]));

    /** Earlier pack contents, for rollback. */
    public static final RecordType<PackSnapshotRecord> PACK_SNAPSHOTS = new RecordType<>("pack snapshots", "pack_snapshots",
        List.of(Field.id("pack_version"), Field.number("created"), Field.text("files")), 1, List.of(List.of("created")),
        r -> new Object[]{r.packVersion(), r.created(), r.files()},
        v -> new PackSnapshotRecord((String) v[0], (Long) v[1], (String) v[2]));

    /** Every data type, in migration order. */
    public static final List<RecordType<?>> ALL = List.of(STATE, RULES, FILES, PROJECTS, SIGHTINGS, REPORTS, HISTORY, EXEMPTIONS, PLAYERS, PACK,
        PACK_SNAPSHOTS);

    // ------------------------------------------------------------------

    private final String name;
    private final String table;
    private final List<Field> fields;
    private final int keyFields;
    private final List<List<String>> indexes;
    private final Function<R, Object[]> writer;
    private final Function<Object[], R> reader;

    /**
     * @param name      plain English name for logs and messages (plural, e.g. "rules")
     * @param table     SQL table name without prefix, and the YAML file name (lower case, {@code _})
     * @param fields    every field, the key fields first
     * @param keyFields how many of the first fields form the key
     * @param indexes   extra indexes (field names) for lookups by something other than the key
     * @param writer    the record's field values, in field order
     * @param reader    a record from field values in field order (already converted to the fields' types)
     */
    public RecordType(final String name, final String table, final List<Field> fields, final int keyFields, final List<List<String>> indexes,
                      final Function<R, Object[]> writer, final Function<Object[], R> reader) {
        if (!table.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("Table names are lower case with _: " + table);
        }
        if (keyFields < 1 || keyFields > fields.size()) {
            throw new IllegalArgumentException(table + ": the key needs between 1 and " + fields.size() + " fields");
        }
        for (int i = 0; i < keyFields; i++) {
            final Field field = fields.get(i);
            if (field.nullable() || field.kind() == Field.Kind.TEXT) {
                throw new IllegalArgumentException(table + ": key field " + field.name() + " must be a non-empty short value");
            }
        }
        final List<String> names = fields.stream().map(Field::name).toList();
        if (names.stream().distinct().count() != names.size()) {
            throw new IllegalArgumentException(table + ": field names must be unique");
        }
        for (final List<String> index : indexes) {
            for (final String field : index) {
                if (!names.contains(field)) {
                    throw new IllegalArgumentException(table + ": index on unknown field " + field);
                }
            }
        }
        this.name = name;
        this.table = table;
        this.fields = List.copyOf(fields);
        this.keyFields = keyFields;
        this.indexes = indexes.stream().map(List::copyOf).toList();
        this.writer = writer;
        this.reader = reader;
    }

    /** Plain English name for logs and messages. */
    public String name() {
        return this.name;
    }

    /** SQL table (without prefix) and YAML file name. */
    public String table() {
        return this.table;
    }

    public List<Field> fields() {
        return this.fields;
    }

    /** The key fields, in order. */
    public List<Field> keyFields() {
        return this.fields.subList(0, this.keyFields);
    }

    public List<List<String>> indexes() {
        return this.indexes;
    }

    /** The field with this name; throws for unknown names (a programming error). */
    public Field field(final String fieldName) {
        return this.fields.get(this.index(fieldName));
    }

    /** Position of a field. */
    public int index(final String fieldName) {
        for (int i = 0; i < this.fields.size(); i++) {
            if (this.fields.get(i).name().equals(fieldName)) {
                return i;
            }
        }
        throw new IllegalArgumentException(this.table + " has no field " + fieldName);
    }

    /**
     * The record's values in field order, checked: right count, right types, nothing empty that may
     * not be, ids not too long. A failing check is a bug in the record type, never in stored data.
     */
    public Object[] values(final R record) {
        final Object[] values = this.writer.apply(record);
        if (values.length != this.fields.size()) {
            throw new IllegalStateException(this.table + ": " + values.length + " values for " + this.fields.size() + " fields");
        }
        for (int i = 0; i < values.length; i++) {
            final Field field = this.fields.get(i);
            final Object value = values[i];
            if (value == null) {
                if (!field.nullable()) {
                    throw new IllegalArgumentException(this.table + "." + field.name() + " may not be empty");
                }
                continue;
            }
            if (!field.kind().javaType().isInstance(value)) {
                throw new IllegalStateException(this.table + "." + field.name() + " must be " + field.kind().javaType().getSimpleName()
                    + ", not " + value.getClass().getSimpleName());
            }
            if (field.kind() == Field.Kind.ID && ((String) value).length() > Field.MAX_ID) {
                throw new IllegalArgumentException(this.table + "." + field.name() + " is longer than " + Field.MAX_ID + " characters");
            }
        }
        return values;
    }

    /**
     * A record from stored values in field order. Values are converted to the field types first
     * ({@link Field#convert}); throws {@link IllegalArgumentException} for values that can't be read.
     */
    public R fromValues(final Object[] stored) {
        if (stored.length != this.fields.size()) {
            throw new IllegalArgumentException(this.table + ": " + stored.length + " values for " + this.fields.size() + " fields");
        }
        final Object[] values = new Object[stored.length];
        for (int i = 0; i < stored.length; i++) {
            final Field field = this.fields.get(i);
            if (stored[i] == null) {
                if (!field.nullable()) {
                    throw new IllegalArgumentException(field.name() + " is missing");
                }
                continue;
            }
            values[i] = field.convert(stored[i]);
        }
        return this.reader.apply(values);
    }

    /** The key values of a record, in key order. */
    public Object[] keyOf(final R record) {
        final Object[] values = this.values(record);
        final Object[] key = new Object[this.keyFields];
        System.arraycopy(values, 0, key, 0, this.keyFields);
        return key;
    }

    /** Converts key values given by a caller to the key fields' types (and checks their count). */
    public Object[] checkKey(final Object... key) {
        if (key.length != this.keyFields) {
            throw new IllegalArgumentException(this.table + " is keyed by " + this.keyFields + " values, not " + key.length);
        }
        final Object[] out = new Object[key.length];
        for (int i = 0; i < key.length; i++) {
            if (key[i] == null) {
                throw new IllegalArgumentException(this.table + ": key values may not be empty");
            }
            out[i] = this.fields.get(i).convert(key[i]);
        }
        return out;
    }

    /** The record's identity as text (key values joined), for maps and messages. */
    public String key(final R record) {
        return joinKey(this.keyOf(record));
    }

    /** Key values joined into one text that can't be confused (length-prefixed). */
    public static String joinKey(final Object... key) {
        return join(key);
    }

    /** SHA-256 over every field of the record. */
    public byte[] checksum(final R record) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(join(this.values(record)).getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /** Field names in order (for SQL column lists). */
    public List<String> fieldNames() {
        final List<String> out = new ArrayList<>();
        for (final Field field : this.fields) {
            out.add(field.name());
        }
        return Collections.unmodifiableList(out);
    }

    @Override
    public String toString() {
        return this.name;
    }

    /** Joins values with a separator that can't be confused with their content (length-prefixed). */
    private static String join(final Object... values) {
        final StringBuilder out = new StringBuilder();
        for (final Object value : values) {
            final String text = value == null ? "\u0000" : value.toString();
            out.append(text.length()).append(':').append(text).append('|');
        }
        return out.toString();
    }
}
