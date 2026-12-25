package de.drhadrian.oShops.shop;

import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.api.ShopPurchaseEvent;
import de.drhadrian.oShops.command.Permissions;
import de.drhadrian.oShops.config.PluginConfig;
import de.drhadrian.oShops.display.DisplayManager;
import de.drhadrian.oShops.log.ActionLog;
import de.drhadrian.oShops.log.BlockLog;
import de.drhadrian.oShops.storage.PackedShopRecord;
import de.drhadrian.oShops.storage.ShopRecord;
import de.drhadrian.oShops.storage.StorageManager;
import de.drhadrian.oShops.storage.TransactionRecord;
import de.drhadrian.oShops.text.ItemNames;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Texts;
import de.drhadrian.oShops.ui.Sounds;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.TileState;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * All shop logic.
 * <p>
 * Threads (Paper and Folia): a shop belongs to the thread of the region that owns its block (Paper:
 * the main thread). Its blocks, its container, its displays and its settings are only touched
 * there, which is what makes trades atomic: a trade is checked and applied within one tick of that
 * thread, so two clicks can never interleave. Methods that change a shop from elsewhere (staff
 * commands, the console, a player who joins) hand the work to the shop's thread
 * ({@link #onShopThread}). The registry and the packed shops are shared, thread-safe maps.
 */
public final class ShopService {

    private final Plugin plugin;
    private final Threads threads;
    private final Logger logger;
    private final Texts texts;
    private final StorageManager storage;
    /** Hidden tag on shop containers, so they stay protected even when the storage is locked. */
    private final NamespacedKey markerKey;
    private final ShopRegistry registry;
    private final DisplayManager displays;
    private final ShopItems items;
    private final ItemNames names;
    private final Map<UUID, PackedShop> packed = new ConcurrentHashMap<>(); // any thread; remove() decides who places it
    /** Shops whose stored item couldn't be read on load, and rows skipped for an unknown type (integrity check). */
    private final Set<UUID> unreadable = ConcurrentHashMap.newKeySet();
    private volatile int skippedRows;
    private volatile PluginConfig config;
    /** Where purchases and pickups are logged for staff (CoreProtect, or nothing); replaced on reload. */
    private volatile BlockLog blockLog = BlockLog.NONE;
    /** The action log files; null until Main sets it (and in plain unit tests). */
    private volatile @Nullable ActionLog actions;

    public ShopService(final Plugin plugin, final Threads threads, final Texts texts, final PluginConfig config, final StorageManager storage,
                       final ShopRegistry registry, final DisplayManager displays, final ShopItems items, final ItemNames names) {
        this.plugin = plugin;
        this.threads = threads;
        this.logger = plugin.getSLF4JLogger();
        this.texts = texts;
        this.config = config;
        this.storage = storage;
        this.markerKey = new NamespacedKey(plugin, "shop");
        this.registry = registry;
        this.displays = displays;
        this.items = items;
        this.names = names;
    }

    public void reload(final PluginConfig config) {
        this.config = config;
    }

    public PluginConfig config() { return this.config; }
    public BlockLog blockLog() { return this.blockLog; }
    public void blockLog(final BlockLog log) { this.blockLog = log; }
    public void actionLog(final ActionLog log) { this.actions = log; }

    /** A log line for {@code action} by {@code who} (the player, or #oShops), or null without an action log. */
    public ActionLog.@Nullable Entry logEntry(final String action, final CommandSender who) {
        final ActionLog log = this.actions;
        return log == null ? null : log.entry(action, who);
    }

    /** A log line about {@code shop}: where it is, its id and owner. Null without an action log. */
    private ActionLog.@Nullable Entry logEntry(final String action, final @Nullable CommandSender who, final Shop shop) {
        final ActionLog log = this.actions;
        if (log == null) {
            return null;
        }
        final ActionLog.Entry entry = who == null ? log.automatic(action) : log.entry(action, who);
        return entry.at(shop.anchor()).with("shop", shop.id()).player("owner", shop.ownerName(), shop.owner());
    }
    public ShopRegistry registry() { return this.registry; }

    /** Ids of loaded shops whose item couldn't be read (they show as not set up). */
    public Set<UUID> unreadableShops() {
        this.unreadable.removeIf(id -> this.registry.byId(id) == null || this.registry.byId(id).isConfigured());
        return Set.copyOf(this.unreadable);
    }

    /** Stored shops skipped on load because their type is unknown. */
    public int skippedShops() { return this.skippedRows; }
    public ShopItems items() { return this.items; }
    public Texts texts() { return this.texts; }
    public ItemNames names() { return this.names; }
    public Logger logger() { return this.logger; }
    public StorageManager storage() { return this.storage; }
    public Threads threads() { return this.threads; }
    public NamespacedKey markerKey() { return this.markerKey; }

    // ------------------------------------------------------------------ storage state

    /**
     * True if data may be changed right now. Otherwise tells {@code who} why (a migration is running,
     * or the storage is locked) and returns false.
     */
    public boolean checkWritable(final @Nullable CommandSender who) {
        if (this.storage.writable()) {
            return true;
        }
        if (who != null) {
            final boolean busy = this.storage.state() == StorageManager.State.MIGRATING;
            Texts.send(who, Msg.of(busy ? "oshops.storage.busy" : "oshops.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
        }
        return false;
    }

    /** True if stored data can be read (anything but locked). Otherwise tells {@code who}. */
    public boolean checkReadable(final CommandSender who) {
        if (!this.storage.locked()) {
            return true;
        }
        Texts.send(who, Msg.of("oshops.storage.unavailable"), Sounds.ERROR);
        return false;
    }

    /** Forgets every loaded shop and packed shop (before loading from another backend, or when locked). */
    public void clearLoaded() {
        for (final Shop shop : List.copyOf(this.registry.all())) {
            this.displays.hide(shop);
            this.registry.remove(shop);
        }
        this.packed.clear();
    }

    // ------------------------------------------------------------------ loading

    /** Everything the storage holds about shops. */
    public record Stored(List<ShopRecord> shops, List<PackedShopRecord> packed) {
    }

    /** Reads every shop and packed shop; completes on the storage thread. */
    public CompletableFuture<Stored> readAll() {
        return this.storage.shops().findAll().thenCombine(this.storage.packedShops().findAll(), Stored::new);
    }

    /** On startup: reads and loads every shop (nothing ticks yet, so waiting for the storage is fine). */
    public void loadAll() {
        this.apply(this.readAll().join());
    }

    /**
     * Replaces the loaded shops and packed shops with the stored ones. Global thread (or startup);
     * call {@link #showLoaded()} afterwards.
     */
    public void apply(final Stored stored) {
        this.clearLoaded();
        this.unreadable.clear();
        this.skippedRows = 0;
        for (final ShopRecord row : stored.shops()) {
            final ShopType type = ShopType.fromId(row.type());
            if (type == null) {
                this.logger.warn("Skipping shop " + row.id() + " with unknown type " + row.type());
                this.skippedRows++;
                continue;
            }
            final Shop shop = new Shop(row.id(), row.owner(), row.ownerName(), type,
                new BlockPos(row.world(), row.x(), row.y(), row.z()), row.createdAt());
            final BlockPos ext = row.extX() == null || row.extY() == null || row.extZ() == null
                ? null : new BlockPos(row.world(), row.extX(), row.extY(), row.extZ());
            ItemStack item = null;
            ItemStack currency = null;
            try {
                item = row.item() == null ? null : ItemStack.deserializeBytes(row.item());
                currency = row.currency() == null ? null : ItemStack.deserializeBytes(row.currency());
            } catch (final RuntimeException e) {
                this.logger.warn("Shop " + row.id() + " has an unreadable item; it needs to be set up again.");
                this.unreadable.add(row.id());
                item = null;
                currency = null;
            }
            shop.load(item, row.amount(), currency, row.price(), ext);
            shop.frozen(row.frozen());
            this.registry.add(shop);
        }
        for (final PackedShopRecord row : stored.packed()) {
            final ShopType type = ShopType.fromId(row.type());
            if (type == null) {
                continue;
            }
            if (this.registry.byId(row.id()) != null) {
                // Crashed between restoring and clearing the packed record: the placed shop wins.
                this.storage.packedShops().delete(row.id());
                continue;
            }
            this.packed.put(row.id(), new PackedShop(row.id(), row.owner(), row.ownerName(), type,
                safeItem(row.item()), row.amount(), safeItem(row.currency()), row.price(), row.createdAt(),
                row.frozen(), row.contents(), row.packedAt(), row.packedBy()));
        }
        this.logger.info("Loaded " + this.registry.all().size() + " shop(s)"
            + (this.packed.isEmpty() ? "." : " and " + this.packed.size() + " packed shop(s)."));
    }

    /** Validates and shows the shops of every currently loaded chunk, each on its region's thread. */
    public void showLoaded() {
        for (final Shop shop : List.copyOf(this.registry.all())) {
            final Location at = shop.anchor().center();
            if (at != null && shop.anchor().isLoaded()) {
                this.threads.atLocation(at, () -> this.onChunkReady(shop));
            }
        }
    }

    /** Called once the chunk containing the shop's anchor is loaded; on the thread of that chunk's region. */
    public void onChunkReady(final Shop shop) {
        if (this.registry.byId(shop.id()) == null || !shop.anchor().ownedHere()) {
            return;
        }
        final Block anchor = shop.anchor().block();
        if (anchor == null || anchor.getType() != shop.type().material()) {
            if (this.storage.writable()) { // repaired once a running migration is done
                this.logger.warn("Shop at " + shop.anchor() + " lost its block, removing it.");
                this.delete(shop);
                this.logBlockGone(shop);
            }
            return;
        }
        this.mark(anchor, shop.id());
        final BlockPos ext = shop.extension();
        if (ext != null && ext.isLoaded() && this.storage.writable()) {
            final Block extBlock = ext.block();
            if (extBlock == null || extBlock.getType() != Material.CHEST) {
                this.registry.unindex(shop);
                shop.extension(null);
                this.registry.index(shop);
                this.save(shop);
            }
        }
        this.refresh(shop, false);
    }

    /**
     * Runs every few seconds on the global thread: drops shops whose block vanished without an event
     * (WorldEdit, /fill...) and respawns displays that were killed (e.g. /kill @e). Each shop is
     * checked on its own region's thread.
     */
    public void maintainDisplays() {
        if (!this.storage.writable()) {
            return;
        }
        for (final UUID id : this.displays.shownIds()) {
            final Shop shop = this.registry.byId(id);
            final Location at = shop == null ? null : shop.anchor().center();
            if (shop == null || at == null) {
                this.displays.hide(id);
                continue;
            }
            this.threads.atLocation(at, () -> this.maintain(shop));
        }
    }

    private void maintain(final Shop shop) {
        if (!this.storage.writable() || this.registry.byId(shop.id()) == null) {
            return;
        }
        if (!shop.anchor().ownedHere()) {
            this.displays.hide(shop); // the chunk unloaded in the meantime
            return;
        }
        final Block anchor = shop.anchor().block();
        if (anchor == null || anchor.getType() != shop.type().material()) {
            this.logger.warn("Shop at " + shop.anchor() + " lost its block, removing it.");
            this.delete(shop);
            this.logBlockGone(shop);
            return;
        }
        if (!this.displays.isHealthy(shop.id())) {
            this.refresh(shop, false);
        }
    }

    /**
     * Runs {@code task} on the thread of the shop's region: now if this thread owns it, otherwise on
     * that region's next tick. A shop whose chunk isn't loaded has no thread; its task runs here and
     * leaves the world alone (every block access checks {@link BlockPos#ownedHere()}).
     */
    public void onShopThread(final Shop shop, final Runnable task) {
        final Location at = shop.anchor().center();
        if (at == null || !shop.anchor().isLoaded()) {
            task.run();
            return;
        }
        this.threads.atLocation(at, task);
    }

    /** Runs {@code task} a tick later on the thread of the region that owns {@code pos}. */
    public void nextTickAt(final BlockPos pos, final Runnable task) {
        final Location at = pos.center();
        if (at != null) {
            this.threads.global().execute(() -> this.threads.atLocation(at, task));
        }
    }

    // ------------------------------------------------------------------ lifecycle of a shop

    public Shop create(final Player owner, final ShopType type, final Block block) {
        final Shop shop = new Shop(UUID.randomUUID(), owner.getUniqueId(), owner.getName(), type, BlockPos.of(block), System.currentTimeMillis());
        this.registry.add(shop);
        this.save(shop);
        this.mark(block, shop.id());
        final ActionLog.Entry line = this.logEntry("SHOP_CREATED", owner, shop);
        if (line != null) {
            line.with("type", type.id()).write();
        }
        return shop;
    }

    /** A second chest joined the shop, placed by {@code player}. */
    public void extend(final Player player, final Shop shop, final Block block) {
        this.registry.unindex(shop);
        shop.extension(BlockPos.of(block));
        this.registry.index(shop);
        this.save(shop);
        this.mark(block, shop.id());
        final ActionLog.Entry line = this.logEntry("SHOP_EXTENDED", player, shop);
        if (line != null) {
            line.with("added-x", block.getX()).with("added-y", block.getY()).with("added-z", block.getZ()).write();
        }
    }

    /** Logs a player breaking a block of {@code shop} (before {@link #removeBlock}); {@code dropped} fell out. */
    public void logBreak(final Player player, final Shop shop, final Block block, final List<ItemStack> dropped) {
        final ActionLog.Entry line = this.logEntry(shop.extension() == null ? "SHOP_REMOVED" : "SHOP_SHRUNK", player, shop);
        if (line != null) {
            if (shop.extension() == null) {
                line.with("reason", "broken");
            } else {
                line.with("removed-x", block.getX()).with("removed-y", block.getY()).with("removed-z", block.getZ());
            }
            line.items("dropped", dropped).write();
        }
    }

    /** A block of the shop was broken. Shrinks a double chest or deletes the shop. */
    public void removeBlock(final Shop shop, final BlockPos pos) {
        final BlockPos ext = shop.extension();
        if (ext == null) {
            this.delete(shop);
            return;
        }
        this.registry.unindex(shop);
        if (!pos.equals(ext)) {
            shop.anchor(ext);
        }
        shop.extension(null);
        this.registry.index(shop);
        this.save(shop);
        this.displays.hide(shop);
        this.nextTickAt(shop.anchor(), () -> this.refresh(shop, false));
    }

    private void logBlockGone(final Shop shop) {
        final ActionLog.Entry line = this.logEntry("SHOP_REMOVED", null, shop);
        if (line != null) {
            line.with("reason", "block-gone").write();
        }
    }

    public void delete(final Shop shop) {
        if (!this.storage.writable()) {
            this.logger.warn("Shop " + shop.id() + " was not deleted: storage is " + this.storage.state() + ".");
            return;
        }
        this.forget(shop);
        this.storage.shops().delete(shop.id());
    }

    /** Removes a shop from memory and the world (displays, container tags), not from storage. */
    private void forget(final Shop shop) {
        this.displays.hide(shop);
        this.registry.remove(shop);
        for (final BlockPos pos : shop.extension() == null ? List.of(shop.anchor()) : List.of(shop.anchor(), shop.extension())) {
            if (pos.ownedHere()) {
                this.mark(pos.block(), null);
            }
        }
    }

    /** Sets (or with a null id removes) the hidden shop tag on a container block. */
    private void mark(final @Nullable Block block, final @Nullable UUID shopId) {
        if (block == null || !(block.getState() instanceof final TileState state)) {
            return;
        }
        final PersistentDataContainer data = state.getPersistentDataContainer();
        final String want = shopId == null ? null : shopId.toString();
        if (java.util.Objects.equals(want, data.get(this.markerKey, PersistentDataType.STRING))) {
            return;
        }
        if (want == null) {
            data.remove(this.markerKey);
        } else {
            data.set(this.markerKey, PersistentDataType.STRING, want);
        }
        state.update(true, false);
    }

    /** True if the block carries the hidden shop tag (used while the storage is locked). */
    public boolean isMarked(final Block block) {
        return block.getState(false) instanceof final TileState state
            && state.getPersistentDataContainer().has(this.markerKey, PersistentDataType.STRING);
    }

    public boolean configure(final Player actor, final UUID shopId, final ItemStack item, final int amount, final ItemType currencyType, final int price) {
        if (!this.checkWritable(actor)) {
            return false;
        }
        final Shop shop = this.registry.byId(shopId);
        if (shop == null) {
            Texts.send(actor, Msg.of("oshops.shop.gone"), Sounds.ERROR);
            return false;
        }
        if (shop.anchor().isLoaded() && !shop.anchor().ownedHere()) {
            // Folia: the player walked into another region since the dialog opened.
            Texts.send(actor, Msg.of("oshops.shop.too-far"), Sounds.ERROR);
            return false;
        }
        final boolean staff = Permissions.has(actor, Permissions.EDIT);
        if (!shop.isOwner(actor) && !staff) {
            Texts.send(actor, Msg.of("oshops.shop.not-yours", Argument.string("owner", shop.ownerName())), Sounds.ERROR);
            return false;
        }
        if (shop.frozen() && !staff) {
            Texts.send(actor, Msg.of("oshops.shop.frozen-owner"), Sounds.WARN);
            return false;
        }
        if (amount < 1 || amount > this.config.maxAmountPerTrade() || price < 1 || price > this.config.maxPrice()
            || !this.config.currencies().contains(currencyType) || item.isEmpty()) {
            Texts.send(actor, Msg.of("oshops.setup.invalid"), Sounds.ERROR);
            return false;
        }
        if (this.items.isPluginItem(item)) {
            Texts.send(actor, Msg.of("oshops.setup.shop-item"), Sounds.ERROR);
            return false;
        }
        final ItemStack currency = currencyType.createItemStack();
        if (item.isSimilar(currency)) {
            Texts.send(actor, Msg.of("oshops.setup.same-item"), Sounds.ERROR);
            return false;
        }
        shop.configure(item, amount, currency, price);
        this.save(shop);
        this.refresh(shop, false);
        final ActionLog.Entry line = this.logEntry("SHOP_SETTINGS", actor, shop);
        if (line != null) {
            line.items("sells", amount, item).items("price", price, currency).write();
        }
        final java.util.Locale locale = actor.locale();
        Texts.send(actor, Msg.of("oshops.setup.saved",
            Argument.component("items", this.texts.items(amount, this.names.of(item), locale)),
            Argument.component("price", this.texts.items(price, this.names.of(currency), locale))), Sounds.SUCCESS);
        return true;
    }

    // ------------------------------------------------------------------ stock

    /** The shop's container, or null when it isn't loaded or this thread doesn't own its region. */
    public @Nullable Container container(final Shop shop) {
        if (!shop.anchor().ownedHere()) {
            return null;
        }
        final Block block = shop.anchor().block();
        if (block == null || block.getType() != shop.type().material()) {
            return null;
        }
        final BlockState state = block.getState(false);
        return state instanceof Container container ? container : null;
    }

    public @Nullable Inventory inventory(final Shop shop) {
        final Container container = this.container(shop);
        return container == null ? null : container.getInventory();
    }

    /** Trades currently in stock, or -1 if the shop isn't configured / not loaded. */
    public int stockTrades(final Shop shop) {
        final ItemStack item = shop.item();
        final Inventory inv = this.inventory(shop);
        if (!shop.isConfigured() || item == null || inv == null) {
            return -1;
        }
        return InventoryMath.count(inv.getStorageContents(), item) / shop.amount();
    }

    public int currencyInShop(final Shop shop) {
        final ItemStack currency = shop.currency();
        final Inventory inv = this.inventory(shop);
        return currency == null || inv == null ? 0 : InventoryMath.count(inv.getStorageContents(), currency);
    }

    public boolean isEmpty(final Shop shop) {
        final Inventory inv = this.inventory(shop);
        return inv == null || InventoryMath.isEmpty(inv.getContents());
    }

    /** Distinct items inside the shop, used as choices in the setup dialog. */
    public List<ItemStack> distinctContents(final Shop shop, final int limit) {
        final List<ItemStack> out = new ArrayList<>();
        final Inventory inv = this.inventory(shop);
        if (inv == null) {
            return out;
        }
        outer:
        for (final ItemStack stack : inv.getStorageContents()) {
            if (InventoryMath.isEmpty(stack) || this.items.isPluginItem(stack)) {
                continue;
            }
            for (final ItemStack known : out) {
                if (known.isSimilar(stack)) {
                    continue outer;
                }
            }
            out.add(stack.asOne());
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /**
     * Updates the floating text. With {@code notify} the owner is told about low/empty stock;
     * without it the warning flags are only reset once the stock is back up.
     */
    public void refresh(final Shop shop, final boolean notify) {
        if (!shop.anchor().isLoaded()) {
            return; // shown again when its chunk loads
        }
        if (!shop.anchor().ownedHere()) {
            this.onShopThread(shop, () -> this.refresh(shop, notify));
            return;
        }
        final int trades = this.stockTrades(shop);
        this.displays.show(shop, trades);
        if (trades < 0) {
            return;
        }
        if (notify) {
            this.checkStock(shop, trades);
        } else {
            if (trades > 0) {
                shop.outOfStockNotified(false);
            }
            if (trades >= this.config.lowStockThreshold()) {
                shop.lowStockNotified(false);
            }
        }
    }

    private void checkStock(final Shop shop, final int trades) {
        final ItemStack item = shop.item();
        if (item == null) {
            return;
        }
        if (trades == 0) {
            if (!shop.outOfStockNotified() && this.config.notifyOutOfStock()) {
                this.notifyOwner(shop, locale -> Msg.of("oshops.notify.out-of-stock",
                    Argument.component("item", this.names.of(item)), Argument.component("location", this.texts.location(shop.anchor()))),
                    true, Sounds.ERROR);
            }
            shop.outOfStockNotified(true);
            shop.lowStockNotified(true);
        } else if (trades < this.config.lowStockThreshold()) {
            if (!shop.lowStockNotified() && this.config.notifyLowStock()) {
                this.notifyOwner(shop, locale -> Msg.of("oshops.notify.low-stock",
                    Argument.component("item", this.names.of(item)), Argument.component("trades", this.texts.number(trades, locale)),
                    Argument.component("location", this.texts.location(shop.anchor()))), true, Sounds.WARN);
            }
            shop.lowStockNotified(true);
        } else {
            shop.lowStockNotified(false);
            shop.outOfStockNotified(false);
        }
    }

    // ------------------------------------------------------------------ trading

    /**
     * Buys {@code trades} trades from a shop. Everything is simulated on copies of both inventories
     * first and only written back if every step works out, so nothing can be lost or duplicated.
     */
    public void purchase(final Player buyer, final UUID shopId, final int requestedTrades, final int expectedRevision) {
        if (!this.allowed(buyer, Permissions.BUY) || !this.checkWritable(buyer)) {
            return;
        }
        final Shop shop = this.registry.byId(shopId);
        if (shop == null) {
            Texts.send(buyer, Msg.of("oshops.shop.gone"), Sounds.ERROR);
            return;
        }
        if (shop.revision() != expectedRevision) {
            Texts.send(buyer, Msg.of("oshops.shop.changed"), Sounds.ERROR);
            return;
        }
        if (shop.isOwner(buyer)) {
            Texts.send(buyer, Msg.of("oshops.shop.own"), Sounds.ERROR);
            return;
        }
        if (shop.anchor().isLoaded() && !shop.anchor().ownedHere()) {
            // Folia: the buyer is in another region than the shop now, so they can't be next to it.
            Texts.send(buyer, Msg.of("oshops.shop.too-far"), Sounds.ERROR);
            return;
        }
        if (buyer.isDead() || buyer.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        if (shop.frozen()) {
            Texts.send(buyer, Msg.of("oshops.shop.frozen"), Sounds.WARN);
            return;
        }
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        final Inventory shopInv = this.inventory(shop);
        if (!shop.isConfigured() || item == null || currency == null || shopInv == null) {
            Texts.send(buyer, Msg.of("oshops.shop.not-ready", Argument.string("owner", shop.ownerName())), Sounds.ERROR);
            return;
        }
        final Location base = shop.displayBase();
        if (base == null || !buyer.getWorld().equals(base.getWorld())
            || buyer.getLocation().distanceSquared(base) > this.config.maxDistance() * this.config.maxDistance()) {
            Texts.send(buyer, Msg.of("oshops.shop.too-far"), Sounds.ERROR);
            return;
        }

        // Dialog input comes straight from the client, so never trust it.
        final int trades = Math.max(1, Math.min(requestedTrades, this.config.maxTradesPerPurchase()));
        final int itemTotal = shop.amount() * trades;
        final int priceTotal = shop.price() * trades;

        final java.util.Locale locale = buyer.locale();
        final ItemStack[] shopContents = InventoryMath.copy(shopInv.getStorageContents());
        final int available = InventoryMath.count(shopContents, item) / shop.amount();
        if (available <= 0) {
            Texts.send(buyer, Msg.of("oshops.buy.out-of-stock"), Sounds.ERROR);
            this.refresh(shop, true);
            return;
        }
        if (available < trades) {
            Texts.send(buyer, Msg.of("oshops.buy.not-enough-stock", Argument.component("trades", this.texts.number(available, locale))), Sounds.ERROR);
            return;
        }

        final Inventory buyerInv = buyer.getInventory();
        final ItemStack[] buyerContents = InventoryMath.copy(buyerInv.getStorageContents());
        if (InventoryMath.count(buyerContents, currency) < priceTotal) {
            Texts.send(buyer, Msg.of("oshops.buy.not-enough-currency",
                Argument.component("price", this.texts.items(priceTotal, this.names.of(currency), locale))), Sounds.ERROR);
            return;
        }

        // Simulate.
        InventoryMath.remove(buyerContents, currency, priceTotal);
        InventoryMath.remove(shopContents, item, itemTotal);
        if (InventoryMath.add(shopContents, currency, priceTotal, shopInv.getMaxStackSize()) > 0) {
            Texts.send(buyer, Msg.of("oshops.buy.shop-full"), Sounds.ERROR);
            if (!shop.fullNotified() && this.config.notifyFull()) {
                shop.fullNotified(true);
                this.notifyOwner(shop, ownerLocale -> Msg.of("oshops.notify.full",
                    Argument.component("item", this.names.of(item)), Argument.component("location", this.texts.location(shop.anchor()))),
                    true, Sounds.ERROR);
            }
            return;
        }
        if (InventoryMath.add(buyerContents, item, itemTotal, buyerInv.getMaxStackSize()) > 0) {
            Texts.send(buyer, Msg.of("oshops.buy.inventory-full"), Sounds.ERROR);
            return;
        }

        // Apply both sides in the same tick. CoreProtect compares the shop's contents from here on,
        // so the items taken and the payment put in are logged as the buyer's.
        final Block anchorBlock = shop.anchor().block();
        if (anchorBlock != null) {
            this.blockLog.containerChange(buyer.getName(), anchorBlock.getLocation());
        }
        shopInv.setStorageContents(shopContents);
        buyerInv.setStorageContents(buyerContents);

        final Component itemName = this.names.of(item);
        final Component currencyName = this.names.of(currency);
        Texts.send(buyer, Msg.of("oshops.buy.bought",
            Argument.component("items", this.texts.items(itemTotal, itemName, locale)),
            Argument.component("price", this.texts.items(priceTotal, currencyName, locale))), Sounds.SUCCESS);

        if (this.config.notifySales()) {
            final String buyerName = buyer.getName();
            this.notifyOwner(shop, ownerLocale -> Msg.of("oshops.notify.sale", Argument.string("buyer", buyerName),
                Argument.component("items", this.texts.items(itemTotal, itemName, ownerLocale)),
                Argument.component("price", this.texts.items(priceTotal, currencyName, ownerLocale)),
                Argument.component("location", this.texts.location(shop.anchor()))), false, Sounds.RECEIVE);
        }

        final BlockPos at = shop.anchor();
        final long time = System.currentTimeMillis();
        if (this.config.logHistory()) {
            this.storage.transactions().add(new TransactionRecord(0,
                shop.id(), time, buyer.getUniqueId(), buyer.getName(), shop.owner(),
                item.serializeAsBytes(), itemTotal, currency.serializeAsBytes(), priceTotal, trades,
                at.world(), at.x(), at.y(), at.z()));
        }
        final ActionLog.Entry line = this.logEntry("PURCHASE", buyer, shop);
        if (line != null) {
            line.items("items", itemTotal, item).items("paid", priceTotal, currency).with("trades", trades).write();
        }

        this.refresh(shop, true);
        // Other plugins (oStats) learn about the sale; a failing listener never undoes it.
        try {
            this.plugin.getServer().getPluginManager().callEvent(new ShopPurchaseEvent(time, shop.id(), shop.owner(), shop.ownerName(), buyer,
                item, itemTotal, currency, priceTotal, trades));
        } catch (final RuntimeException e) {
            this.logger.error("A plugin failed while handling the purchase of " + buyer.getName() + " (" + buyer.getUniqueId()
                + ") at shop " + shop.id(), e);
        }
    }

    // ------------------------------------------------------------------ sales history

    /** One page of a shop's sales, newest first, and whether there are older ones. */
    public record SalesPage(List<TransactionRecord> rows, int page, boolean hasNext) {
    }

    /**
     * Who may see a shop's sales: its owner (with {@code oshops.command.sales}) and staff with
     * {@code oshops.admin.sales} (also the console).
     */
    public boolean canSeeSales(final CommandSender who, final Shop shop) {
        if (Permissions.has(who, Permissions.SALES_OTHERS)) {
            return true;
        }
        return who instanceof final Player player && shop.isOwner(player) && Permissions.has(player, Permissions.SALES);
    }

    /** A page (from 1) of the shop's sales. Completes on the storage thread. */
    public CompletableFuture<SalesPage> salesPage(final UUID shopId, final int page, final int pageSize) {
        final int p = Math.max(1, page);
        final CompletableFuture<List<TransactionRecord>> rows = this.storage.transactions().salesOfShop(shopId, p, pageSize);
        // One row past this page tells whether there is a next one (page size 1, so page n = offset n - 1).
        final CompletableFuture<List<TransactionRecord>> next = this.storage.transactions().salesOfShop(shopId, p * pageSize + 1, 1);
        return rows.thenCombine(next, (found, more) -> new SalesPage(found, p, !more.isEmpty()));
    }

    /** The name of an item stored in the sales log, or "?" when it can't be read any more. */
    public Component storedItemName(final byte[] bytes) {
        try {
            return this.names.of(ItemStack.deserializeBytes(bytes));
        } catch (final RuntimeException e) {
            return Component.text("?");
        }
    }

    // ------------------------------------------------------------------ notifications / persistence

    /**
     * Tells the owner about their shop. Online owners get it right away in their language (numbers
     * formatted for their locale); offline ones, if {@code queueIfOffline}, get it on their next join,
     * stored in the server language because their language isn't known then.
     */
    public void notifyOwner(final Shop shop, final java.util.function.Function<java.util.Locale, Component> message,
                            final boolean queueIfOffline, final @Nullable Sound sound) {
        final Player owner = Bukkit.getPlayer(shop.owner());
        if (owner != null) {
            Texts.send(owner, Msg.of("oshops.notify.live", Argument.component("message", message.apply(owner.locale()))), sound);
        } else if (queueIfOffline && this.storage.writable()) {
            final Component stored = this.texts.stored(message.apply(this.texts.defaultLocale()));
            this.storage.notifications().add(shop.owner(), MiniMessage.miniMessage().serialize(stored));
        }
    }

    public void deliverQueuedNotifications(final Player player) {
        if (!this.storage.writable()) {
            return; // delivered on the next join
        }
        final UUID id = player.getUniqueId();
        // The storage answers on its own thread; the messages are handled on the global thread.
        this.storage.notifications().take(id).thenAcceptAsync(messages -> {
            if (messages.isEmpty()) {
                return;
            }
            final Player online = Bukkit.getPlayer(id);
            if (online == null) {
                // Logged out again before delivery: put them back.
                if (this.storage.writable()) {
                    messages.forEach(m -> this.storage.notifications().add(id, m));
                }
                return;
            }
            // Sending a message is safe from any thread and keeps the order.
            online.sendMessage(Msg.of("oshops.notify.offline-header"));
            for (final String raw : messages) {
                // Stored as already rendered MiniMessage (server language), never player input.
                online.sendMessage(Msg.of("oshops.notify.offline-line", Argument.component("message", MiniMessage.miniMessage().deserialize(raw))));
            }
        }, this.threads.global());
    }

    /** On join (the player's thread): every shop of theirs gets the current name, on the shop's own thread. */
    public void updateOwnerName(final Player player) {
        if (!this.storage.writable()) {
            return; // updated on the next join
        }
        final UUID id = player.getUniqueId();
        final String name = player.getName();
        for (final Shop shop : this.registry.all()) {
            if (shop.owner().equals(id) && !shop.ownerName().equals(name)) {
                this.onShopThread(shop, () -> {
                    if (!shop.owner().equals(id) || this.registry.byId(shop.id()) == null || !this.storage.writable()) {
                        return;
                    }
                    shop.ownerName(name);
                    this.save(shop);
                    this.refresh(shop, false);
                });
            }
        }
    }

    public void save(final Shop shop) {
        if (!this.storage.writable()) {
            // Every caller checks first; this only guards against new code paths.
            this.logger.warn("Shop " + shop.id() + " was not saved: storage is " + this.storage.state() + ".");
            return;
        }
        this.storage.shops().save(this.record(shop));
    }

    private ShopRecord record(final Shop shop) {
        final BlockPos a = shop.anchor();
        final BlockPos e = shop.extension();
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        return new ShopRecord(
            shop.id(), shop.owner(), shop.ownerName(), shop.type().id(),
            a.world(), a.x(), a.y(), a.z(),
            e == null ? null : e.x(), e == null ? null : e.y(), e == null ? null : e.z(),
            item == null ? null : item.serializeAsBytes(), shop.amount(),
            currency == null ? null : currency.serializeAsBytes(), shop.price(),
            shop.createdAt(), shop.frozen());
    }

    private @Nullable ItemStack safeItem(final byte @Nullable [] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            return ItemStack.deserializeBytes(bytes);
        } catch (final RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ staff tools

    /** The shop the player is looking at (up to 8 blocks), or null. */
    public @Nullable Shop target(final Player player) {
        return this.registry.at(player.getTargetBlockExact(8));
    }

    /** Finds a shop by full id or a unique id prefix (at least 4 characters). */
    public @Nullable Shop findShop(final String idOrPrefix) {
        return findById(this.registry.all(), Shop::id, idOrPrefix);
    }

    public @Nullable PackedShop findPacked(final String idOrPrefix) {
        return findById(this.packed.values(), PackedShop::id, idOrPrefix);
    }

    private static <T> @Nullable T findById(final Collection<T> all, final java.util.function.Function<T, UUID> id, final String raw) {
        final String needle = raw.toLowerCase(java.util.Locale.ROOT);
        if (needle.length() < 4) {
            return null;
        }
        T found = null;
        for (final T candidate : all) {
            final String full = id.apply(candidate).toString();
            if (full.equals(needle)) {
                return candidate;
            }
            if (full.startsWith(needle)) {
                if (found != null) {
                    return null; // ambiguous
                }
                found = candidate;
            }
        }
        return found;
    }

    public List<Shop> shopsOf(final UUID owner) {
        final List<Shop> out = new ArrayList<>();
        for (final Shop shop : this.registry.all()) {
            if (shop.owner().equals(owner)) {
                out.add(shop);
            }
        }
        out.sort(java.util.Comparator.comparingLong(Shop::createdAt));
        return out;
    }

    public Collection<PackedShop> packedShops() {
        final List<PackedShop> out = new ArrayList<>(this.packed.values());
        out.sort(java.util.Comparator.comparingLong(PackedShop::packedAt).reversed());
        return out;
    }

    public @Nullable PackedShop packed(final UUID id) {
        return this.packed.get(id);
    }

    /**
     * How many shops a player may own: {@code limits.max-shops} from the config, raised by
     * {@code oshops.limit.<number>} permissions, or unlimited with {@code oshops.limit.unlimited}.
     */
    public int shopLimit(final Player player) {
        final int base = this.config.maxShopsDefault();
        if (base < 0 || Permissions.has(player, Permissions.LIMIT_UNLIMITED)) {
            return Integer.MAX_VALUE;
        }
        int best = base;
        for (final PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            final String perm = info.getPermission();
            if (!info.getValue() || !perm.regionMatches(true, 0, Permissions.LIMIT_PREFIX, 0, Permissions.LIMIT_PREFIX.length())) {
                continue;
            }
            try {
                best = Math.max(best, Integer.parseInt(perm.substring(Permissions.LIMIT_PREFIX.length())));
            } catch (final NumberFormatException ignored) {
                // oshops.limit.unlimited or garbage
            }
        }
        return best;
    }

    /**
     * Staff actions check their permission here as well, not only in the command tree: commands can also
     * come from {@code /execute}, command blocks or other plugins. Denied actions tell the actor and return false.
     */
    private boolean allowed(final CommandSender actor, final String permission) {
        if (Permissions.has(actor, permission)) {
            return true;
        }
        Texts.send(actor, Msg.of("oshops.common.no-permission"), Sounds.ERROR);
        return false;
    }

    /** Checks the permission here, then changes the shop on its own thread. */
    public boolean setFrozen(final CommandSender actor, final Shop shop, final boolean frozen) {
        if (!this.allowed(actor, Permissions.FREEZE) || !this.checkWritable(actor)) {
            return false;
        }
        this.onShopThread(shop, () -> {
            if (this.registry.byId(shop.id()) == null || !this.storage.writable()) {
                return;
            }
            shop.frozen(frozen);
            this.save(shop);
            this.refresh(shop, false);
            final ActionLog.Entry line = this.logEntry(frozen ? "SHOP_FROZEN" : "SHOP_UNFROZEN", actor, shop);
            if (line != null) {
                line.write();
            }
        });
        return true;
    }

    /** Checks the permission here, then changes the shop on its own thread. */
    public boolean transfer(final CommandSender actor, final Shop shop, final UUID newOwner, final String newOwnerName) {
        if (!this.allowed(actor, Permissions.TRANSFER) || !this.checkWritable(actor)) {
            return false;
        }
        this.onShopThread(shop, () -> {
            if (this.registry.byId(shop.id()) == null || !this.storage.writable()) {
                return;
            }
            final ActionLog.Entry line = this.logEntry("SHOP_TRANSFERRED", actor, shop); // with the old owner
            if (line != null) {
                line.player("new-owner", newOwnerName, newOwner).write();
            }
            shop.owner(newOwner, newOwnerName);
            shop.lowStockNotified(false);
            shop.outOfStockNotified(false);
            shop.fullNotified(false);
            this.save(shop);
            this.renameContainers(shop, this.containerTitle(newOwnerName));
            this.refresh(shop, false);
        });
        return true;
    }

    /** {@code /shop remove}: turns one shop back into a normal chest/barrel. */
    public boolean remove(final CommandSender actor, final Shop shop) {
        if (!this.allowed(actor, Permissions.REMOVE) || !this.checkWritable(actor)) {
            return false;
        }
        this.unregister(shop, actor, "remove");
        return true;
    }

    /**
     * {@code /shop purge} and {@code prune} ({@code reason} says which, for the log): unregisters many
     * shops. Returns how many, or -1 if denied.
     */
    public int purge(final CommandSender actor, final List<Shop> shops, final String reason) {
        if (!this.allowed(actor, Permissions.PURGE) || !this.checkWritable(actor)) {
            return -1;
        }
        int removed = 0;
        for (final Shop shop : shops) {
            if (this.registry.byId(shop.id()) != null) {
                this.unregister(shop, actor, reason);
                removed++;
            }
        }
        return removed;
    }

    /** {@code /shop cleanup}: deletes shop records whose world no longer exists. Returns how many, or -1 if denied. */
    public int deleteOrphans(final CommandSender actor, final List<Shop> shops) {
        if (!this.allowed(actor, Permissions.PURGE) || !this.checkWritable(actor)) {
            return -1;
        }
        int removed = 0;
        for (final Shop shop : shops) {
            if (this.registry.byId(shop.id()) != null && shop.anchor().bukkitWorld() == null) {
                this.delete(shop);
                final ActionLog.Entry line = this.logEntry("SHOP_REMOVED", actor, shop);
                if (line != null) {
                    line.with("reason", "cleanup").write();
                }
                removed++;
            }
        }
        return removed;
    }

    /** {@code /shop give}: hands out shop blocks (into the target's inventory on their own thread). */
    public boolean giveShopItems(final CommandSender actor, final Player target, final ShopType type, final int amount) {
        if (!this.allowed(actor, Permissions.GIVE)) {
            return false;
        }
        final ItemStack stack = this.items.create(type, Math.max(1, Math.min(64, amount)));
        final ActionLog.Entry line = this.logEntry("SHOP_ITEMS_GIVEN", actor);
        if (line != null) {
            line.player("target", target.getName(), target.getUniqueId()).items("items", stack.getAmount(), stack)
                .with("kind", "shop-" + type.id()).write();
        }
        this.threads.onPlayer(target, () -> {
            target.getInventory().addItem(stack.clone()).values()
                .forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
            if (target != actor) {
                // The staff member gets their own confirmation; the receiver hears about it too.
                Texts.send(target, Msg.of("oshops.shop.received",
                    Argument.component("items", this.texts.items(stack.getAmount(), this.names.of(stack), target.locale()))), Sounds.RECEIVE);
            }
        });
        return true;
    }

    /** Turns the shop back into a normal chest/barrel, on its own thread. Blocks and contents stay where they are. */
    private void unregister(final Shop shop, final CommandSender actor, final String reason) {
        this.onShopThread(shop, () -> {
            if (this.registry.byId(shop.id()) == null || !this.storage.writable()) {
                return;
            }
            this.renameContainers(shop, null);
            this.delete(shop);
            final ActionLog.Entry line = this.logEntry("SHOP_REMOVED", actor, shop);
            if (line != null) {
                line.with("reason", reason).write();
            }
        });
    }

    /** The name shown on the shop's container. It is stored in the block, so it uses the server language. */
    public Component containerTitle(final String ownerName) {
        return this.texts.stored(Component.translatable("oshops.shop.container-title", Argument.string("owner", ownerName)));
    }

    private void renameContainers(final Shop shop, final @Nullable Component name) {
        this.renameContainer(shop.anchor(), name);
        final BlockPos ext = shop.extension();
        if (ext != null) {
            this.renameContainer(ext, name);
        }
    }

    private void renameContainer(final BlockPos pos, final @Nullable Component name) {
        if (!pos.ownedHere()) {
            return;
        }
        final Block block = pos.block();
        if (block != null && block.getState() instanceof final Container container) {
            container.customName(name);
            container.update(true, false);
        }
    }

    /**
     * Picks a shop up: its settings and contents go into storage, the blocks are removed and
     * the returned record can be handed out as a "Packed Shop" item.
     */
    public @Nullable PackedShop pack(final Player actor, final Shop shop) {
        if (!this.allowed(actor, Permissions.MOVE) || !this.checkWritable(actor) || !shop.anchor().ownedHere()) {
            return null;
        }
        final List<ItemStack> contents = new ArrayList<>();
        final List<Block> blocks = new ArrayList<>();
        for (final BlockPos pos : shop.extension() == null ? List.of(shop.anchor()) : List.of(shop.anchor(), shop.extension())) {
            final Block block = pos.ownedHere() ? pos.block() : null;
            if (block == null) {
                continue;
            }
            blocks.add(block);
            // Logged while the block and its contents are still there: removed by the actor, contents taken.
            this.blockLog.blockRemoval(actor.getName(), block);
            final Inventory own = ownInventory(block);
            if (own != null) {
                for (final ItemStack stack : own.getContents()) {
                    if (!InventoryMath.isEmpty(stack)) {
                        contents.add(stack.clone());
                    }
                }
                own.clear();
            }
        }
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        final PackedShop result = new PackedShop(shop.id(), shop.owner(), shop.ownerName(), shop.type(),
            item, shop.amount(), currency, shop.price(), shop.createdAt(), shop.frozen(),
            ItemStack.serializeItemsAsBytes(contents), System.currentTimeMillis(), actor.getName());

        // One storage step: the packed record is written and the shop deleted together.
        this.packed.put(result.id(), result);
        this.storage.shops().pack(new PackedShopRecord(result.id(), result.owner(), result.ownerName(), result.type().id(),
            item == null ? null : item.serializeAsBytes(), result.amount(),
            currency == null ? null : currency.serializeAsBytes(), result.price(), result.createdAt(), result.frozen(),
            result.contents(), result.packedAt(), result.packedBy()));
        this.forget(shop);
        for (final Block block : blocks) {
            block.setType(Material.AIR);
        }
        final ActionLog.Entry line = this.logEntry("SHOP_PICKED_UP", actor, shop);
        if (line != null) {
            line.with("packed", result.id()).items("contents", contents).write();
        }
        return result;
    }

    /**
     * Places a packed shop at {@code block} (already placed by the event). Returns null if the packed
     * shop was already restored (e.g. a duplicated item).
     */
    public @Nullable Shop unpack(final Player actor, final UUID packedId, final Block block) {
        if (!this.allowed(actor, Permissions.MOVE) || !this.checkWritable(actor)) {
            return null;
        }
        final PackedShop p = this.packed.remove(packedId);
        if (p == null) {
            return null;
        }
        final Shop shop = new Shop(p.id(), p.owner(), p.ownerName(), p.type(), BlockPos.of(block), p.createdAt());
        shop.load(p.item(), p.amount(), p.currency(), p.price(), null);
        shop.frozen(p.frozen());
        this.registry.add(shop);
        this.storage.shops().unpack(this.record(shop)); // stores the shop and drops the packed record together
        this.mark(block, shop.id());
        final ActionLog.Entry line = this.logEntry("SHOP_PLACED", actor, shop);
        if (line != null) {
            line.with("packed-by", p.packedBy()).write();
        }
        return shop;
    }

    /**
     * Puts a packed shop's contents back into its container; whatever doesn't fit drops on top.
     * {@code actor} is who placed the packed shop (logged as putting the contents in).
     */
    public void fillFromPacked(final Shop shop, final byte[] contents, final String actor) {
        ItemStack[] items;
        try {
            items = ItemStack.deserializeItemsFromBytes(contents);
        } catch (final RuntimeException e) {
            this.logger.error("Could not read the contents of packed shop " + shop.id() + "!");
            return;
        }
        final Inventory inv = this.inventory(shop);
        final Location dropAt = shop.anchor().center();
        final Block block = shop.anchor().block();
        if (inv != null && block != null) {
            this.blockLog.containerChange(actor, block.getLocation());
        }
        for (final ItemStack stack : items) {
            if (InventoryMath.isEmpty(stack)) {
                continue;
            }
            final java.util.Map<Integer, ItemStack> left = inv == null ? java.util.Map.of(0, stack) : inv.addItem(stack);
            if (dropAt != null) {
                for (final ItemStack rest : left.values()) {
                    dropAt.getWorld().dropItemNaturally(dropAt.clone().add(0, 1.2, 0), rest);
                }
            }
        }
    }

    /** Re-creates a lost "Packed Shop" item. */
    public ItemStack packedItem(final PackedShop p) {
        return this.items.createPacked(p);
    }

    /** The inventory of exactly this block (one half of a double chest, not both). */
    public static @Nullable Inventory ownInventory(final Block block) {
        final BlockState state = block.getState(false);
        if (state instanceof final org.bukkit.block.Chest chest) {
            return chest.getBlockInventory();
        }
        return state instanceof final Container container ? container.getInventory() : null;
    }

    /**
     * A safe spot in front of the shop, looking at it. Blocks of another region can't be read
     * (Folia), so from there it is the free space on top of the shop (kept free for the display).
     */
    public @Nullable Location teleportSpot(final Shop shop) {
        final Location center = shop.anchor().center();
        if (center == null) {
            return null;
        }
        Location spot = center.clone().add(0, 1.0, 0);
        final Block block = shop.anchor().ownedHere() ? shop.anchor().block() : null;
        if (block != null && block.getBlockData() instanceof final org.bukkit.block.data.Directional directional
            && directional.getFacing().getModY() == 0) {
            final org.bukkit.block.BlockFace face = directional.getFacing();
            final Block front = block.getRelative(face);
            if (front.isPassable() && front.getRelative(org.bukkit.block.BlockFace.UP).isPassable()) {
                spot = front.getLocation().add(0.5, 0, 0.5);
            }
        }
        spot.setDirection(center.clone().add(0, 0.5, 0).toVector().subtract(spot.clone().add(0, 1.62, 0).toVector()));
        return spot;
    }
}
