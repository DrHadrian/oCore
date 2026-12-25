package de.drhadrian.oStats.storage;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Opens one storage backend and hands out its repositories. Services only ever see the
 * repositories, never which backend is active.
 *
 * <p>Every operation of a backend runs in order on one storage thread, so writes keep their order
 * and no game thread ever waits on I/O (except for the initial load).
 */
public interface StorageBackend extends AutoCloseable {

    StorageType type();

    /**
     * Connects, then creates or upgrades the storage format (with a backup first). Fails with a
     * {@link StorageException} naming the reason. A backend opened read-only never creates,
     * upgrades or writes anything; storage that doesn't exist yet reads as empty.
     */
    CompletableFuture<Void> open();

    PlayerRepository players();

    StatRepository stats();

    SessionRepository sessions();

    /** Players' personal settings. */
    SettingsRepository playerSettings();

    /** Milestones players reached. */
    MilestoneRepository milestones();

    /** Community goals the server reached. */
    GoalRepository goals();

    /** oStats' copy of the players' vanilla readings. */
    VanillaRepository vanilla();

    /**
     * Deletes the player's stat values, daily history, sessions and reached milestones (one
     * transaction where the backend has them). The player record, settings and vanilla readings stay.
     */
    CompletableFuture<Void> resetPlayer(java.util.UUID player);

    /** Deletes everything stored about the player (one transaction where the backend has them). */
    CompletableFuture<Void> removePlayer(java.util.UUID player);

    /** A value from the backend's own bookkeeping (not migrated), e.g. whether the vanilla import ran. */
    CompletableFuture<java.util.Optional<String>> meta(String name);

    CompletableFuture<Void> setMeta(String name, String value);

    /** The format/schema version this backend is at after opening. */
    int formatVersion();

    /** How long a trivial round trip takes (health check). */
    CompletableFuture<Duration> ping();

    /** Completes once every write queued before this call is done. */
    CompletableFuture<Void> flush();

    // ------------------------------------------------------------------ used by the storage migration

    <R> CompletableFuture<Long> count(RecordType<R> type);

    default CompletableFuture<Long> countAll() {
        CompletableFuture<Long> total = CompletableFuture.completedFuture(0L);
        for (final RecordType<?> type : RecordType.ALL) {
            final CompletableFuture<Long> one = this.count(type);
            total = total.thenCombine(one, Long::sum);
        }
        return total;
    }

    default CompletableFuture<Boolean> isEmpty() {
        return this.countAll().thenApply(count -> count == 0);
    }

    /** Records ordered by {@link RecordType#key} (numerically for log ids). During an import this reads the import's own data. */
    <R> CompletableFuture<List<R>> read(RecordType<R> type, int offset, int limit);

    /** Copies the current data somewhere safe before it is overwritten. Returns where it went. */
    CompletableFuture<String> backup(String reason);

    /** Starts replacing all data: everything is cleared, but nothing is final until {@link #commitImport}. */
    CompletableFuture<Void> beginImport();

    /** Adds records with their ids exactly as given. */
    <R> CompletableFuture<Void> importBatch(RecordType<R> type, List<R> records);

    CompletableFuture<Void> commitImport();

    /** Undoes everything since {@link #beginImport}. */
    CompletableFuture<Void> rollbackImport();

    /** Finishes queued writes and releases connections and threads. */
    @Override
    void close();
}
