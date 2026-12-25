package de.drhadrian.oShops.storage;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** A placed shop as stored. Items are Paper's serialized item bytes. */
public record ShopRecord(
    UUID id, UUID owner, String ownerName, String type,
    UUID world, int x, int y, int z,
    @Nullable Integer extX, @Nullable Integer extY, @Nullable Integer extZ,
    byte @Nullable [] item, int amount, byte @Nullable [] currency, int price, long createdAt, boolean frozen
) {
}
