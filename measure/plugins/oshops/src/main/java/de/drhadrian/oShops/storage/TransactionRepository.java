package de.drhadrian.oShops.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** The sales log. */
public interface TransactionRepository {

    /** Appends a purchase; the storage assigns its id. */
    CompletableFuture<Void> add(TransactionRecord transaction);

    /** What a shop owner sold, newest first. Pages start at 1. */
    CompletableFuture<List<TransactionRecord>> salesOf(UUID owner, int page, int pageSize);

    /** What a player bought, newest first. Pages start at 1. */
    CompletableFuture<List<TransactionRecord>> purchasesOf(UUID buyer, int page, int pageSize);

    /** What one shop sold, newest first. Pages start at 1. */
    CompletableFuture<List<TransactionRecord>> salesOfShop(UUID shopId, int page, int pageSize);

    /** Deletes every purchase older than {@code cutoff} (epoch millis, exclusive); returns how many. */
    CompletableFuture<Long> deleteOlderThan(long cutoff);

    CompletableFuture<Long> count();
}
