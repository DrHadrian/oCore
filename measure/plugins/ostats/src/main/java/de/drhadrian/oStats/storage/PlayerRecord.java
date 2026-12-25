package de.drhadrian.oStats.storage;

import java.util.UUID;

/**
 * Everything oStats knows about a player apart from their stat values: identity, when they were
 * seen and the last day they played (for streaks). Their privacy switches are settings
 * ({@link SettingRecord}), so admins' defaults apply to everyone who didn't choose.
 *
 * @param id          the player's UUID
 * @param name        the name they had when last seen (display only)
 * @param firstSeen   epoch millis of their first join (from vanilla for imported players)
 * @param lastSeen    epoch millis they were last online
 * @param lastDay     the last day (epoch day in the configured time zone) they were online, or {@link #NO_DAY}
 */
public record PlayerRecord(UUID id, String name, long firstSeen, long lastSeen, int lastDay) {

    /** {@link #lastDay} of a player who was never online since oStats tracks them (e.g. only imported). */
    public static final int NO_DAY = -1;

    /** A new player as of now. */
    public static PlayerRecord fresh(final UUID id, final String name, final long now) {
        return new PlayerRecord(id, name, now, now, NO_DAY);
    }

    public PlayerRecord withName(final String newName) {
        return new PlayerRecord(this.id, newName, this.firstSeen, this.lastSeen, this.lastDay);
    }

    public PlayerRecord withLastSeen(final long when) {
        return new PlayerRecord(this.id, this.name, this.firstSeen, when, this.lastDay);
    }

    public PlayerRecord withFirstSeen(final long when) {
        return new PlayerRecord(this.id, this.name, when, this.lastSeen, this.lastDay);
    }

    public PlayerRecord withLastDay(final int day) {
        return new PlayerRecord(this.id, this.name, this.firstSeen, this.lastSeen, day);
    }
}
