package de.drhadrian.oStats.storage;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A milestone a player reached.
 *
 * @param milestone the milestone's id from milestones.yml: lowercase letters, digits, {@code .} and {@code -}, at most 64 characters
 * @param reached   epoch millis it was reached, or {@link #BEFORE} when it was already reached before it could be seen
 *                  (first start, a milestone added later, vanilla stats from before oStats)
 */
public record MilestoneRecord(UUID player, String milestone, long reached) {

    /** {@link #reached} of a milestone granted silently: reached at some unknown time before. */
    public static final long BEFORE = 0;
    static final Pattern ID = Pattern.compile("[a-z0-9.-]{1,64}");

    public MilestoneRecord {
        if (milestone == null || !ID.matcher(milestone).matches()) {
            throw new IllegalArgumentException("invalid milestone id '" + milestone + "'");
        }
        if (reached < 0) {
            throw new IllegalArgumentException("invalid time for milestone " + milestone);
        }
    }

    /** Whether the id follows the rules (for validating milestones.yml). */
    public static boolean validId(final String id) {
        return id != null && ID.matcher(id).matches();
    }
}
