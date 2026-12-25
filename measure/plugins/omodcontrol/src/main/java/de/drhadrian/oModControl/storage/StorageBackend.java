package de.drhadrian.oModControl.storage;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Opens one storage backend and hands out its tables. Services only ever see {@link Table}s,
 * never which backend is active.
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

    /** The records of one type (any type in {@link RecordType#ALL}). */
    <R> Table<R> table(RecordType<R> type);

    /** The format/schema version this backend is at after opening. */
    int formatVersion();

    /** How long a trivial round trip takes (health check). */
    CompletableFuture<Duration> ping();

    /** Completes once every write queued before this call is done. */
    CompletableFuture<Void> flush();

    // ------------------------------------------------------------------ used by the storage migration

    default <R> CompletableFuture<Long> count(final RecordType<R> type) {
        return this.table(type).count();
    }

    default CompletableFuture<Long> countAll() {
        CompletableFuture<Long> total = CompletableFuture.completedFuture(0L);
        for (final RecordType<?> type : RecordType.ALL) {
            total = total.thenCombine(this.count(type), Long::sum);
        }
        return total;
    }

    default CompletableFuture<Boolean> isEmpty() {
        return this.countAll().thenApply(count -> count == 0);
    }

    /** Records ordered by key. During an import this reads the import's own data. */
    <R> CompletableFuture<List<R>> read(RecordType<R> type, int offset, int limit);

    /** Copies the current data somewhere safe before it is overwritten. Returns where it went. */
    CompletableFuture<String> backup(String reason);

    /** Starts replacing all data: everything is cleared, but nothing is final until {@link #commitImport}. */
    CompletableFuture<Void> beginImport();

    /** Adds records exactly as given. */
    <R> CompletableFuture<Void> importBatch(RecordType<R> type, List<R> records);

    CompletableFuture<Void> commitImport();

    /** Undoes everything since {@link #beginImport}. */
    CompletableFuture<Void> rollbackImport();

    /** Finishes queued writes and releases connections and threads. */
    @Override
    void close();
}
