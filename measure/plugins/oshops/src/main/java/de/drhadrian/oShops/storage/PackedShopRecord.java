package de.drhadrian.oShops.storage;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** A shop that staff picked up with the pickup command and that waits to be placed again. */
public record PackedShopRecord(
    UUID id, UUID owner, String ownerName, String type,
    byte @Nullable [] item, int amount, byte @Nullable [] currency, int price, long createdAt, boolean frozen,
    byte[] contents, long packedAt, String packedBy
) {
}
