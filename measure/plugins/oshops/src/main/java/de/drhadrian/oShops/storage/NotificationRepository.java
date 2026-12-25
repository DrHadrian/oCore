package de.drhadrian.oShops.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Messages for players who were offline (e.g. "your shop ran out of stock"). */
public interface NotificationRepository {

    CompletableFuture<Void> add(UUID player, String message);

    /** Returns and deletes every pending message of the player, oldest first. */
    CompletableFuture<List<String>> take(UUID player);

    CompletableFuture<Long> count();
}
