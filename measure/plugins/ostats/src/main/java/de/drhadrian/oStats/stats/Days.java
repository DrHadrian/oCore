package de.drhadrian.oStats.stats;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

/**
 * Day arithmetic in the configured time zone. Days are epoch days ({@code 0} = 1970-01-01), weeks
 * start on Monday (ISO), months on their first day.
 */
public final class Days {

    private volatile ZoneId zone;

    public Days(final ZoneId zone) {
        this.zone = zone;
    }

    public ZoneId zone() {
        return this.zone;
    }

    public void zone(final ZoneId newZone) {
        this.zone = newZone;
    }

    /** The day an instant falls on, in the configured time zone. */
    public int dayOf(final long epochMillis) {
        return (int) Instant.ofEpochMilli(epochMillis).atZone(this.zone).toLocalDate().toEpochDay();
    }

    /** The Monday of the day's week. */
    public static int weekStart(final int day) {
        return (int) LocalDate.ofEpochDay(day).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay();
    }

    /** The first day of the day's month. */
    public static int monthStart(final int day) {
        return (int) LocalDate.ofEpochDay(day).withDayOfMonth(1).toEpochDay();
    }
}
