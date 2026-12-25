package de.drhadrian.oStats.storage;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Holds the active backend and the storage state. Services reach the repositories through here and
 * ask {@link #writable()} before changing data:
 * <ul>
 *   <li>{@link State#READY}: everything works.</li>
 *   <li>{@link State#LOCKED}: the configured backend couldn't be opened. Nothing falls back to
 *       another backend (that would split the data); features that need storage are off until the
 *       problem is fixed and the plugin is reloaded.</li>
 *   <li>{@link State#MIGRATING}: a storage migration runs; reads work, writes are refused.</li>
 * </ul>
 * Only touched from the global thread; a reload opens and closes backends on a background thread
 * ({@link #reopen}).
 */
public final class StorageManager {

    public enum State { READY, LOCKED, MIGRATING }

    private final Logger logger;
    private volatile @Nullable StorageBackend backend;
    private volatile @Nullable StorageSettings settings;
    private volatile State state = State.LOCKED;
    private volatile String lockReason = "storage not opened yet";

    /** The lock reason while a reload connects. */
    public static final String RECONNECTING = "reconnecting";

    /** A reopen connecting on the background thread; {@link #close()} calls it off. Guarded by {@link #handoff}. */
    private static final class Opening {
        private @Nullable StorageBackend created;
        private boolean cancelled;
    }

    private final Object handoff = new Object();
    private @Nullable Opening opening;
    private final List<Retiring> retiring = new ArrayList<>();
    private volatile @Nullable CompletableFuture<Boolean> reopening;
    private volatile Watcher watcher = Watcher.NONE;

    /**
     * Told about every write that changes what is stored about a player, when the write is queued
     * (a read queued after it sees it: the storage answers in order). The website publisher uses it
     * to find what changed.
     */
    public interface Watcher {
        Watcher NONE = new Watcher() {
            @Override
            public void player(final UUID player) {
            }

            @Override
            public void everything() {
            }
        };

        /** Something stored about this player changed. */
        void player(UUID player);

        /** The whole storage may have changed (another backend opened, a migration or an import). */
        void everything();
    }

    public StorageManager(final Logger logger) {
        this.logger = logger;
    }

    /** Sets who is told about writes ({@link Watcher#NONE}: nobody). */
    public void watch(final Watcher newWatcher) {
        this.watcher = newWatcher;
    }

    /** Tells the watcher the whole storage may have changed (after an import that writes to the backend directly). */
    public void changedEverything() {
        this.watcher.everything();
    }

    /**
     * Opens the configured backend and waits for it: only on enable, before players join (a reload
     * uses {@link #reopen}). Returns false and enters {@link State#LOCKED} if it can't.
     */
    public boolean open(final StorageSettings newSettings) {
        this.settings = newSettings;
        final StorageBackend created = StorageBackends.create(newSettings.type(), newSettings, this.logger, false);
        try {
            created.open().join();
        } catch (final CompletionException e) {
            created.close();
            this.failed(newSettings, e);
            return false;
        }
        this.use(created, newSettings);
        return true;
    }

    private void use(final StorageBackend created, final StorageSettings opened) {
        this.backend = created;
        this.state = State.READY;
        this.lockReason = "";
        this.watcher.everything();
        this.logger.info("Using " + opened.type().displayName() + " storage"
            + (opened.type() == StorageType.MYSQL ? " (" + opened.mysql().describe() + ")" : "") + ".");
    }

    private void failed(final StorageSettings tried, final Throwable error) {
        this.backend = null;
        this.state = State.LOCKED;
        this.lockReason = StorageException.reason(error);
        this.logger.error("Could not open " + tried.type().displayName() + " storage: " + this.lockReason
            + ". Stats are not tracked or shown until this is fixed and the plugin is reloaded. oStats does not fall back to"
            + " another storage type, that would split the data.");
    }

    /**
     * Reload, on the global thread: reconnects if the settings changed, the storage is locked, or
     * {@code force} is set (a migration replaced the active backend's data). The global thread never
     * waits for the database: the new backend is opened on {@code background}, and the old one is
     * flushed and closed there too.
     * <ul>
     *   <li>Another storage type: the old backend keeps working until the new one is open;
     *       then the new one takes over on the global thread and the old one finishes its queued
     *       writes and closes.</li>
     *   <li>The same type (other settings, or {@code force}): the old one is closed first, so two
     *       backends never write the same data. Until the new one is open the storage is locked
     *       ({@value #RECONNECTING}): reads and writes are refused meanwhile, as while it can't be
     *       opened.</li>
     *   <li>Locked before: locked ({@value #RECONNECTING}) until the new one is open.</li>
     * </ul>
     * The future completes on the global thread: true if a (re)open happened (also when it failed;
     * the storage is locked then), so the caller loads its data from the new backend; false if nothing
     * changed. One reopen runs at a time: a second one starts when the first is done, and compares
     * with what that one opened.
     */
    public CompletableFuture<Boolean> reopen(final StorageSettings newSettings, final boolean force, final Executor background,
                                             final Executor global) {
        final CompletableFuture<Boolean> running = this.reopening;
        final CompletableFuture<Boolean> next = running == null || running.isDone()
            ? this.reopenNow(newSettings, force, background, global)
            : running.handle((reopened, error) -> (Void) null).thenComposeAsync(v -> this.reopenNow(newSettings, force, background, global), global);
        this.reopening = next;
        return next;
    }

    /** True while a {@link #reopen} runs (a migration must not start then). */
    public boolean reopening() {
        final CompletableFuture<Boolean> running = this.reopening;
        return running != null && !running.isDone();
    }

    private CompletableFuture<Boolean> reopenNow(final StorageSettings newSettings, final boolean force, final Executor background,
                                                 final Executor global) {
        final StorageSettings current = this.settings;
        // Connected (also while writes are frozen: a migration, or a plugin loading its data) to the same place: nothing to do.
        if (!force && this.state != State.LOCKED && current != null && current.sameConnection(newSettings)) {
            this.settings = newSettings;
            return CompletableFuture.completedFuture(false);
        }
        final StorageBackend old = this.backend;
        // The same type may mean the same files or tables (YAML and SQLite always live in the data folder).
        final boolean sameData = old != null && old.type() == newSettings.type();
        this.settings = newSettings;
        final Opening opening = new Opening();
        synchronized (this.handoff) {
            this.opening = opening;
        }
        final CompletableFuture<Void> before;
        if (old == null || sameData) {
            this.backend = null;
            this.state = State.LOCKED;
            this.lockReason = RECONNECTING;
            before = old == null ? CompletableFuture.completedFuture(null) : this.retire(old, background);
        } else {
            before = CompletableFuture.completedFuture(null); // the old one keeps working until the new one is open
        }
        final CompletableFuture<StorageBackend> opened = before.handle((v, error) -> (Void) null).thenApplyAsync(v -> {
            final StorageBackend created = StorageBackends.create(newSettings.type(), newSettings, this.logger, false);
            try {
                created.open().join();
            } catch (final RuntimeException e) {
                created.close();
                throw e;
            }
            synchronized (this.handoff) {
                if (!opening.cancelled) {
                    opening.created = created;
                    return created;
                }
            }
            created.close(); // closed (disable) in the meantime
            throw new CancellationException("storage closed while connecting");
        }, background);
        return opened.handleAsync((created, error) -> {
            final @Nullable StorageBackend mine;
            final boolean calledOff;
            synchronized (this.handoff) {
                calledOff = opening.cancelled;
                mine = opening.created;
                opening.created = null;
                opening.cancelled = true;
                if (this.opening == opening) {
                    this.opening = null;
                }
            }
            if (calledOff) {
                return true; // closed in the meantime (that closed the old backend too): the storage stays closed
            }
            if (old != null && !sameData) {
                this.retire(old, background); // swapped out below: nothing queues new writes there after this
            }
            if (mine != null) {
                this.use(mine, newSettings);
            } else {
                this.failed(newSettings, error == null ? new IllegalStateException("nothing was opened") : error);
            }
            return true;
        }, global);
    }

    /** An old backend being closed after a reload; whoever claims it first closes it. */
    private static final class Retiring {
        private final StorageBackend backend;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        private Retiring(final StorageBackend backend) {
            this.backend = backend;
        }

        /** Closes it if nobody started yet; returns false if someone else did. */
        private boolean closeIfUnclaimed(final Logger logger) {
            if (!this.claimed.compareAndSet(false, true)) {
                return false;
            }
            try {
                this.backend.close();
            } catch (final RuntimeException e) {
                logger.error("Could not close the old storage", e);
            } finally {
                this.done.complete(null);
            }
            return true;
        }
    }

    /**
     * Closes a backend that is no longer active on {@code background}, which finishes its queued
     * writes first. {@link #close()} closes it itself if the background thread hasn't started yet
     * (a disabled plugin's tasks never run), and otherwise waits for it.
     */
    private CompletableFuture<Void> retire(final StorageBackend old, final Executor background) {
        final Retiring retiring = new Retiring(old);
        synchronized (this.handoff) {
            this.retiring.add(retiring);
        }
        retiring.done.whenComplete((v, error) -> {
            synchronized (this.handoff) {
                this.retiring.remove(retiring);
            }
        });
        try {
            background.execute(() -> retiring.closeIfUnclaimed(this.logger));
        } catch (final RuntimeException e) {
            retiring.closeIfUnclaimed(this.logger); // no background thread: close it here
        }
        return retiring.done;
    }

    /**
     * Stays locked without opening anything, e.g. when the settings can't be read. Nothing is tracked
     * or shown until the plugin is reloaded with valid settings.
     */
    public void lock(final String reason) {
        this.close();
        this.lockReason = reason;
        this.logger.error("Storage not opened: " + reason + ". Stats are not tracked or shown until this is fixed and the plugin"
            + " is reloaded.");
    }

    /**
     * Finishes queued writes and closes the backend, also waiting for old backends a reload is still
     * closing. A reopen still connecting is called off (what it opens is closed again).
     */
    public void close() {
        final List<Retiring> waiting;
        @Nullable StorageBackend connected = null;
        synchronized (this.handoff) {
            final Opening running = this.opening;
            if (running != null) {
                running.cancelled = true;
                connected = running.created;
                running.created = null;
                this.opening = null;
            }
            waiting = List.copyOf(this.retiring);
        }
        if (connected != null) {
            connected.close(); // a reopen had connected but not taken over yet
        }
        final StorageBackend open = this.backend;
        if (open != null) {
            open.close();
            this.backend = null;
        }
        for (final Retiring retiring : waiting) {
            if (!retiring.closeIfUnclaimed(this.logger)) {
                retiring.done.join(); // the background thread is closing it right now
            }
        }
        this.state = State.LOCKED;
        this.lockReason = "storage closed";
    }

    public State state() {
        return this.state;
    }

    /** Why the storage is locked (empty when it isn't). */
    public String lockReason() {
        return this.lockReason;
    }

    public boolean writable() {
        return this.state == State.READY;
    }

    public boolean locked() {
        return this.state == State.LOCKED;
    }

    /** The active settings, or null before the first open. */
    public @Nullable StorageSettings settings() {
        return this.settings;
    }

    /** The active backend. Throws when locked; check {@link #locked()} first. */
    public StorageBackend backend() {
        if (this.backend == null) {
            throw new IllegalStateException("Storage is locked: " + this.lockReason);
        }
        return this.backend;
    }

    /** Enters the migration write freeze. Only possible while ready. */
    public boolean freeze() {
        if (this.state != State.READY) {
            return false;
        }
        this.state = State.MIGRATING;
        return true;
    }

    public void unfreeze() {
        if (this.state == State.MIGRATING) {
            this.state = State.READY;
        }
    }

    public PlayerRepository players() {
        final PlayerRepository players = this.backend().players();
        final Watcher w = this.watcher;
        return new PlayerRepository() {
            @Override
            public CompletableFuture<java.util.Optional<PlayerRecord>> find(final UUID id) {
                return players.find(id);
            }

            @Override
            public CompletableFuture<List<PlayerRecord>> findAll() {
                return players.findAll();
            }

            @Override
            public CompletableFuture<Void> saveAll(final List<PlayerRecord> records) {
                final CompletableFuture<Void> out = players.saveAll(records);
                records.forEach(r -> w.player(r.id()));
                return out;
            }

            @Override
            public CompletableFuture<Integer> insertMissing(final List<PlayerRecord> records) {
                final CompletableFuture<Integer> out = players.insertMissing(records);
                records.forEach(r -> w.player(r.id()));
                return out;
            }

            @Override
            public CompletableFuture<Long> count() {
                return players.count();
            }
        };
    }

    public StatRepository stats() {
        final StatRepository stats = this.backend().stats();
        final Watcher w = this.watcher;
        return new StatRepository() {
            @Override
            public CompletableFuture<Void> add(final List<StatDelta> deltas) {
                final CompletableFuture<Void> out = stats.add(deltas);
                deltas.stream().map(StatDelta::player).distinct().forEach(w::player);
                return out;
            }

            @Override
            public CompletableFuture<java.util.Map<String, Long>> totals(final UUID player) {
                return stats.totals(player);
            }

            @Override
            public CompletableFuture<Long> sumSince(final UUID player, final String stat, final int fromDay) {
                return stats.sumSince(player, stat, fromDay);
            }

            @Override
            public CompletableFuture<java.util.Map<String, Long>> sumsSince(final UUID player, final int fromDay) {
                return stats.sumsSince(player, fromDay);
            }

            @Override
            public CompletableFuture<java.util.Map<UUID, Long>> valuesOf(final String stat) {
                return stats.valuesOf(stat);
            }

            @Override
            public CompletableFuture<java.util.Map<UUID, Long>> sumsOf(final String stat, final int fromDay) {
                return stats.sumsOf(stat, fromDay);
            }

            @Override
            public CompletableFuture<Void> set(final UUID player, final String stat, final long value) {
                final CompletableFuture<Void> out = stats.set(player, stat, value);
                w.player(player);
                return out;
            }

            @Override
            public CompletableFuture<List<DailyRecord>> dailyOf(final UUID player) {
                return stats.dailyOf(player);
            }

            @Override
            public CompletableFuture<Long> pruneDaily(final int beforeDay) {
                return stats.pruneDaily(beforeDay);
            }

            @Override
            public CompletableFuture<Long> count() {
                return stats.count();
            }
        };
    }

    public SessionRepository sessions() {
        return this.backend().sessions();
    }

    public SettingsRepository playerSettings() {
        final SettingsRepository settings = this.backend().playerSettings();
        final Watcher w = this.watcher;
        return new SettingsRepository() {
            @Override
            public CompletableFuture<java.util.Map<String, String>> of(final UUID player) {
                return settings.of(player);
            }

            @Override
            public CompletableFuture<java.util.Map<UUID, String>> valuesOf(final String name) {
                return settings.valuesOf(name);
            }

            @Override
            public CompletableFuture<Void> set(final SettingRecord setting) {
                final CompletableFuture<Void> out = settings.set(setting);
                w.player(setting.player());
                return out;
            }

            @Override
            public CompletableFuture<Long> count() {
                return settings.count();
            }
        };
    }

    public MilestoneRepository milestones() {
        final MilestoneRepository milestones = this.backend().milestones();
        final Watcher w = this.watcher;
        return new MilestoneRepository() {
            @Override
            public CompletableFuture<List<MilestoneRecord>> of(final UUID player) {
                return milestones.of(player);
            }

            @Override
            public CompletableFuture<Integer> add(final List<MilestoneRecord> records) {
                final CompletableFuture<Integer> out = milestones.add(records);
                records.stream().map(MilestoneRecord::player).distinct().forEach(w::player);
                return out;
            }

            @Override
            public CompletableFuture<Integer> remove(final UUID player, final List<String> ids) {
                final CompletableFuture<Integer> out = milestones.remove(player, ids);
                w.player(player);
                return out;
            }

            @Override
            public CompletableFuture<Long> count() {
                return milestones.count();
            }
        };
    }

    public GoalRepository goals() {
        return this.backend().goals();
    }

    public VanillaRepository vanilla() {
        return this.backend().vanilla();
    }

    /** Deletes the player's stats, history, sessions and milestones (staff reset); see {@link StorageBackend#resetPlayer}. */
    public CompletableFuture<Void> resetPlayer(final UUID player) {
        final CompletableFuture<Void> out = this.backend().resetPlayer(player);
        this.watcher.player(player);
        return out;
    }

    /** Deletes everything about the player (staff remove); see {@link StorageBackend#removePlayer}. */
    public CompletableFuture<Void> removePlayer(final UUID player) {
        final CompletableFuture<Void> out = this.backend().removePlayer(player);
        this.watcher.player(player);
        return out;
    }
}
