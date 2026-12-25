package de.drhadrian.oStats.storage;

import java.util.UUID;

/**
 * How much a stat grew on one day, for the week and month views.
 *
 * @param day epoch day in the configured time zone
 */
public record DailyRecord(UUID player, int day, String stat, long value) {

    public DailyRecord {
        StatKey.check(stat);
    }
}
