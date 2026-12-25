package de.drhadrian.oShops.shop;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * A player shop. It is changed on the thread of the region that owns its block (Paper: the main
 * thread), so a purchase and a change of its settings never interleave. Other threads (lists,
 * command suggestions, the API) may read it at any time: every field is volatile, and changes to
 * several fields are synchronized with each other. Such a reader may see the fields from just
 * before and just after a change; it only uses them for display, never to decide a purchase.
 */
public final class Shop {

    private final UUID id;
    private volatile UUID owner;
    private volatile String ownerName;
    private final ShopType type;
    private volatile BlockPos anchor;
    private volatile @Nullable BlockPos extension; // second half of a double chest
    private volatile @Nullable ItemStack item;     // template, amount 1
    private volatile int amount;                   // items per trade
    private volatile @Nullable ItemStack currency; // template, amount 1
    private volatile int price;                    // currency per trade
    private final long createdAt;
    private volatile boolean frozen;               // locked by staff: no buying, owner can't touch it

    // runtime-only state
    private volatile int revision;
    private volatile boolean lowStockNotified;
    private volatile boolean outOfStockNotified;
    private volatile boolean fullNotified;

    public Shop(final UUID id, final UUID owner, final String ownerName, final ShopType type, final BlockPos anchor, final long createdAt) {
        this.id = id;
        this.owner = owner;
        this.ownerName = ownerName;
        this.type = type;
        this.anchor = anchor;
        this.createdAt = createdAt;
    }

    public boolean isConfigured() {
        return this.item != null && this.currency != null && this.amount > 0 && this.price > 0;
    }

    public boolean isOwner(final Player player) {
        return this.owner.equals(player.getUniqueId());
    }

    public boolean occupies(final BlockPos pos) {
        return this.anchor.equals(pos) || pos.equals(this.extension);
    }

    /**
     * Where the floating displays are centered. For a double chest this is between both halves,
     * nudged a hair towards the anchor so the entities always live in the anchor's chunk.
     */
    public @Nullable Location displayBase() {
        final Location base = this.anchor.center();
        if (base == null) {
            return null;
        }
        if (this.extension != null) {
            final double dx = (this.extension.x() - this.anchor.x()) * 0.49;
            final double dz = (this.extension.z() - this.anchor.z()) * 0.49;
            base.add(dx, 0, dz);
        }
        return base;
    }

    public synchronized void configure(final ItemStack item, final int amount, final ItemStack currency, final int price) {
        this.item = item.asOne();
        this.amount = amount;
        this.currency = currency.asOne();
        this.price = price;
        this.revision++;
        this.lowStockNotified = false;
        this.outOfStockNotified = false;
        this.fullNotified = false;
    }

    public UUID id() { return this.id; }
    public UUID owner() { return this.owner; }
    public synchronized void owner(final UUID owner, final String ownerName) {
        this.owner = owner;
        this.ownerName = ownerName;
        this.revision++;
    }
    public boolean frozen() { return this.frozen; }
    public synchronized void frozen(final boolean frozen) { this.frozen = frozen; this.revision++; }
    public String ownerName() { return this.ownerName; }
    public void ownerName(final String ownerName) { this.ownerName = ownerName; }
    public ShopType type() { return this.type; }
    public BlockPos anchor() { return this.anchor; }
    public synchronized void anchor(final BlockPos anchor) { this.anchor = anchor; this.revision++; }
    public @Nullable BlockPos extension() { return this.extension; }
    public synchronized void extension(final @Nullable BlockPos extension) { this.extension = extension; this.revision++; }
    public @Nullable ItemStack item() { return this.item == null ? null : this.item.clone(); }
    public int amount() { return this.amount; }
    public @Nullable ItemStack currency() { return this.currency == null ? null : this.currency.clone(); }
    public int price() { return this.price; }
    public long createdAt() { return this.createdAt; }
    public int revision() { return this.revision; }

    /** Used only when loading from the database. */
    public synchronized void load(final @Nullable ItemStack item, final int amount, final @Nullable ItemStack currency, final int price, final @Nullable BlockPos extension) {
        this.item = item == null ? null : item.asOne();
        this.amount = amount;
        this.currency = currency == null ? null : currency.asOne();
        this.price = price;
        this.extension = extension;
    }

    public boolean lowStockNotified() { return this.lowStockNotified; }
    public void lowStockNotified(final boolean value) { this.lowStockNotified = value; }
    public boolean outOfStockNotified() { return this.outOfStockNotified; }
    public void outOfStockNotified(final boolean value) { this.outOfStockNotified = value; }
    public boolean fullNotified() { return this.fullNotified; }
    public void fullNotified(final boolean value) { this.fullNotified = value; }
}
