package de.drhadrian.oGraves.storage;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Graves: active and expired ones (loaded on start), and finished ones (looted, restored or removed;
 * history, kept while {@code logging.history} is on, read on demand).
 */
public interface GraveRepository {

    /** Every grave, finished ones included (tests, migrations). */
    CompletableFuture<List<GraveRecord>> findAll();

    /** Active and expired graves, the ones loaded on start. */
    CompletableFuture<List<GraveRecord>> findLive();

    /** One grave by id, finished or not; null if there is none. */
    CompletableFuture<@Nullable GraveRecord> find(UUID graveId);

    /** A player's graves, finished or not, newest first. Pages start at 1. */
    CompletableFuture<List<GraveRecord>> ofOwner(UUID owner, int page, int pageSize);

    /** How many graves (finished or not) a player has. */
    CompletableFuture<Long> countOfOwner(UUID owner);

    /** Inserts or replaces the grave with this id. */
    CompletableFuture<Void> save(GraveRecord grave);

    CompletableFuture<Void> delete(UUID graveId);

    /** Deletes finished graves finished before {@code time} (epoch millis); returns how many. Active and expired graves stay. */
    CompletableFuture<Integer> deleteFinishedBefore(long time);

    CompletableFuture<Long> count();
}
