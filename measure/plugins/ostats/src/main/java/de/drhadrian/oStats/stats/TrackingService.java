package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.SessionRecord;
import de.drhadrian.oStats.storage.SettingRecord;
import de.drhadrian.oStats.storage.StatDelta;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.storage.VanillaRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Tracks the players who are online: their sessions, active and AFK time, days played and streaks,
 * their vanilla stats, death causes and the biomes and dimensions they visit, and writes it all to
 * the storage every few seconds ({@link #flushAll}).
 *
 * <p>Everything here runs on the global thread (Paper: main thread; Folia: global region); vanilla
 * values are read on each player's own thread. Storage work runs on the storage thread, in the order
 * it was queued, and results come back through {@code mainThread}. Stat values are only ever added
 * to (never read, changed and written back), and reads for showing a player first queue that
 * player's unsaved data, so what is shown always includes everything counted so far.
 *
 * <p>Vanilla stats are read from the player (a "snapshot") about once per save interval, a few
 * players per second rather than all at once, and only their growth is stored. The first snapshot
 * after a join also catches up what vanilla counted while oStats didn't see it (before oStats was
 * installed, or while a stat was switched off); that part counts as all-time only, not as today.
 *
 * <p>When the storage can't take writes (a migration runs, or it is locked), counted data stays
 * here and is written once it can. Players who left stay here too until their data is written.
 */
public final class TrackingService {

    /**
     * Told after a player's values changed: once when they are loaded ({@code grown} empty), then
     * after every save with what grew. Used by the milestones; global thread.
     */
    @FunctionalInterface
    public interface Progress {
        /**
         * @param totals  the player's values now (stored plus everything written since); don't keep it
         * @param grown   how much each stat grew with this save (empty right after loading)
         * @param silent  stats caught up from stored values since the last call: reaching something there isn't announced
         * @param reached the player's reached milestone ids; add to it what is reached now
         */
        void changed(UUID player, String name, Map<String, Long> totals, Map<String, Long> grown, Set<String> silent, Set<String> reached);
    }

    /** Reads a player's current vanilla values (null when the player isn't available). Only on the player's own thread. */
    @FunctionalInterface
    public interface VanillaSource {
        @Nullable Map<String, Long> read(UUID player);
    }

    /**
     * Where a player's own thread is (Folia: the thread of their region; Paper: the main thread).
     * Vanilla values are only read there.
     */
    public interface PlayerThreads {
        /** Runs everything on the calling thread (tests, a single-threaded server). */
        PlayerThreads SAME = new PlayerThreads() {
            @Override
            public boolean owns(final UUID player) {
                return true;
            }

            @Override
            public void run(final UUID player, final Runnable task, final Runnable gone) {
                task.run();
            }
        };

        /** Whether the calling thread is the player's own (the values can be read right away). */
        boolean owns(UUID player);

        /** Runs {@code task} on the player's own thread, or {@code gone} when they aren't online any more. */
        void run(UUID player, Runnable task, Runnable gone);
    }

    /** The settings players can change, with their allowed values. */
    public static final String DISTANCE_UNIT = "distance-unit";
    public static final List<String> DISTANCE_UNITS = List.of("km", "blocks");
    /** {@code true} while the player had {@code ostats.exclude} the last time they were online (kept for offline players). */
    public static final String EXCLUDE_PERMISSION = "exclude.permission";
    /** {@code true} when staff excluded the player from the leaderboards ({@code /profile exclude}). */
    public static final String EXCLUDE_STAFF = "exclude.staff";

    /** A player being tracked. */
    private static final class Tracked {
        final UUID id;
        final String name;
        final long firstPlayed;
        final PlaytimeTracker tracker;
        /** Null until loaded from the storage (or when the load failed; it is retried on the next save). */
        @Nullable PlayerRecord record;
        boolean dirty;
        boolean loading;
        long streak;
        long bestStreak;
        /** Stat changes not written yet (days, streaks, death causes, visits, vanilla growth). */
        final List<StatDelta> extra = new ArrayList<>();
        boolean finished;
        /**
         * oStats' copy of the player's last vanilla readings (stored, loaded with the player); growth
         * is counted from here. Readings of switched-off stats stay as they were.
         */
        Map<String, Long> vanillaBase = Map.of();
        /** Readings changed since the last save. */
        final Map<String, Long> vanillaChanged = new HashMap<>();
        /**
         * The config switches the last snapshot followed. Growth of a stat whose switch isn't here
         * (first snapshot of the session, switched back on) is booked as a catch-up: all-time only,
         * and milestones reached by it are granted silently.
         */
        Set<String> followed = Set.of();
        long lastSnapshot;
        /** A snapshot was asked for on the player's own thread and isn't back yet. */
        boolean reading;
        /** Biomes and dimensions (stat names) already counted for this player. */
        final Set<String> visited = new HashSet<>();
        /** Visits before the player was loaded; checked against the stored ones once loaded. */
        final Set<String> pendingVisits = new HashSet<>();
        Map<String, String> settings = Map.of();
        /** Whether the player has {@code ostats.exclude}, as seen on join or quit; stored once loaded. */
        @Nullable Boolean excludedByPermission;
        /** The stored values as loaded plus every change written since; null until loaded. */
        @Nullable Map<String, Long> totals;
        /** Changes written before the load finished (the load read them before they were written). */
        final Map<String, Long> unloadedGrowth = new HashMap<>();
        /** Stats caught up from stored values since the last progress call. */
        final Set<String> caughtUp = new HashSet<>();
        /** Milestone ids the player reached. */
        final Set<String> milestones = new HashSet<>();

        Tracked(final UUID id, final String name, final long firstPlayed, final PlaytimeTracker tracker) {
            this.id = id;
            this.name = name;
            this.firstPlayed = firstPlayed;
            this.tracker = tracker;
        }
    }

    /** What the next save writes. */
    private record Batch(List<PlayerRecord> players, List<PlayerRecord> newPlayers, List<StatDelta> deltas, List<SessionRecord> sessions,
                         List<VanillaRecord> vanilla) {
        boolean isEmpty() {
            return this.players.isEmpty() && this.newPlayers.isEmpty() && this.deltas.isEmpty() && this.sessions.isEmpty()
                && this.vanilla.isEmpty();
        }
    }

    private final StorageManager storage;
    private final Logger logger;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final VanillaSource vanilla;
    private final PlayerThreads playerThreads;
    private final ActivityClock activity;
    private final KnownPlayers known = new KnownPlayers();
    private final Days days;
    /** Read from other threads too (placeholders, leaderboards); replaced as a whole on reload. */
    private volatile PluginConfig config;
    private final Map<UUID, Tracked> online = new LinkedHashMap<>();
    /** Players who left and whose last data isn't written yet. */
    private final List<Tracked> departed = new ArrayList<>();
    /** Raised when the storage is reopened, so loads from the old one are ignored. */
    private int generation;
    private int failedSaves;
    private String lastSaveError = "";
    /** Told the name of every setting that was changed (the leaderboards drop their cache on privacy changes). */
    private java.util.function.Consumer<String> settingChanged = name -> { };
    private Progress progress = (player, name, totals, grown, silent, reached) -> { };

    public TrackingService(final StorageManager storage, final PluginConfig config, final Logger logger, final Executor mainThread,
                           final LongSupplier clock) {
        this(storage, config, logger, mainThread, clock, player -> null);
    }

    public TrackingService(final StorageManager storage, final PluginConfig config, final Logger logger, final Executor mainThread,
                           final LongSupplier clock, final VanillaSource vanilla) {
        this(storage, config, logger, mainThread, clock, vanilla, PlayerThreads.SAME);
    }

    /**
     * @param mainThread   runs a task on the thread that owns this service (Paper: main thread, Folia: global region)
     * @param playerThreads where each player's vanilla values may be read
     */
    public TrackingService(final StorageManager storage, final PluginConfig config, final Logger logger, final Executor mainThread,
                           final LongSupplier clock, final VanillaSource vanilla, final PlayerThreads playerThreads) {
        this.playerThreads = playerThreads;
        this.storage = storage;
        this.config = config;
        this.logger = logger;
        this.mainThread = mainThread;
        this.clock = clock;
        this.vanilla = vanilla;
        this.activity = new ActivityClock(clock);
        this.days = new Days(config.zone());
    }

    public ActivityClock activity() {
        return this.activity;
    }

    public KnownPlayers known() {
        return this.known;
    }

    public Days days() {
        return this.days;
    }

    public PluginConfig config() {
        return this.config;
    }

    public StorageManager storage() {
        return this.storage;
    }

    public Logger logger() {
        return this.logger;
    }

    /**
     * New config. Everything counted so far is written first; a stat switched back on catches up
     * from its stored vanilla reading with the next snapshot.
     */
    public void reload(final PluginConfig newConfig) {
        this.config = newConfig;
        this.days.zone(newConfig.zone());
        this.flushAll();
    }

    /** Whether a stored stat is counted and shown (its config switch is on; unknown names count). */
    public boolean enabled(final String statKey) {
        final String setting = StatCatalog.settingOf(statKey);
        return setting == null || this.config.enabled(setting);
    }

    public boolean isOnline(final UUID id) {
        return this.online.containsKey(id);
    }

    public int onlineCount() {
        return this.online.size();
    }

    /** Players who left recently and whose last data is still waiting to be written. */
    public int waitingCount() {
        return this.departed.size();
    }

    /** Saves that failed in a row (0 after a successful one). */
    public int failedSaves() {
        return this.failedSaves;
    }

    public String lastSaveError() {
        return this.lastSaveError;
    }

    // ================================================================== loading

    /** Loads every known player's name (blocking; on enable and after the storage changed). */
    public void loadKnown() {
        if (this.storage.locked()) {
            this.known.replaceAll(List.of());
            return;
        }
        try {
            this.known.replaceAll(this.storage.players().findAll().join());
        } catch (final RuntimeException e) {
            this.logger.error("Could not load the known players: " + StorageException.reason(e), e);
        }
    }

    /**
     * The storage was reopened (reload or switch): load the online players again from the new one.
     * Unsaved data stays and goes there. Nothing here waits for the storage: the known players are
     * read on the storage thread and taken over on the global thread.
     */
    public void storageChanged() {
        this.generation++;
        this.loadKnownLater();
        for (final Tracked t : this.online.values()) {
            this.known.update(t.id, t.name); // online players stay known even before the new storage has them
            t.record = null;
            t.loading = false;
            t.dirty = false;
            t.extra.clear();
            t.vanillaBase = Map.of();
            t.vanillaChanged.clear();
            t.followed = Set.of();
            t.lastSnapshot = 0;
            t.visited.clear();
            t.totals = null;
            t.unloadedGrowth.clear();
            t.caughtUp.clear();
            t.milestones.clear();
            this.load(t);
        }
    }

    private void loadKnownLater() {
        if (this.storage.locked()) {
            this.known.replaceAll(List.of());
            return;
        }
        final Set<UUID> token = this.known.startLoading();
        this.storage.players().findAll().whenCompleteAsync((all, error) -> {
            if (error != null) {
                this.logger.error("Could not load the known players: " + StorageException.reason(error), error);
                this.known.finishLoading(token, List.of());
            } else {
                this.known.finishLoading(token, all);
            }
        }, this.mainThread);
    }

    private record Loaded(Optional<PlayerRecord> record, Map<String, Long> totals, Map<String, String> settings, Set<String> milestones,
                          Map<String, Long> vanilla) {
    }

    private void load(final Tracked t) {
        if (this.storage.locked() || t.loading) {
            return;
        }
        t.loading = true;
        final int gen = this.generation;
        final CompletableFuture<Optional<PlayerRecord>> record = this.storage.players().find(t.id);
        final CompletableFuture<Map<String, Long>> totals = this.storage.stats().totals(t.id);
        final CompletableFuture<Map<String, String>> settings = this.storage.playerSettings().of(t.id);
        final CompletableFuture<List<MilestoneRecord>> milestones = this.storage.milestones().of(t.id);
        final CompletableFuture<Map<String, Long>> vanilla = this.storage.vanilla().of(t.id);
        CompletableFuture.allOf(record, totals, settings, milestones, vanilla).whenComplete((v, error) -> this.mainThread.execute(() -> {
            t.loading = false;
            if (gen != this.generation || t.finished && !this.departed.contains(t)) {
                return;
            }
            if (error != null) {
                this.logger.warn("Could not load " + t.name + " (" + t.id + "): " + StorageException.reason(error)
                    + ". Their time is still counted and the load is retried with the next save.");
                return;
            }
            final Set<String> reached = new HashSet<>();
            milestones.join().forEach(m -> reached.add(m.milestone()));
            this.loaded(t, new Loaded(record.join(), totals.join(), settings.join(), reached, vanilla.join()));
        }));
    }

    private void loaded(final Tracked t, final Loaded data) {
        final long now = this.clock.getAsLong();
        PlayerRecord record = data.record().orElse(null);
        if (record == null) {
            final long firstSeen = t.firstPlayed > 0 && t.firstPlayed <= now ? t.firstPlayed : t.tracker.started();
            record = PlayerRecord.fresh(t.id, t.name, firstSeen);
        }
        final Map<String, Long> values = data.totals();
        t.record = record.withName(t.name).withLastSeen(t.finished ? t.tracker.session().ended() : now);
        t.dirty = true;
        t.streak = values.getOrDefault(StatKeys.STREAK, 0L);
        t.bestStreak = values.getOrDefault(StatKeys.BEST_STREAK, 0L);
        // Readings taken before the load (none: snapshots wait for it) would be newer than the stored ones.
        t.vanillaBase = new HashMap<>(data.vanilla());
        t.settings = new HashMap<>(data.settings());
        t.visited.clear();
        for (final String key : values.keySet()) {
            if (key.startsWith(StatCatalog.BIOME) || key.startsWith(StatCatalog.DIMENSION)) {
                t.visited.add(key);
            }
        }
        for (final String pending : List.copyOf(t.pendingVisits)) {
            this.countVisit(t, pending);
        }
        t.pendingVisits.clear();
        this.syncExclusion(t);
        final Map<String, Long> live = new HashMap<>(values);
        t.unloadedGrowth.forEach((stat, amount) -> live.merge(stat, amount, Long::sum));
        t.unloadedGrowth.clear();
        t.totals = live;
        t.milestones.clear();
        t.milestones.addAll(data.milestones());
        this.progress.changed(t.id, t.name, live, Map.of(), Set.of(), t.milestones);
        this.markDay(t, this.days.dayOf(t.finished ? t.tracker.session().ended() : now));
    }

    // ================================================================== joining and leaving

    /**
     * A player joined.
     *
     * @param firstPlayed the server's first-join time for the player (0 if unknown), used for new players
     */
    public void join(final UUID id, final String name, final long firstPlayed) {
        final long now = this.clock.getAsLong();
        final Tracked existing = this.online.remove(id);
        if (existing != null) {
            this.finish(existing, now); // joined again without a quit (shouldn't happen): close the old session
        }
        this.activity.active(id);
        final Tracked t = new Tracked(id, name, firstPlayed, new PlaytimeTracker(UUID.randomUUID(), id, now));
        this.online.put(id, t);
        this.known.update(id, name);
        this.load(t);
    }

    /** A player left: their session ends, and its data is written with the next save (right away if possible). */
    public void quit(final UUID id) {
        final Tracked t = this.online.get(id);
        // The player is still there during the quit event: their values are read here if this is their thread.
        this.quit(id, t != null && this.playerThreads.owns(id) ? this.readVanilla(t) : null);
    }

    /**
     * A player left, with their vanilla values read on their own thread during the quit event (null:
     * not read; what grew since the last snapshot is caught up on the next join).
     */
    public void quit(final UUID id, final @Nullable Map<String, Long> readings) {
        final Tracked t = this.online.get(id);
        if (t == null) {
            return;
        }
        if (readings != null) {
            this.applySnapshot(t, readings, this.clock.getAsLong());
        }
        this.online.remove(id);
        this.finish(t, this.clock.getAsLong());
        this.activity.forget(id);
        this.flush(List.of(t));
    }

    private void finish(final Tracked t, final long now) {
        t.tracker.finish(now, this.activity.last(t.id, t.tracker.started()), this.config.afkMillis(), this.days::dayOf);
        t.finished = true;
        if (t.record != null) {
            t.record = t.record.withLastSeen(now);
            t.dirty = true;
        }
        this.departed.add(t);
    }

    // ================================================================== ticking

    /**
     * About once a second: counts the time since the last tick, starts a new day for players online
     * at midnight, and takes the vanilla snapshots that are due (spread out: each player about once
     * per save interval).
     */
    public void tick() {
        final long now = this.clock.getAsLong();
        final int today = this.days.dayOf(now);
        final long afk = this.config.afkMillis();
        for (final Tracked t : this.online.values()) {
            t.tracker.tick(now, this.activity.last(t.id, t.tracker.started()), afk, this.days::dayOf);
            if (t.record != null) {
                this.markDay(t, today);
            }
        }
        this.snapshotsDue(now);
    }

    private void snapshotsDue(final long now) {
        final long interval = this.config.saveSeconds() * 1_000L;
        final List<Tracked> due = new ArrayList<>();
        for (final Tracked t : this.online.values()) {
            if (t.record != null && now - t.lastSnapshot >= interval) {
                due.add(t);
            }
        }
        if (due.isEmpty()) {
            return;
        }
        // Enough per second that everyone gets one per interval, oldest first.
        final int perTick = Math.max(1, (int) Math.ceil(this.online.size() / (double) this.config.saveSeconds()));
        due.sort(Comparator.comparingLong(t -> t.lastSnapshot));
        for (int i = 0; i < due.size() && i < perTick; i++) {
            this.snapshot(due.get(i), now);
        }
    }

    /**
     * Reads the player's vanilla values and books their growth since the last snapshot. The values
     * are read on the player's own thread: right away when this is it, otherwise the snapshot is
     * booked once they arrive (the returned future completes on this service's thread then).
     */
    private CompletableFuture<Void> snapshot(final Tracked t, final long now) {
        if (t.record == null || t.finished) {
            return CompletableFuture.completedFuture(null);
        }
        t.lastSnapshot = now;
        if (this.playerThreads.owns(t.id)) {
            final Map<String, Long> readings = this.readVanilla(t);
            if (readings != null) {
                this.applySnapshot(t, readings, now);
            }
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> done = new CompletableFuture<>();
        if (t.reading) {
            return CompletableFuture.completedFuture(null); // one is on its way
        }
        t.reading = true;
        try {
            this.playerThreads.run(t.id, () -> {
                final Map<String, Long> readings = this.readVanilla(t);
                this.mainThread.execute(() -> {
                    t.reading = false;
                    if (readings != null && this.online.get(t.id) == t) {
                        this.applySnapshot(t, readings, this.clock.getAsLong());
                    }
                    done.complete(null);
                });
            }, () -> this.mainThread.execute(() -> {
                t.reading = false;
                done.complete(null);
            }));
        } catch (final RuntimeException e) {
            t.reading = false;
            this.logger.error("Could not ask for the vanilla stats of " + t.name + " (" + t.id + ")", e);
            return CompletableFuture.completedFuture(null);
        }
        return done;
    }

    /** The player's vanilla values, read now (only on the player's own thread); null when unavailable or failed. */
    private @Nullable Map<String, Long> readVanilla(final Tracked t) {
        try {
            return this.vanilla.read(t.id);
        } catch (final RuntimeException e) {
            this.logger.error("Could not read the vanilla stats of " + t.name + " (" + t.id + ")", e);
            return null;
        }
    }

    /** Books the growth of {@code readings} since the last snapshot. */
    private void applySnapshot(final Tracked t, final Map<String, Long> readings, final long now) {
        if (t.record == null || t.finished) {
            return;
        }
        t.lastSnapshot = Math.max(t.lastSnapshot, now);
        Map<String, Long> current = readings;
        // A switched-off stat drops out of the snapshot: neither counted nor its reading updated.
        current = new HashMap<>(current);
        current.keySet().removeIf(key -> !this.enabled(key));
        final int today = this.days.dayOf(now);
        final Map<String, Long> base = t.vanillaBase;
        final Map<String, Long> next = new HashMap<>(base);
        for (final Map.Entry<String, Long> entry : current.entrySet()) {
            final String key = entry.getKey();
            final long value = entry.getValue();
            final boolean catchUp = !t.followed.contains(switchOf(key));
            // A list entry without a reading yet was zero.
            final long before = base.getOrDefault(key, 0L);
            final long reading;
            if (StatCatalog.max(key)) {
                if (value > before) {
                    t.extra.add(new StatDelta(t.id, key, today, value - before, false));
                }
                reading = Math.max(value, before);
            } else {
                if (value > before) {
                    // A catch-up (first snapshot of the session, or a stat switched back on) is
                    // all-time only: vanilla doesn't say when it happened.
                    t.extra.add(new StatDelta(t.id, key, today, value - before, !catchUp && StatCatalog.daily(key)));
                    if (catchUp) {
                        t.caughtUp.add(key);
                    }
                }
                // A value that went down (vanilla stats reset) starts over from there, nothing is subtracted.
                reading = value;
            }
            if (reading != before || !base.containsKey(key)) {
                next.put(key, reading);
                t.vanillaChanged.put(key, reading);
            }
        }
        // List entries vanilla doesn't report any more are zero now (a reset stats file).
        for (final Map.Entry<String, Long> entry : base.entrySet()) {
            final String key = entry.getKey();
            if (!current.containsKey(key) && entry.getValue() != 0 && this.enabled(key) && !StatCatalog.max(key) && StatCatalog.get(key) == null) {
                next.put(key, 0L);
                t.vanillaChanged.put(key, 0L);
            }
        }
        final Set<String> followed = new HashSet<>();
        for (final String setting : StatCatalog.settings()) {
            if (this.config.enabled(setting)) {
                followed.add(setting);
            }
        }
        t.followed = followed;
        t.vanillaBase = next;
    }

    private static String switchOf(final String key) {
        final String setting = StatCatalog.settingOf(key);
        return setting == null ? key : setting;
    }

    /** The first time on a day: one more day played, and the streak goes on (or starts again). */
    private void markDay(final Tracked t, final int today) {
        final PlayerRecord record = t.record;
        if (record == null || record.lastDay() >= today) {
            return;
        }
        final long streak = record.lastDay() == today - 1 ? t.streak + 1 : 1;
        t.extra.add(new StatDelta(t.id, StatKeys.DAYS_PLAYED, today, 1, true));
        if (streak != t.streak) {
            t.extra.add(new StatDelta(t.id, StatKeys.STREAK, today, streak - t.streak, false));
        }
        if (streak > t.bestStreak) {
            t.extra.add(new StatDelta(t.id, StatKeys.BEST_STREAK, today, streak - t.bestStreak, false));
            t.bestStreak = streak;
        }
        t.streak = streak;
        t.record = record.withLastDay(today);
        t.dirty = true;
    }

    // ================================================================== events

    /** A tracked player died; {@code cause} is one of {@link StatCatalog#DEATH_CAUSES}. */
    public void died(final UUID id, final String cause) {
        final Tracked t = this.online.get(id);
        if (t == null || !StatCatalog.DEATH_CAUSES.contains(cause) || !this.config.enabled(StatCatalog.DEATH_CAUSES_SETTING)) {
            return;
        }
        t.extra.add(new StatDelta(id, StatCatalog.DEATHS_BY + cause, this.days.dayOf(this.clock.getAsLong()), 1, false));
    }

    /**
     * A tracked player is in a biome or dimension ({@code statKey} starts with
     * {@link StatCatalog#BIOME} or {@link StatCatalog#DIMENSION}); counted once per player.
     * Cheap when already counted: a set lookup.
     */
    public void visit(final UUID id, final String statKey) {
        final Tracked t = this.online.get(id);
        if (t == null || t.visited.contains(statKey) || !this.enabled(statKey)) {
            return;
        }
        if (t.record == null) {
            t.pendingVisits.add(statKey); // checked against the stored visits once loaded
            return;
        }
        this.countVisit(t, statKey);
    }

    private void countVisit(final Tracked t, final String statKey) {
        if (!t.visited.add(statKey)) {
            return;
        }
        final int today = this.days.dayOf(this.clock.getAsLong());
        final String count = statKey.startsWith(StatCatalog.BIOME) ? "explore.biomes" : "explore.dimensions";
        t.extra.add(new StatDelta(t.id, statKey, today, 1, false));
        t.extra.add(new StatDelta(t.id, count, today, 1, false));
    }

    /**
     * Counts what another plugin reported (oShops sales) for any player, online or offline. Written
     * right away, so a read queued after this sees it; an online player's live values follow and the
     * milestones are told ({@code silent}: reaching one isn't announced, e.g. for imported history).
     * Switched-off stats are dropped. Returns false (nothing counted) when the storage can't take writes.
     */
    public boolean count(final UUID id, final List<StatDelta> deltas, final boolean silent) {
        final List<StatDelta> counted = new ArrayList<>();
        for (final StatDelta delta : deltas) {
            if (delta.amount() != 0 && this.enabled(delta.stat())) {
                counted.add(delta);
            }
        }
        if (counted.isEmpty()) {
            return true;
        }
        if (!this.storage.writable()) {
            return false;
        }
        this.write(new Batch(List.of(), List.of(), counted, List.of(), List.of()));
        final Tracked t = this.online.get(id);
        if (t == null) {
            return true;
        }
        final Map<String, Long> grown = new HashMap<>();
        counted.forEach(delta -> grown.merge(delta.stat(), delta.amount(), Long::sum));
        final Map<String, Long> totals = t.totals;
        if (totals == null) {
            grown.forEach((stat, amount) -> t.unloadedGrowth.merge(stat, amount, Long::sum));
            return true;
        }
        grown.forEach((stat, amount) -> totals.merge(stat, amount, Long::sum));
        // Its own call, so the vanilla catch-ups waiting for the next save stay silent there.
        this.progress.changed(t.id, t.name, totals, grown, silent ? Set.copyOf(grown.keySet()) : Set.of(), t.milestones);
        return true;
    }

    /**
     * Sets a stat that follows other data (the shops a player owns, the number of customers) for any
     * player; an online player's live value follows, and when it grew the milestones are told
     * ({@code silent}: reaching one isn't announced). Returns false when the storage can't take writes.
     */
    public boolean setValue(final UUID id, final String stat, final long value, final boolean silent) {
        if (!this.enabled(stat)) {
            return true;
        }
        if (!this.storage.writable()) {
            return false;
        }
        this.storage.stats().set(id, stat, value).whenComplete((v, error) -> {
            if (error != null) {
                this.mainThread.execute(() -> {
                    this.failedSaves++;
                    this.lastSaveError = StorageException.reason(error);
                });
            }
        });
        final Tracked t = this.online.get(id);
        final long before = t == null || t.totals == null ? 0 : t.totals.getOrDefault(stat, 0L);
        this.statSet(id, stat, value);
        if (t != null && t.totals != null && value > before) {
            this.progress.changed(t.id, t.name, t.totals, Map.of(stat, value - before), silent ? Set.of(stat) : Set.of(), t.milestones);
        }
        return true;
    }

    // ================================================================== settings

    /** Whether the player is online and their data is loaded (their settings are known). */
    public boolean loaded(final UUID id) {
        final Tracked t = this.online.get(id);
        return t != null && t.record != null;
    }

    /** An online player's setting, or {@code def} when they never changed it. */
    public String setting(final UUID id, final String name, final String def) {
        final Tracked t = this.online.get(id);
        return t == null ? def : t.settings.getOrDefault(name, def);
    }

    /** An online player's stored settings (empty while not loaded, and for offline players). */
    public Map<String, String> settings(final UUID id) {
        final Tracked t = this.online.get(id);
        return t == null ? Map.of() : Map.copyOf(t.settings);
    }

    /**
     * Changes a player's setting and saves it; works for offline players too. Returns false
     * (nothing changed) when the storage can't take writes, or the player is online but not loaded
     * yet (their load would overwrite it).
     */
    public boolean setSetting(final UUID id, final String name, final String value) {
        final Tracked t = this.online.get(id);
        if (t != null && t.record == null || !this.storage.writable()) {
            return false;
        }
        final SettingRecord record = new SettingRecord(id, name, value);
        if (t != null) {
            t.settings.put(name, value);
        }
        this.storage.playerSettings().set(record).whenComplete((v, error) -> {
            if (error != null) {
                this.mainThread.execute(() -> {
                    this.failedSaves++;
                    this.lastSaveError = StorageException.reason(error);
                });
            }
        });
        this.settingChanged.accept(name);
        return true;
    }

    /** Called after a player's values changed (see {@link Progress}). */
    public void onProgress(final Progress listener) {
        this.progress = listener;
    }

    /** Called with the name of every changed setting. */
    public void onSettingChanged(final java.util.function.Consumer<String> listener) {
        this.settingChanged = listener;
    }

    /**
     * Whether an online player has {@code ostats.exclude} right now (on join and quit). It is stored,
     * so the leaderboards leave them out while they are offline too.
     */
    public void excludedByPermission(final UUID id, final boolean excluded) {
        final Tracked t = this.online.get(id);
        if (t == null) {
            return;
        }
        t.excludedByPermission = excluded;
        if (t.record != null) {
            this.syncExclusion(t);
        }
    }

    /** Stores the exclusion seen on join/quit if it differs from the stored one (nothing stored = not excluded). */
    private void syncExclusion(final Tracked t) {
        final Boolean excluded = t.excludedByPermission;
        if (excluded == null) {
            return;
        }
        final boolean stored = Boolean.parseBoolean(t.settings.get(EXCLUDE_PERMISSION));
        if (stored != excluded) {
            this.setSetting(t.id, EXCLUDE_PERMISSION, Boolean.toString(excluded));
        }
    }

    // ================================================================== staff changes

    /**
     * Staff set an online player's stat (already queued for writing, after this player's unsaved
     * data): the live values follow. Vanilla's own counter isn't touched; oStats counts its growth
     * from the last reading, so nothing is caught up again.
     */
    public void statSet(final UUID id, final String stat, final long value) {
        final Tracked t = this.online.get(id);
        if (t == null) {
            return;
        }
        t.extra.removeIf(delta -> delta.stat().equals(stat));
        if (t.totals != null) {
            t.totals.put(stat, value);
        }
        if (stat.equals(StatKeys.STREAK)) {
            t.streak = value;
        } else if (stat.equals(StatKeys.BEST_STREAK)) {
            t.bestStreak = value;
        }
    }

    /** Milestones staff took back from an online player (they can be reached again). */
    public void milestonesRemoved(final UUID id, final java.util.Collection<String> milestones) {
        final Tracked t = this.online.get(id);
        if (t != null) {
            t.milestones.removeAll(milestones);
        }
    }

    /**
     * Staff reset an online player (stats, history, sessions and milestones deleted, first joined
     * now): counting starts again from now. Unsaved data is dropped; the vanilla readings stay.
     */
    public void playerReset(final UUID id, final long now) {
        final Tracked t = this.online.get(id);
        if (t == null) {
            return;
        }
        this.startOver(t);
        if (t.record != null) {
            t.record = t.record.withFirstSeen(now).withLastDay(PlayerRecord.NO_DAY);
            t.dirty = true;
            this.markDay(t, this.days.dayOf(now));
        }
    }

    /**
     * Staff removed a player who is online: everything about them is gone and tracking starts
     * fresh from now, as a new player whose vanilla counters are already read (nothing caught up).
     * Offline players are only forgotten.
     */
    public void playerRemoved(final UUID id, final long now) {
        final Tracked t = this.online.get(id);
        if (t == null) {
            this.known.remove(id);
            return;
        }
        this.startOver(t);
        t.settings = new HashMap<>();
        // The readings were deleted with everything else: store them again, so a later join doesn't catch them up.
        t.vanillaChanged.putAll(t.vanillaBase);
        if (t.record != null) {
            t.record = PlayerRecord.fresh(t.id, t.name, now);
            t.dirty = true;
            this.markDay(t, this.days.dayOf(now));
        }
    }

    private void startOver(final Tracked t) {
        t.tracker.drain(); // unsaved time from before is dropped
        t.extra.clear();
        t.pendingVisits.clear();
        t.visited.clear();
        t.caughtUp.clear();
        t.milestones.clear();
        t.streak = 0;
        t.bestStreak = 0;
        if (t.totals != null) {
            t.totals.clear();
        }
        t.unloadedGrowth.clear();
    }

    // ================================================================== saving

    /** Writes everything counted so far (the regular save). */
    public void flushAll() {
        final List<Tracked> all = new ArrayList<>(this.departed);
        all.addAll(this.online.values());
        this.flush(all);
        for (final Tracked t : this.online.values()) {
            if (t.record == null) {
                this.load(t); // an earlier load failed or the storage was locked
            }
        }
    }

    /** Writes one player's counted data now, so a read queued after this sees it. */
    public void flushPlayer(final UUID id) {
        final List<Tracked> mine = new ArrayList<>();
        for (final Tracked t : this.departed) {
            if (t.id.equals(id)) {
                mine.add(t);
            }
        }
        final Tracked current = this.online.get(id);
        if (current != null) {
            mine.add(current);
        }
        this.flush(mine);
    }

    private void flush(final List<Tracked> which) {
        if (which.isEmpty() || !this.storage.writable()) {
            return; // keep everything until the storage takes writes again
        }
        final long now = this.clock.getAsLong();
        final List<PlayerRecord> players = new ArrayList<>();
        final List<PlayerRecord> newPlayers = new ArrayList<>();
        final List<StatDelta> deltas = new ArrayList<>();
        final List<SessionRecord> sessions = new ArrayList<>();
        final List<VanillaRecord> vanilla = new ArrayList<>();
        for (final Tracked t : which) {
            t.vanillaChanged.forEach((stat, value) -> vanilla.add(new VanillaRecord(t.id, stat, value)));
            t.vanillaChanged.clear();
            final List<StatDelta> mine = new ArrayList<>();
            for (final Map.Entry<Integer, long[]> day : t.tracker.drain().entrySet()) {
                final long[] amounts = day.getValue();
                if (amounts[0] > 0) {
                    mine.add(new StatDelta(t.id, StatKeys.PLAYTIME_ACTIVE, day.getKey(), amounts[0], true));
                }
                if (amounts[1] > 0) {
                    mine.add(new StatDelta(t.id, StatKeys.PLAYTIME_AFK, day.getKey(), amounts[1], true));
                }
            }
            mine.addAll(t.extra);
            t.extra.clear();
            // Switched-off stats are neither counted nor written; what is stored stays.
            mine.removeIf(delta -> !this.enabled(delta.stat()));
            deltas.addAll(mine);
            this.grew(t, mine);
            sessions.add(t.tracker.session());
            if (t.record != null) {
                if (!t.finished) {
                    t.record = t.record.withLastSeen(now);
                    t.dirty = true;
                }
                if (t.dirty) {
                    players.add(t.record);
                    t.dirty = false;
                }
            } else if (t.finished) {
                // Left before their data could be loaded: add them if unknown, never overwrite what is stored.
                final long firstSeen = t.firstPlayed > 0 && t.firstPlayed <= now ? t.firstPlayed : t.tracker.started();
                newPlayers.add(PlayerRecord.fresh(t.id, t.name, firstSeen).withLastSeen(t.tracker.session().ended()));
            }
        }
        this.departed.removeAll(which);
        this.write(new Batch(players, newPlayers, deltas, sessions, vanilla));
    }

    /** Adds what is written now to the player's live values and tells the milestones. */
    private void grew(final Tracked t, final List<StatDelta> written) {
        final Map<String, Long> grown = new HashMap<>();
        for (final StatDelta delta : written) {
            grown.merge(delta.stat(), delta.amount(), Long::sum);
        }
        final Map<String, Long> totals = t.totals;
        if (totals == null) {
            grown.forEach((stat, amount) -> t.unloadedGrowth.merge(stat, amount, Long::sum));
            return;
        }
        grown.forEach((stat, amount) -> totals.merge(stat, amount, Long::sum));
        this.progress.changed(t.id, t.name, totals, grown, Set.copyOf(t.caughtUp), t.milestones);
        t.caughtUp.clear();
    }

    private void write(final Batch batch) {
        if (batch.isEmpty()) {
            return;
        }
        final List<CompletableFuture<?>> writes = new ArrayList<>();
        if (!batch.newPlayers().isEmpty()) {
            writes.add(this.storage.players().insertMissing(batch.newPlayers()));
        }
        if (!batch.players().isEmpty()) {
            writes.add(this.storage.players().saveAll(batch.players()));
        }
        if (!batch.deltas().isEmpty()) {
            writes.add(this.storage.stats().add(batch.deltas()));
        }
        if (!batch.sessions().isEmpty()) {
            writes.add(this.storage.sessions().saveAll(batch.sessions()));
        }
        if (!batch.vanilla().isEmpty()) {
            writes.add(this.storage.vanilla().saveAll(batch.vanilla()));
        }
        CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).whenComplete((v, error) -> this.mainThread.execute(() -> {
            if (error == null) {
                this.failedSaves = 0;
                this.lastSaveError = "";
            } else {
                // The storage thread logged the details; what failed is lost (re-adding could count it twice).
                this.failedSaves++;
                this.lastSaveError = StorageException.reason(error);
            }
        }));
    }

    /** On disable: takes a last snapshot, ends every session and queues the last writes (the storage finishes them while closing). */
    public void shutdown() {
        final long now = this.clock.getAsLong();
        for (final Tracked t : List.copyOf(this.online.values())) {
            if (this.playerThreads.owns(t.id)) {
                // Elsewhere (Folia) the values can't be read now; what grew is caught up on the next join.
                final Map<String, Long> readings = this.readVanilla(t);
                if (readings != null) {
                    this.applySnapshot(t, readings, now);
                }
            }
            this.finish(t, now);
        }
        this.online.clear();
        if (!this.departed.isEmpty() && !this.storage.writable()) {
            this.logger.warn("The storage can't take writes (" + this.storage.state() + "), so the last unsaved data of "
                + this.departed.size() + " players is lost.");
        }
        this.flush(List.copyOf(this.departed));
        this.departed.clear();
    }

    /** Removes daily values older than {@code history.keep-days}. */
    public void pruneHistory() {
        if (!this.storage.writable()) {
            return;
        }
        final int keepFrom = this.days.dayOf(this.clock.getAsLong()) - this.config.keepDays() + 1;
        this.storage.stats().pruneDaily(keepFrom).thenAccept(removed -> {
            if (removed > 0) {
                this.logger.info("Removed " + removed + " daily values older than " + this.config.keepDays() + " days.");
            }
        });
    }

    // ================================================================== reading

    /**
     * A player's stats for showing them. Takes a fresh snapshot of an online player and queues their
     * unsaved data first, so the result includes everything counted until now. Fails when the
     * storage is locked.
     */
    public CompletableFuture<PlayerView> view(final UUID id) {
        return this.view(id, true);
    }

    /**
     * Like {@link #view(UUID)}; {@code snapshot} false skips reading the vanilla stats first (for
     * placeholders, which refresh often: vanilla growth then shows with the next regular snapshot).
     */
    public CompletableFuture<PlayerView> view(final UUID id, final boolean snapshot) {
        if (this.storage.locked()) {
            return CompletableFuture.failedFuture(new StorageException(this.storage.lockReason()));
        }
        final Tracked current = this.online.get(id);
        if (current != null && snapshot) {
            final CompletableFuture<Void> taken = this.snapshot(current, this.clock.getAsLong());
            if (!taken.isDone()) {
                // Read on the player's own thread first (Folia), then everything else here.
                return taken.thenComposeAsync(v -> this.view(id, false), this.mainThread);
            }
        }
        this.flushPlayer(id);
        final int today = this.days.dayOf(this.clock.getAsLong());
        final boolean isOnline = current != null;
        final CompletableFuture<Optional<PlayerRecord>> record = this.storage.players().find(id);
        final CompletableFuture<Map<String, Long>> totals = this.storage.stats().totals(id);
        final CompletableFuture<Map<String, Long>> week = this.storage.stats().sumsSince(id, Days.weekStart(today));
        final CompletableFuture<Map<String, Long>> month = this.storage.stats().sumsSince(id, Days.monthStart(today));
        final CompletableFuture<Long> sessions = this.storage.sessions().countOf(id);
        final CompletableFuture<Map<String, String>> settings = this.storage.playerSettings().of(id);
        final CompletableFuture<List<MilestoneRecord>> milestones = this.storage.milestones().of(id);
        return CompletableFuture.allOf(record, totals, week, month, sessions, settings, milestones).thenApply(v -> {
            final Map<String, Long> reached = new HashMap<>();
            milestones.join().forEach(m -> reached.put(m.milestone(), m.reached()));
            return new PlayerView(record.join().orElse(null), totals.join(), week.join(), month.join(), sessions.join(), isOnline, today,
                settings.join(), reached);
        });
    }

    /** One page of the player's sessions, newest first (unsaved data queued first, like {@link #view}). */
    public CompletableFuture<List<SessionRecord>> sessions(final UUID id, final int page, final int pageSize) {
        if (this.storage.locked()) {
            return CompletableFuture.failedFuture(new StorageException(this.storage.lockReason()));
        }
        this.flushPlayer(id);
        return this.storage.sessions().ofPlayer(id, page, pageSize);
    }
}
