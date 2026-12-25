package de.drhadrian.oShops.listener;

import de.drhadrian.oShops.shop.ShopService;
import io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * Protects shop containers while the storage is locked (the shops couldn't be loaded, so the normal
 * protection doesn't know them). Shop containers carry a hidden tag for this. Every handler returns
 * right away while the storage works.
 */
public final class LockedStorageListener implements Listener {

    private final ShopService service;

    public LockedStorageListener(final ShopService service) {
        this.service = service;
    }

    private boolean active() {
        return this.service.storage().locked();
    }

    private boolean isShop(final Block block) {
        return this.service.isMarked(block);
    }

    private boolean isShop(final Inventory inventory) {
        final InventoryHolder holder = inventory.getHolder(false);
        if (holder instanceof final Container container) {
            return this.isShop(container.getBlock());
        }
        if (holder instanceof final DoubleChest chest) {
            return chest.getLeftSide(false) instanceof final Container left && this.isShop(left.getBlock())
                || chest.getRightSide(false) instanceof final Container right && this.isShop(right.getBlock());
        }
        return false;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(final InventoryOpenEvent event) {
        if (this.active() && this.isShop(event.getInventory())) {
            event.setCancelled(true);
            if (event.getPlayer() instanceof final Player player) {
                this.service.checkWritable(player); // tells the player why
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        if (this.active() && this.isShop(event.getBlock())) {
            event.setCancelled(true);
            this.service.checkWritable(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(final InventoryMoveItemEvent event) {
        if (this.active() && (this.isShop(event.getSource()) || this.isShop(event.getDestination()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onGolem(final ItemTransportingEntityValidateTargetEvent event) {
        if (this.active() && this.isShop(event.getBlock())) {
            event.setAllowed(false);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        if (this.active()) {
            event.blockList().removeIf(this::isShop);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        if (this.active()) {
            event.blockList().removeIf(this::isShop);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(final EntityChangeBlockEvent event) {
        if (this.active() && this.isShop(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(final BlockBurnEvent event) {
        if (this.active() && this.isShop(event.getBlock())) {
            event.setCancelled(true);
        }
    }
}
