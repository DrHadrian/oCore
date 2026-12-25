package de.drhadrian.oShops.listener;

import de.drhadrian.oShops.shop.ShopRegistry;
import io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;

import java.util.List;

/**
 * Keeps everything except the owner (and admins) away from shop containers.
 * Containers themselves can't be pushed by pistons in vanilla; pistons are only stopped from
 * pushing blocks on top of a shop, which would keep a shop chest from opening.
 */
public final class ProtectionListener implements Listener {

    private final ShopRegistry registry;
    private final ShopListener shops;

    public ProtectionListener(final ShopRegistry registry, final ShopListener shops) {
        this.registry = registry;
        this.shops = shops;
    }

    /** Hoppers, hopper minecarts, droppers... */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(final InventoryMoveItemEvent event) {
        if (this.registry.isEmpty()) {
            return;
        }
        if (this.shops.shopOf(event.getSource()) != null || this.shops.shopOf(event.getDestination()) != null) {
            event.setCancelled(true);
        }
    }

    /** Copper golems sorting items. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onGolem(final ItemTransportingEntityValidateTargetEvent event) {
        if (this.registry.at(event.getBlock()) != null) {
            event.setAllowed(false);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        if (!this.registry.isEmpty()) {
            event.blockList().removeIf(block -> this.registry.at(block) != null);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        if (!this.registry.isEmpty()) {
            event.blockList().removeIf(block -> this.registry.at(block) != null);
        }
    }

    /** Withers, dragons and other mobs that destroy blocks. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(final EntityChangeBlockEvent event) {
        if (!(event.getEntity() instanceof Player) && this.registry.at(event.getBlock()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(final BlockPistonExtendEvent event) {
        if (this.registry.isEmpty()) {
            return;
        }
        final BlockFace move = event.getDirection();
        if (this.landsOnShop(event.getBlock().getRelative(move)) || this.anyLandsOnShop(event.getBlocks(), move)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(final BlockPistonRetractEvent event) {
        if (!this.registry.isEmpty() && this.anyLandsOnShop(event.getBlocks(), event.getDirection().getOppositeFace())) {
            event.setCancelled(true);
        }
    }

    private boolean anyLandsOnShop(final List<Block> blocks, final BlockFace move) {
        for (final Block block : blocks) {
            if (this.landsOnShop(block.getRelative(move))) {
                return true;
            }
        }
        return false;
    }

    private boolean landsOnShop(final Block destination) {
        return this.registry.at(destination.getRelative(BlockFace.DOWN)) != null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(final BlockBurnEvent event) {
        if (this.registry.at(event.getBlock()) != null) {
            event.setCancelled(true);
        }
    }
}
