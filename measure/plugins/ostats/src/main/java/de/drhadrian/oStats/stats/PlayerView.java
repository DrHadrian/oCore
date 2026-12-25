package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.PlayerRecord;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * A player's stats as read from the storage, for showing them.
 *
 * @param record   null if oStats has no data about the player
 * @param totals   all-time values by stat name
 * @param week     growth since Monday, by stat name (stats with daily history only)
 * @param month    growth since the first of the month, by stat name
 * @param sessions number of sessions in the log
 * @param online   the player is online right now
 * @param today    the current day (epoch day), for the streak
 * @param settings   the player's stored settings (privacy switches, distance unit, ...)
 * @param milestones the milestones the player reached: id to epoch millis ({@code 0}: reached before it could be seen)
 */
public record PlayerView(@Nullable PlayerRecord record, Map<String, Long> totals, Map<String, Long> week, Map<String, Long> month,
                         long sessions, boolean online, int today, Map<String, String> settings, Map<String, Long> milestones) {

    /** One entry of a list (a block, item or mob) with its value. */
    public record Entry(String id, long value) {
    }

    public PlayerView {
        totals = Map.copyOf(totals);
        week = Map.copyOf(week);
        month = Map.copyOf(month);
        settings = Map.copyOf(settings);
        milestones = Map.copyOf(milestones);
    }

    /** The value of a stat in a period: all-time, or the growth this week or month. The streak is the running one. */
    public long value(final String stat, final Period period) {
        if (stat.equals(StatKeys.STREAK)) {
            return this.currentStreak();
        }
        return switch (period) {
            case ALL_TIME -> this.total(stat);
            case WEEK -> this.week(stat);
            case MONTH -> this.month(stat);
        };
    }

    public long total(final String stat) {
        return this.totals.getOrDefault(stat, 0L);
    }

    public long week(final String stat) {
        return this.week.getOrDefault(stat, 0L);
    }

    public long month(final String stat) {
        return this.month.getOrDefault(stat, 0L);
    }

    /** The streak still running: it ends once a whole day was missed. */
    public long currentStreak() {
        if (this.record == null || this.record.lastDay() < this.today - 1) {
            return 0;
        }
        return this.total(StatKeys.STREAK);
    }

    /** AFK share of the time online (0 when there is none). */
    public double afkShare() {
        final long active = this.total(StatKeys.PLAYTIME_ACTIVE);
        final long afk = this.total(StatKeys.PLAYTIME_AFK);
        return active + afk == 0 ? 0 : (double) afk / (active + afk);
    }

    /**
     * The entries of a list ({@code mined.}, {@code killed.}, ... or {@code explore.biome.}) above
     * zero, highest first, ties by name. {@code id} is the part after the prefix.
     */
    public List<Entry> entries(final String prefix) {
        final List<Entry> out = new ArrayList<>();
        for (final Map.Entry<String, Long> e : this.totals.entrySet()) {
            if (e.getKey().startsWith(prefix) && e.getValue() > 0) {
                out.add(new Entry(e.getKey().substring(prefix.length()), e.getValue()));
            }
        }
        out.sort(Comparator.comparingLong(Entry::value).reversed().thenComparing(Entry::id));
        return out;
    }
}
