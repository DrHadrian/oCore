package de.drhadrian.oStats.storage;

import java.util.UUID;

/** One all-time stat value of a player, e.g. {@code playtime.active} = 3,600,000 (milliseconds). */
public record StatRecord(UUID player, String stat, long value) {

    public StatRecord {
        StatKey.check(stat);
    }
}
