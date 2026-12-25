package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.SessionRecord;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongToIntFunction;

/**
 * Splits one session into active and AFK time. Called about once a second ({@link #tick}).
 *
 * <p>The rule: a stretch without activity counts as AFK once it reaches the AFK limit, and then the
 * <em>whole</em> stretch counts as AFK, not only the part after the limit. Until the limit is
 * reached the stretch is undecided; if the player does something before that, it counts as active.
 * So reading chat for a minute is active, standing at an AFK farm for an hour is an hour of AFK.
 *
 * <p>Time is booked to the day it happened on (in the configured time zone). A gap between two
 * ticks longer than {@link #MAX_STEP} (server frozen, machine suspended) counts only as that much.
 * Not thread-safe: global thread only.
 */
public final class PlaytimeTracker {

    /** The most one tick can count. */
    public static final long MAX_STEP = 60_000;

    private final UUID sessionId;
    private final UUID player;
    private final long started;
    private long lastTick;
    private boolean afk;
    private long sessionActive;
    private long sessionAfk;
    /** Idle time that isn't decided yet, per day. */
    private final Map<Integer, Long> undecided = new TreeMap<>();
    /** Decided time not handed out by {@link #drain()} yet: day to {active, afk}. */
    private final Map<Integer, long[]> unsaved = new TreeMap<>();

    public PlaytimeTracker(final UUID sessionId, final UUID player, final long started) {
        this.sessionId = sessionId;
        this.player = player;
        this.started = started;
        this.lastTick = started;
    }

    /**
     * Counts the time since the last tick.
     *
     * @param lastActivity epoch millis of the player's last own activity
     * @param afkMillis    the AFK limit
     * @param dayOf        epoch millis to day
     */
    public void tick(final long now, final long lastActivity, final long afkMillis, final LongToIntFunction dayOf) {
        final long previous = this.lastTick;
        if (now <= previous) {
            return; // clock went backwards or no time passed
        }
        this.lastTick = now;
        final long step = Math.min(MAX_STEP, now - previous);
        final int day = dayOf.applyAsInt(now);
        if (lastActivity >= previous) {
            // Did something during this step: the stretch before it was a pause, not AFK.
            this.decide(false);
            this.afk = false;
            this.add(day, step, false);
        } else if (this.afk) {
            this.add(day, step, true);
        } else {
            this.undecided.merge(day, step, Long::sum);
            if (now - lastActivity >= afkMillis) {
                this.afk = true;
                this.decide(true);
            }
        }
    }

    /** The session ends: counts the last bit and decides the open stretch (AFK only if it reached the limit). */
    public void finish(final long now, final long lastActivity, final long afkMillis, final LongToIntFunction dayOf) {
        this.tick(now, lastActivity, afkMillis, dayOf);
        this.decide(this.afk || this.lastTick - lastActivity >= afkMillis);
    }

    private void decide(final boolean asAfk) {
        for (final Map.Entry<Integer, Long> entry : this.undecided.entrySet()) {
            this.add(entry.getKey(), entry.getValue(), asAfk);
        }
        this.undecided.clear();
    }

    private void add(final int day, final long millis, final boolean asAfk) {
        final long[] amounts = this.unsaved.computeIfAbsent(day, d -> new long[2]);
        if (asAfk) {
            amounts[1] += millis;
            this.sessionAfk += millis;
        } else {
            amounts[0] += millis;
            this.sessionActive += millis;
        }
    }

    /** Decided time per day ({active, afk}) since the last drain; clears it. */
    public Map<Integer, long[]> drain() {
        final Map<Integer, long[]> out = new TreeMap<>(this.unsaved);
        this.unsaved.clear();
        return out;
    }

    /** The session as it stands now (undecided time isn't in it yet). */
    public SessionRecord session() {
        return new SessionRecord(this.sessionId, this.player, this.started, this.lastTick, this.sessionActive, this.sessionAfk);
    }

    public boolean afk() {
        return this.afk;
    }

    public long started() {
        return this.started;
    }

    public long sessionActive() {
        return this.sessionActive;
    }

    public long sessionAfk() {
        return this.sessionAfk;
    }

    /** Idle time not decided yet. */
    public long undecided() {
        return this.undecided.values().stream().mapToLong(Long::longValue).sum();
    }
}
