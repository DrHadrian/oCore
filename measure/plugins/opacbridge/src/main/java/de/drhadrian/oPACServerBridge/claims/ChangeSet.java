package de.drhadrian.oPACServerBridge.claims;

import java.util.List;
import java.util.UUID;

/**
 * A batch of changes to hand to a storage backend. Immutable, safe to pass to another thread.
 *
 * @param claims chunks whose owner changed; an owner of {@link #NIL} means the chunk is now unclaimed
 * @param owners owner display records to insert or replace (never deleted)
 */
public record ChangeSet(List<ClaimChange> claims, List<OwnerRow> owners) {
    public static final UUID NIL = new UUID(0L, 0L);

    public ChangeSet {
        claims = List.copyOf(claims);
        owners = List.copyOf(owners);
    }

    public boolean isEmpty() {
        return claims.isEmpty() && owners.isEmpty();
    }

    /** @param packed chunk position as packed by {@link ChunkPos#pack(int, int)} */
    public record ClaimChange(String dimension, long packed, UUID owner) {
    }

    public record OwnerRow(UUID id, String name, int color, String claimName) {
    }
}
