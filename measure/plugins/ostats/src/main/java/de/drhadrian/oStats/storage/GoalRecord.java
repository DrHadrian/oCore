package de.drhadrian.oStats.storage;

/**
 * A community goal the server reached together.
 *
 * @param goal    the goal's id from milestones.yml (same rules as milestone ids)
 * @param reached epoch millis it was reached, or {@link MilestoneRecord#BEFORE} when it was already reached when it was added
 */
public record GoalRecord(String goal, long reached) {

    public GoalRecord {
        if (goal == null || !MilestoneRecord.ID.matcher(goal).matches()) {
            throw new IllegalArgumentException("invalid goal id '" + goal + "'");
        }
        if (reached < 0) {
            throw new IllegalArgumentException("invalid time for goal " + goal);
        }
    }
}
