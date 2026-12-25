package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** oStats' copy of each player's last vanilla readings. */
public interface VanillaRepository {

    /** The player's last readings by stat (empty for players never read). */
    CompletableFuture<Map<String, Long>> of(UUID player);

    /** Inserts or replaces each reading (one transaction where the backend has them). */
    CompletableFuture<Void> saveAll(List<VanillaRecord> records);

    CompletableFuture<Long> count();
}
