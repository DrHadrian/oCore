package de.drhadrian.oShops.listener;

import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.command.Permissions;
import de.drhadrian.oShops.display.DisplayManager;
import de.drhadrian.oShops.shop.BlockPos;
import de.drhadrian.oShops.shop.PackedShop;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopRegistry;
import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.shop.ShopType;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Texts;
import de.drhadrian.oShops.ui.ShopDialogs;
import de.drhadrian.oShops.ui.Sounds;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Chest;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Placing, breaking, opening and clicking shops.
 * <p>
 * Threads (Folia): every handler here runs on the thread of the region that owns the block (and the
 * player next to it), which is the thread that owns the shop. Work for later goes back to that region
 * ({@link ShopService#nextTickAt}) or to the player ({@link Threads#laterOnPlayer}).
 */
public final class ShopListener implements Listener {

    private final Plugin plugin;
    private final ShopService service;
    private final ShopRegistry registry;
    private final ShopDialogs dialogs;
    private final DisplayManager displays;

    public ShopListener(final Plugin plugin, final ShopService service, final ShopDialogs dialogs, final DisplayManager displays) {
        this.plugin = plugin;
        this.service = service;
        this.registry = service.registry();
        this.dialogs = dialogs;
        this.displays = displays;
    }

    // ------------------------------------------------------------------ placing

    /** Checks only. Nothing is created here, because a later plugin may still cancel the placement. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlaceCheck(final BlockPlaceEvent event) {
        final Player player = event.getPlayer();
        final Block placed = event.getBlockPlaced();

        // Nobody but the owner may build directly on top of a shop (a block there stops a chest from opening).
        final Shop below = this.registry.at(placed.getRelative(BlockFace.DOWN));
        if (below != null && !below.isOwner(player) && !Permissions.has(player, Permissions.BUILD)) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.shop.blocked-above", Argument.string("owner", below.ownerName())), Sounds.ERROR);
            return;
        }

        final ItemStack hand = event.getItemInHand();
        final UUID packedId = this.service.items().packedIdOf(hand);
        final ShopType type = this.service.items().typeOf(hand);
        if (packedId == null && type == null) {
            return;
        }
        if (!this.service.checkWritable(player)) {
            event.setCancelled(true);
            return;
        }
        // The floating item and text need room above the shop.
        if (!placed.getRelative(BlockFace.UP).isPassable()) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.shop.no-space"), Sounds.ERROR);
            return;
        }

        if (packedId != null) {
            if (!Permissions.has(player, Permissions.MOVE)) {
                event.setCancelled(true);
                Texts.send(player, Msg.of("oshops.common.no-permission"), Sounds.ERROR);
            } else if (this.service.packed(packedId) == null) {
                // Already placed: this is a copy (creative pick-block, dupe glitch...).
                event.setCancelled(true);
                Texts.send(player, Msg.of("oshops.packed.gone"), Sounds.ERROR);
            }
            return;
        }

        if (!Permissions.has(player, Permissions.CREATE)) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.common.no-permission"), Sounds.ERROR);
            return;
        }
        // Completing your own double chest doesn't count as a new shop.
        final Block neighbour = connectedChestHalf(placed);
        final Shop neighbourShop = neighbour == null ? null : this.registry.at(neighbour);
        final boolean extending = type == ShopType.CHEST && neighbourShop != null && neighbourShop.isOwner(player)
            && neighbourShop.type() == ShopType.CHEST && neighbourShop.extension() == null;
        if (!extending) {
            final int limit = this.service.shopLimit(player);
            if (this.service.shopsOf(player.getUniqueId()).size() >= limit) {
                event.setCancelled(true);
                Texts.send(player, Msg.of("oshops.shop.limit", Argument.component("limit", this.service.texts().number(limit, player.locale()))), Sounds.ERROR);
            }
        }
    }

    /** The placement went through: register the shop. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(final BlockPlaceEvent event) {
        final Player player = event.getPlayer();
        final Block placed = event.getBlockPlaced();
        final ShopType type = this.service.items().typeOf(event.getItemInHand());
        final UUID packedId = this.service.items().packedIdOf(event.getItemInHand());

        // A shop record left behind by a block removed without an event (WorldEdit, /setblock...)
        // must not take over whatever is placed here now.
        final Shop stale = this.registry.at(placed);
        if (stale != null) {
            this.plugin.getSLF4JLogger().warn("Removing stale shop record at " + BlockPos.of(placed) + ".");
            this.service.removeBlock(stale, BlockPos.of(placed));
        }

        final Block neighbour = connectedChestHalf(placed);
        final Shop neighbourShop = neighbour == null ? null : this.registry.at(neighbour);

        if (packedId != null) {
            this.placePacked(event, player, placed, packedId, neighbour);
            return;
        }

        if (type == null) {
            // A normal chest must never merge into a shop chest.
            if (neighbourShop != null) {
                this.scheduleUnlink(placed, neighbour);
            }
            return;
        }

        if (type == ShopType.CHEST && neighbourShop != null && neighbourShop.isOwner(player)
            && neighbourShop.type() == ShopType.CHEST && neighbourShop.extension() == null) {
            // Second half of the owner's own shop chest.
            this.service.extend(player, neighbourShop, placed);
            this.service.nextTickAt(neighbourShop.anchor(), () -> {
                if (this.registry.byId(neighbourShop.id()) != null) {
                    this.service.refresh(neighbourShop, false);
                }
            });
            Texts.send(player, Msg.of("oshops.shop.extended"), Sounds.SUCCESS);
            return;
        }

        if (neighbour != null) {
            // Next to a plain chest or someone else's shop: keep both single.
            this.scheduleUnlink(placed, neighbour);
        }

        final Shop shop = this.service.create(player, type, placed);
        final String ownerName = player.getName();
        this.service.nextTickAt(BlockPos.of(placed), () -> {
            if (this.registry.byId(shop.id()) == null) {
                return;
            }
            if (placed.getType() != type.material()) {
                // Something removed the block within the same tick.
                this.service.delete(shop);
                return;
            }
            final BlockState state = placed.getState();
            if (state instanceof final Container container) {
                container.customName(this.service.containerTitle(ownerName));
                container.update(true, false);
            }
            this.service.refresh(shop, false);
        });
        Texts.send(player, Msg.of("oshops.shop.created"), Sounds.SUCCESS);
    }

    private void placePacked(final BlockPlaceEvent event, final Player player, final Block placed, final UUID packedId,
                             final @Nullable Block neighbour) {
        final PackedShop packed = this.service.packed(packedId);
        if (packed == null || ShopType.fromMaterial(placed.getType()) != packed.type()) {
            // Restored by someone else in the meantime; never create a second copy.
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.packed.gone"), Sounds.ERROR);
            return;
        }
        if (neighbour != null) {
            this.scheduleUnlink(placed, neighbour); // packed shops always come back as a single block
        }
        final Shop shop = this.service.unpack(player, packedId, placed);
        if (shop == null) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.packed.gone"), Sounds.ERROR);
            return;
        }
        final byte[] contents = packed.contents();
        final String placedBy = player.getName();
        this.service.nextTickAt(BlockPos.of(placed), () -> {
            if (this.registry.byId(shop.id()) == null) {
                return;
            }
            if (placed.getType() != shop.type().material()) {
                // The block vanished within the same tick: drop everything there instead of losing it.
                this.plugin.getSLF4JLogger().warn("Packed shop " + shop.id() + " lost its block right after placing; dropping its contents at " + shop.anchor() + ".");
                this.service.fillFromPacked(shop, contents, placedBy);
                this.service.delete(shop);
                return;
            }
            final BlockState state = placed.getState();
            if (state instanceof final Container container) {
                container.customName(this.service.containerTitle(shop.ownerName()));
                container.update(true, false);
            }
            this.service.fillFromPacked(shop, contents, placedBy);
            this.service.refresh(shop, false);
        });
        this.plugin.getSLF4JLogger().info(player.getName() + " placed packed shop " + shop.id() + " of " + shop.ownerName() + " at " + shop.anchor() + ".");
        Texts.send(player, Msg.of("oshops.packed.placed", Argument.string("owner", shop.ownerName())), Sounds.SUCCESS);
    }

    /** The block a freshly placed chest connected to, or null if it stayed single. */
    private static @Nullable Block connectedChestHalf(final Block block) {
        if (!(block.getBlockData() instanceof final Chest chest) || chest.getType() == Chest.Type.SINGLE) {
            return null;
        }
        final BlockFace facing = chest.getFacing();
        final BlockFace towards = chest.getType() == Chest.Type.LEFT ? clockwise(facing) : counterClockwise(facing);
        final Block other = block.getRelative(towards);
        return other.getType() == block.getType() ? other : null;
    }

    private static BlockFace clockwise(final BlockFace face) {
        return switch (face) {
            case NORTH -> BlockFace.EAST;
            case EAST -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.WEST;
            case WEST -> BlockFace.NORTH;
            default -> face;
        };
    }

    private static BlockFace counterClockwise(final BlockFace face) {
        return switch (face) {
            case NORTH -> BlockFace.WEST;
            case WEST -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.EAST;
            case EAST -> BlockFace.NORTH;
            default -> face;
        };
    }

    /** A tick later, on the region of both (neighbouring) blocks. */
    private void scheduleUnlink(final Block a, final Block b) {
        this.service.nextTickAt(BlockPos.of(a), () -> {
            makeSingle(a);
            makeSingle(b);
        });
    }

    private static void makeSingle(final Block block) {
        final BlockData data = block.getBlockData();
        if (data instanceof final Chest chest && chest.getType() != Chest.Type.SINGLE) {
            chest.setType(Chest.Type.SINGLE);
            block.setBlockData(chest, false);
        }
    }

    // ------------------------------------------------------------------ breaking

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        final Block block = event.getBlock();
        final Shop shop = this.registry.at(block);
        if (shop == null) {
            return;
        }
        final Player player = event.getPlayer();
        if (!this.service.checkWritable(player)) {
            event.setCancelled(true);
            return;
        }
        final boolean staff = Permissions.has(player, Permissions.BREAK);
        if (!shop.isOwner(player) && !staff) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.shop.not-yours", Argument.string("owner", shop.ownerName())), Sounds.ERROR);
            return;
        }
        if (shop.frozen() && !staff) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.shop.frozen-owner"), Sounds.WARN);
            return;
        }
        if (!staff && this.service.config().breakRequiresEmpty() && !this.service.isEmpty(shop)) {
            event.setCancelled(true);
            Texts.send(player, Msg.of("oshops.shop.not-empty"), Sounds.ERROR);
        }
    }

    /** Runs after every plugin had its say, so nothing is dropped for a break that gets cancelled. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreakDone(final BlockBreakEvent event) {
        final Block block = event.getBlock();
        final Shop shop = this.registry.at(block);
        if (shop == null) {
            return;
        }
        final Player player = event.getPlayer();
        final Location dropAt = block.getLocation().toCenterLocation();

        // Drop this block's contents ourselves and empty it, so items can't vanish (or be dropped twice).
        // For a double chest only the broken half is emptied; the other half keeps its items.
        final Inventory own = ownInventory(block);
        final List<ItemStack> dropped = new java.util.ArrayList<>();
        if (own != null) {
            final ItemStack[] contents = own.getContents();
            own.clear();
            for (final ItemStack stack : contents) {
                if (stack != null && !stack.isEmpty()) {
                    dropped.add(stack.clone());
                    block.getWorld().dropItemNaturally(dropAt, stack.clone());
                }
            }
        }

        // Drop the shop block itself instead of a plain chest/barrel, so the diamond isn't lost.
        event.setDropItems(false);
        if (player.getGameMode() != GameMode.CREATIVE) {
            final ShopType type = ShopType.fromMaterial(block.getType());
            if (type != null) {
                block.getWorld().dropItemNaturally(dropAt, this.service.items().create(type, 1));
            }
        }
        if (!shop.isOwner(player)) {
            this.plugin.getSLF4JLogger().info(player.getName() + " broke a block of " + shop.ownerName() + "'s shop at " + BlockPos.of(block) + ".");
        }
        this.service.logBreak(player, shop, block, dropped);
        this.service.removeBlock(shop, BlockPos.of(block));
        Texts.send(player, Msg.of("oshops.shop.removed"), Sounds.SUCCESS);
    }

    private static @Nullable Inventory ownInventory(final Block block) {
        return ShopService.ownInventory(block);
    }

    // ------------------------------------------------------------------ clicking the block

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(final PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        final Shop shop = this.registry.at(event.getClickedBlock());
        if (shop == null) {
            return;
        }
        final Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return; // can't buy; looking inside is blocked in onOpen
        }
        final ItemStack main = player.getInventory().getItemInMainHand();
        final boolean holdingShopItem = this.service.items().isPluginItem(main);
        final boolean bothHandsEmpty = main.isEmpty() && player.getInventory().getItemInOffHand().isEmpty();
        final boolean mainHand = event.getHand() == EquipmentSlot.HAND;

        if (shop.isOwner(player)) {
            if (shop.frozen() && !Permissions.has(player, Permissions.OPEN)) {
                if (!(player.isSneaking() && !bothHandsEmpty)) {
                    deny(event);
                    if (mainHand) {
                        Texts.send(player, Msg.of("oshops.shop.frozen-owner"), Sounds.WARN);
                    }
                }
                return;
            }
            if (!player.isSneaking() || holdingShopItem) {
                return; // open normally / place blocks
            }
            deny(event);
            if (mainHand) {
                this.openOwnerDialog(player, shop, main);
            }
            return;
        }

        // Not the owner.
        if (player.isSneaking() && !bothHandsEmpty) {
            return; // placing a block against the shop; opening is blocked in onOpen
        }
        if (player.isSneaking() && Permissions.has(player, Permissions.OPEN)) {
            return; // admins can sneak-click with an empty hand to look inside
        }
        deny(event);
        if (mainHand) {
            this.dialogs.openBuy(player, shop);
        }
    }

    private static void deny(final PlayerInteractEvent event) {
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);
    }

    /** Setup dialog for the owner, or for staff via /shop edit. */
    public void openOwnerDialog(final Player player, final Shop shop, final ItemStack hand) {
        if (!hand.isEmpty()) {
            this.dialogs.openSetup(player, shop, List.of(hand.asOne()));
            return;
        }
        final ItemStack current = shop.item();
        if (shop.isConfigured() && current != null) {
            this.dialogs.openSetup(player, shop, List.of(current));
        } else {
            this.dialogs.openSetup(player, shop, this.service.distinctContents(shop, 12));
        }
    }

    // ------------------------------------------------------------------ clicking the floating item

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractEntity(final PlayerInteractEntityEvent event) {
        final Entity clicked = event.getRightClicked();
        if (!(clicked instanceof Interaction)) {
            return;
        }
        final UUID shopId = this.displays.shopIdOf(clicked);
        if (shopId == null) {
            return;
        }
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        final Shop shop = this.registry.byId(shopId);
        if (shop == null) {
            clicked.remove();
            return;
        }
        final Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        if (shop.isOwner(player)) {
            if (shop.frozen() && !Permissions.has(player, Permissions.EDIT)) {
                Texts.send(player, Msg.of("oshops.shop.frozen-owner"), Sounds.WARN);
                return;
            }
            final ItemStack main = player.getInventory().getItemInMainHand();
            this.openOwnerDialog(player, shop, player.isSneaking() && !this.service.items().isPluginItem(main) ? main : ItemStack.empty());
        } else {
            this.dialogs.openBuy(player, shop);
        }
    }

    // ------------------------------------------------------------------ inventory access

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(final InventoryOpenEvent event) {
        final Shop shop = this.shopOf(event.getInventory());
        if (shop == null || !(event.getPlayer() instanceof final Player player)) {
            return;
        }
        final boolean allowed = shop.isOwner(player) ? !shop.frozen() || Permissions.has(player, Permissions.OPEN)
            : Permissions.has(player, Permissions.OPEN);
        if (!allowed) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(final InventoryCloseEvent event) {
        final Shop shop = this.shopOf(event.getInventory());
        if (shop == null) {
            return;
        }
        shop.fullNotified(false);
        this.service.refresh(shop, false);
        if (event.getPlayer() instanceof final Player player && shop.isOwner(player) && !shop.isConfigured()) {
            final List<ItemStack> choices = this.service.distinctContents(shop, 12);
            if (!choices.isEmpty()) {
                final UUID id = shop.id();
                // A dialog can't open while the inventory closes: a tick later, on the player's thread.
                this.service.threads().laterOnPlayer(player, () -> {
                    final Shop current = this.registry.byId(id);
                    if (current != null && player.isOnline() && !current.isConfigured()) {
                        this.dialogs.openSetup(player, current, choices);
                    }
                }, null, 1);
            }
        }
    }

    // ------------------------------------------------------------------ closing dialogs (guideline: death, world change, quit)

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(final org.bukkit.event.entity.PlayerDeathEvent event) {
        this.dialogs.open().closeFor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final org.bukkit.event.player.PlayerChangedWorldEvent event) {
        this.dialogs.open().closeFor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final org.bukkit.event.player.PlayerQuitEvent event) {
        this.dialogs.open().forget(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        this.service.items().discover(player);
        this.service.updateOwnerName(player);
        this.service.deliverQueuedNotifications(player);
    }

    /** The shop an inventory belongs to, if any. Works for single blocks and double chests. */
    public @Nullable Shop shopOf(final Inventory inventory) {
        if (this.registry.isEmpty()) {
            return null;
        }
        final InventoryHolder holder = inventory.getHolder(false);
        if (holder instanceof final Container container) {
            return this.registry.at(container.getBlock());
        }
        if (holder instanceof final DoubleChest doubleChest) {
            final Shop left = doubleChest.getLeftSide(false) instanceof final Container l ? this.registry.at(l.getBlock()) : null;
            if (left != null) {
                return left;
            }
            return doubleChest.getRightSide(false) instanceof final Container r ? this.registry.at(r.getBlock()) : null;
        }
        return null;
    }
}
