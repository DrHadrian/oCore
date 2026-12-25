package de.drhadrian.oShops.storage;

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

    ShopRepository shops();

    PackedShopRepository packedShops();

    TransactionRepository transactions();

    NotificationRepository notifications();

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
