package de.drhadrian.oShops.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/**
 * Fired after a purchase went through (items and payment already moved, the sale logged), on the
 * thread that owns the shop and the buyer (Paper: the main thread; Folia: their region's thread).
 * Only informs; it can't be cancelled. The values are the same as in the sales log, so
 * {@link OShopsApi#sales} and this event together never count a sale twice when split by
 * {@link #time()}.
 *
 * <p>Part of the oShops API (version {@value OShopsApi#VERSION}). Other plugins compile against a
 * copy of the {@code api} package; keep it unchanged and raise {@link OShopsApi#VERSION} on every
 * change.
 */
public final class ShopPurchaseEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final long time;
    private final UUID shop;
    private final UUID owner;
    private final String ownerName;
    private final Player buyer;
    private final ItemStack item;
    private final int items;
    private final ItemStack currency;
    private final int price;
    private final int trades;

    public ShopPurchaseEvent(final long time, final UUID shop, final UUID owner, final String ownerName, final Player buyer,
                             final ItemStack item, final int items, final ItemStack currency, final int price, final int trades) {
        this.time = time;
        this.shop = shop;
        this.owner = owner;
        this.ownerName = ownerName;
        this.buyer = buyer;
        this.item = item.asOne();
        this.items = items;
        this.currency = currency.asOne();
        this.price = price;
        this.trades = trades;
    }

    /** When it happened (epoch millis), as in the sales log. */
    public long time() {
        return this.time;
    }

    public UUID shop() {
        return this.shop;
    }

    /** The shop owner (the seller); may be offline. */
    public UUID owner() {
        return this.owner;
    }

    public String ownerName() {
        return this.ownerName;
    }

    public Player buyer() {
        return this.buyer;
    }

    /** What was sold, amount 1 (a copy). */
    public ItemStack item() {
        return this.item.clone();
    }

    /** Items sold in total. */
    public int items() {
        return this.items;
    }

    /** What was paid with, amount 1 (a copy). */
    public ItemStack currency() {
        return this.currency.clone();
    }

    /** Currency items paid in total. */
    public int price() {
        return this.price;
    }

    /** How many trades (each: the shop's amount for its price). */
    public int trades() {
        return this.trades;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
