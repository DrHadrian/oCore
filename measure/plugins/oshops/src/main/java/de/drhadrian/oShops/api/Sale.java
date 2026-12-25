package de.drhadrian.oShops.api;

import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * One purchase from the sales log (see {@link OShopsApi#sales}).
 *
 * @param item     what was sold, amount 1; null when it can't be read any more (e.g. an item a removed datapack added)
 * @param items    items sold in total
 * @param currency what was paid with, amount 1; null like {@code item}
 * @param price    currency items paid in total
 */
public record Sale(long id, long time, UUID shop, UUID owner, UUID buyer, String buyerName, @Nullable ItemStack item, int items,
                   @Nullable ItemStack currency, int price, int trades) {
}
