package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Milestones players reached. A milestone is reached once: adding it again changes nothing. */
public interface MilestoneRepository {

    /** The player's reached milestones, by id. */
    CompletableFuture<List<MilestoneRecord>> of(UUID player);

    /** Adds the milestones not stored yet (one transaction where the backend has them); returns how many were new. */
    CompletableFuture<Integer> add(List<MilestoneRecord> records);

    /** Removes these milestones of the player (they can be reached again); returns how many were removed. */
    CompletableFuture<Integer> remove(UUID player, List<String> milestones);

    CompletableFuture<Long> count();
}
