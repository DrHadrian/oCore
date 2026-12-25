package de.drhadrian.oStats.storage;

import java.util.UUID;

/**
 * An amount to add to a player's stat. Deltas are added (never read, changed and written back), so
 * several writers can't overwrite each other.
 *
 * @param day   the day the amount belongs to (epoch day), for the daily history
 * @param daily also add it to the daily history (for stats with week/month views)
 */
public record StatDelta(UUID player, String stat, int day, long amount, boolean daily) {

    public StatDelta {
        StatKey.check(stat);
    }
}
