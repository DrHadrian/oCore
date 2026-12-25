package de.drhadrian.oGraves.storage;

import java.util.UUID;

/**
 * One entry of the loot log: who took what from whose grave. {@code id} keeps the order; 0 for a
 * new record (the storage assigns it).
 *
 * @param kind  {@code owner}, {@code trusted}, {@code staff} (taken in the staff menu) or {@code restore}
 * @param items the items taken, encoded by {@code GraveItems}
 */
public record LootRecord(
    long id, UUID graveId, long time,
    UUID looter, String looterName, UUID owner, String ownerName,
    String kind, byte[] items, int itemCount, int xp,
    UUID world, int x, int y, int z
) {

    public LootRecord withId(final long newId) {
        return new LootRecord(newId, this.graveId, this.time, this.looter, this.looterName, this.owner, this.ownerName,
            this.kind, this.items, this.itemCount, this.xp, this.world, this.x, this.y, this.z);
    }
}
