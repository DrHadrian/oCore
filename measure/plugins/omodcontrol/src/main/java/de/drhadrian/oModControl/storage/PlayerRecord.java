package de.drhadrian.oModControl.storage;

import java.util.UUID;

/**
 * A player the mod check has seen, for finding players by name in commands (refused players never
 * joined, so the server itself may not know them).
 *
 * @param id        the player
 * @param name      their name at their last check
 * @param lastCheck when that was (epoch ms)
 */
public record PlayerRecord(UUID id, String name, long lastCheck) {
}
