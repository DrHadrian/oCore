package de.drhadrian.oPACServerBridge.claims;

import java.util.UUID;

/**
 * Chunks (packed with {@link ChunkPos}) that share one owner.
 * An owner of {@code Protocol.NIL} means "these chunks are unclaimed".
 */
public record ClaimGroup(UUID owner, long[] chunks) {
}
