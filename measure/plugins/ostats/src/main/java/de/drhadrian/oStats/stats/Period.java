package de.drhadrian.oStats.stats;

import java.util.Locale;

/** The periods a leaderboard or a compare can show. Weeks start on Monday, in the configured time zone. */
public enum Period {
    ALL_TIME,
    WEEK,
    MONTH;

    /** Name in config, commands and lang keys: {@code all-time}, {@code week}, {@code month}. */
    public String id() {
        return this.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** The first day (epoch day) the period covers, for daily history; not for {@link #ALL_TIME}. */
    public int firstDay(final int today) {
        return switch (this) {
            case WEEK -> Days.weekStart(today);
            case MONTH -> Days.monthStart(today);
            case ALL_TIME -> throw new IllegalStateException("all time has no first day");
        };
    }

    /** The next period in the GUI's period switch: all time, this week, this month, all time... */
    public Period next() {
        return values()[(this.ordinal() + 1) % values().length];
    }
}
