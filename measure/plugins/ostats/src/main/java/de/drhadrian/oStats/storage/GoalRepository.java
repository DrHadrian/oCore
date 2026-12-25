package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Community goals the server reached. A goal is reached once: adding it again changes nothing. */
public interface GoalRepository {

    CompletableFuture<List<GoalRecord>> all();

    /** Adds the goal unless it is stored already; true when it was new. */
    CompletableFuture<Boolean> add(GoalRecord record);

    CompletableFuture<Long> count();
}
