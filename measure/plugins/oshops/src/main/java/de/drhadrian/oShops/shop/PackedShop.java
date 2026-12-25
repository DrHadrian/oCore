package de.drhadrian.oShops.shop;

import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * A shop that staff picked up with /shop pickup, with its settings and everything that was inside.
 * It lives in the database until the "Packed Shop" item is placed again, so losing the item loses nothing:
 * /shop packed can hand out a new one.
 */
public record PackedShop(
    UUID id,
    UUID owner,
    String ownerName,
    ShopType type,
    @Nullable ItemStack item,
    int amount,
    @Nullable ItemStack currency,
    int price,
    long createdAt,
    boolean frozen,
    byte[] contents,
    long packedAt,
    String packedBy
) {
}
