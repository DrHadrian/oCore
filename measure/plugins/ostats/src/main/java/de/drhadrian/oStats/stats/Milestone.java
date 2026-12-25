package de.drhadrian.oStats.stats;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/**
 * One milestone or community goal from milestones.yml.
 *
 * @param id        its id (stored once reached; never rename a milestone players reached)
 * @param type      the kind of milestone; {@link Type#COMMUNITY} for community goals
 * @param stat      the stat it counts
 * @param threshold the value to reach, in the stored unit (milliseconds, centimetres, ...)
 * @param everyone  shown on everyone's action bar instead of only the player's
 * @param icon      item id for the GUI ({@code minecraft:diamond}), null for the stat's own icon
 * @param enabled   its own switch
 */
public record Milestone(String id, Type type, String stat, long threshold, boolean everyone, @Nullable String icon, boolean enabled) {

    /** The kinds of milestones, each with its own switch. */
    public enum Type {
        /** Active playtime (AFK time never counts). */
        PLAYTIME(StatKeys.PLAYTIME_ACTIVE),
        /** Days played. */
        DAYS(StatKeys.DAYS_PLAYED),
        /** Days in a row (the best streak, so a milestone is reached once). */
        STREAKS(StatKeys.BEST_STREAK),
        /** Any stat with its own definition. */
        STATS(null),
        /** The whole server's total of a stat. */
        COMMUNITY(null);

        private final @Nullable String stat;

        Type(final @Nullable String stat) {
            this.stat = stat;
        }

        /** The stat this type always counts, or null when each milestone names its own. */
        public @Nullable String stat() {
            return this.stat;
        }

        /** Name in milestones.yml. */
        public String id() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        public static @Nullable Type parse(final String name) {
            for (final Type type : values()) {
                if (type.id().equalsIgnoreCase(name)) {
                    return type;
                }
            }
            return null;
        }
    }

    /**
     * How many stored units one unit in milestones.yml is: hours for durations, kilometres for
     * distances, hearts for damage, otherwise a plain count.
     */
    public static long factor(final StatUnit unit) {
        return switch (unit) {
            case COUNT -> 1;
            case DURATION -> 3_600_000L;
            case DISTANCE -> 100_000L;
            case DAMAGE -> 20;
        };
    }

    /** The unit name used in milestones.yml, for messages about it. */
    public static String unitName(final StatUnit unit) {
        return switch (unit) {
            case COUNT -> "a count";
            case DURATION -> "hours";
            case DISTANCE -> "kilometres";
            case DAMAGE -> "hearts";
        };
    }
}
