package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Players oStats knows: identity, first and last seen, privacy settings. */
public interface PlayerRepository {

    CompletableFuture<Optional<PlayerRecord>> find(UUID id);

    /** Every known player (for name lookups and suggestions). */
    CompletableFuture<List<PlayerRecord>> findAll();

    /** Inserts or replaces each record (one transaction where the backend has them). */
    CompletableFuture<Void> saveAll(List<PlayerRecord> records);

    default CompletableFuture<Void> save(final PlayerRecord record) {
        return this.saveAll(List.of(record));
    }

    /** Inserts the records whose player isn't known yet and leaves known ones untouched. Returns how many were inserted. */
    CompletableFuture<Integer> insertMissing(List<PlayerRecord> records);

    CompletableFuture<Long> count();
}
