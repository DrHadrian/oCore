package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** The session log: every time a player was online. */
public interface SessionRepository {

    /** Inserts or replaces the session (sessions are saved when they start and updated while they run). */
    CompletableFuture<Void> saveAll(List<SessionRecord> sessions);

    default CompletableFuture<Void> save(final SessionRecord session) {
        return this.saveAll(List.of(session));
    }

    /** The player's sessions, newest first. */
    CompletableFuture<List<SessionRecord>> ofPlayer(UUID player, int page, int pageSize);

    /** How many sessions the player has. */
    CompletableFuture<Long> countOf(UUID player);

    CompletableFuture<Long> count();
}
