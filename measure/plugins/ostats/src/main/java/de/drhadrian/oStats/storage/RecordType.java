package de.drhadrian.oStats.storage;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.function.Function;

/**
 * One kind of stored data, as seen by the storage migration: how records are identified and what
 * their content checksum is. Every backend can count, read (ordered by {@link #key}) and import
 * every type in {@link #ALL}, so a new data type is migrated once it is listed here.
 */
public final class RecordType<R> {

    public static final RecordType<PlayerRecord> PLAYERS = new RecordType<>("players", r -> r.id().toString(), r -> join(
        r.id(), r.name(), r.firstSeen(), r.lastSeen(), r.lastDay()));

    public static final RecordType<StatRecord> STATS = new RecordType<>("stat values", r -> r.player() + "/" + r.stat(), r -> join(
        r.player(), r.stat(), r.value()));

    public static final RecordType<DailyRecord> DAILY = new RecordType<>("daily values", r -> r.player() + "/" + r.day() + "/" + r.stat(),
        r -> join(r.player(), r.day(), r.stat(), r.value()));

    public static final RecordType<SessionRecord> SESSIONS = new RecordType<>("sessions", r -> r.id().toString(), r -> join(
        r.id(), r.player(), r.started(), r.ended(), r.activeMillis(), r.afkMillis()));

    public static final RecordType<SettingRecord> SETTINGS = new RecordType<>("settings", r -> r.player() + "/" + r.name(), r -> join(
        r.player(), r.name(), r.value()));

    public static final RecordType<MilestoneRecord> MILESTONES = new RecordType<>("milestones", r -> r.player() + "/" + r.milestone(),
        r -> join(r.player(), r.milestone(), r.reached()));

    public static final RecordType<GoalRecord> GOALS = new RecordType<>("community goals", GoalRecord::goal, r -> join(r.goal(), r.reached()));

    public static final RecordType<VanillaRecord> VANILLA = new RecordType<>("vanilla readings", r -> r.player() + "/" + r.stat(),
        r -> join(r.player(), r.stat(), r.value()));

    /** Every data type, in migration order. */
    public static final List<RecordType<?>> ALL = List.of(PLAYERS, STATS, DAILY, SESSIONS, SETTINGS, MILESTONES, GOALS, VANILLA);

    private final String name;
    private final Function<R, String> key;
    private final Function<R, String> fingerprint;

    private RecordType(final String name, final Function<R, String> key, final Function<R, String> fingerprint) {
        this.name = name;
        this.key = key;
        this.fingerprint = fingerprint;
    }

    /** Plain English name for logs and messages. */
    public String name() {
        return this.name;
    }

    /** The record's identity (player id, player/stat, player/day/stat, session id or player/setting). */
    public String key(final R record) {
        return this.key.apply(record);
    }

    /** SHA-256 over every field of the record. */
    public byte[] checksum(final R record) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(this.fingerprint.apply(record).getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    @Override
    public String toString() {
        return this.name;
    }

    /** Joins fields with a separator that can't be confused with field content (length-prefixed). */
    private static String join(final @Nullable Object... fields) {
        final StringBuilder out = new StringBuilder();
        for (final Object field : fields) {
            final String text = field == null ? "\u0000" : field.toString();
            out.append(text.length()).append(':').append(text).append('|');
        }
        return out.toString();
    }
}
