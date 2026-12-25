package de.drhadrian.oModControl.storage;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The stored records of one {@link RecordType}. Every method is asynchronous and runs in order on
 * the backend's storage thread, so writes keep their order and no game thread waits on I/O.
 * Futures complete on that storage thread: continue on a named thread
 * ({@code thenAcceptAsync(..., threads.global())}).
 *
 * <p>Key values are given in key-field order and converted to the fields' types.
 */
public interface Table<R> {

    RecordType<R> type();

    CompletableFuture<Optional<R>> find(Object... key);

    /** Every record, ordered by key. */
    CompletableFuture<List<R>> all();

    /** Records whose field has exactly this value, ordered by key. */
    CompletableFuture<List<R>> where(String field, Object value);

    /** A page of records, newest first by a number field (time), then by key. */
    CompletableFuture<List<R>> newest(String timeField, int offset, int limit);

    /** Inserts or replaces the record with the same key. */
    CompletableFuture<Void> put(R record);

    /** {@link #put} for many records, in one transaction where the backend has them. */
    CompletableFuture<Void> putAll(List<R> records);

    /** Removes the record with this key; completes with how many were removed (0 or 1). */
    CompletableFuture<Integer> remove(Object... key);

    /** Removes every record whose field has this value; completes with how many were removed. */
    CompletableFuture<Integer> removeWhere(String field, Object value);

    /** Removes every record whose number field is below {@code cutoff}; completes with how many were removed. */
    CompletableFuture<Integer> removeOlderThan(String timeField, long cutoff);

    CompletableFuture<Long> count();
}
