package de.drhadrian.oGraves.grave;

import org.jspecify.annotations.Nullable;

/** Where a grave is in its life. */
public enum GraveState {
    /** In the world; the owner and trusted players can loot it until it expires. */
    ACTIVE("active"),
    /** Its time ran out: the tombstone is gone, the items are kept for staff ({@code /grave restore}). */
    EXPIRED("expired"),
    /** Emptied by the owner, a trusted player or staff. Only history from here on. */
    LOOTED("looted"),
    /** Given back by staff ({@code /grave restore}). Only history from here on. */
    RESTORED("restored"),
    /** Deleted by staff ({@code /grave remove}, {@code purge}, {@code cleanup}). Only history from here on. */
    REMOVED("removed");

    private final String id;

    GraveState(final String id) {
        this.id = id;
    }

    /** Looted, restored or removed: gone from the world, kept only as history. */
    public boolean finished() {
        return this == LOOTED || this == RESTORED || this == REMOVED;
    }

    /** The stored name. */
    public String id() {
        return this.id;
    }

    public static @Nullable GraveState fromId(final String id) {
        for (final GraveState state : values()) {
            if (state.id.equals(id)) {
                return state;
            }
        }
        return null;
    }
}
