package de.drhadrian.oPACServerBridge.log;

import java.util.UUID;

/** Which history entries to find. */
public sealed interface HistoryQuery {

    /** Everything a player did, and everything done to their claims or settings. */
    record ByPlayer(UUID player) implements HistoryQuery {
    }

    /** Claims and unclaims whose area covers this chunk. */
    record At(String dimension, int chunkX, int chunkZ) implements HistoryQuery {
    }

    default boolean matches(HistoryEntry entry) {
        return switch (this) {
            case ByPlayer by -> entry.involves(by.player());
            case At at -> entry.covers(at.dimension(), at.chunkX(), at.chunkZ());
        };
    }
}
