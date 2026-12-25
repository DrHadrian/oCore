package de.drhadrian.oStats.storage;

import java.util.UUID;

/**
 * The last vanilla value oStats read for a player's stat (its own copy of vanilla's counter). Growth
 * is counted from here, so a stat staff set or reset isn't caught up again from vanilla.
 */
public record VanillaRecord(UUID player, String stat, long value) {

    public VanillaRecord {
        StatKey.check(stat);
    }
}
