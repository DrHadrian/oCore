package de.drhadrian.oStats.storage;

import java.util.UUID;

/**
 * One time a player was online. Saved when it starts and updated while it runs, so a crash loses at
 * most the last save interval.
 *
 * @param ended        epoch millis of the last update (the quit time once the session is over)
 * @param activeMillis time the player was active
 * @param afkMillis    time the player was AFK
 */
public record SessionRecord(UUID id, UUID player, long started, long ended, long activeMillis, long afkMillis) {
}
