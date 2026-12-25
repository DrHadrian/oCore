package de.drhadrian.oGraves.listener;

import de.drhadrian.oGraves.grave.GraveService;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;

/**
 * Protects tombstones while the storage is locked (the graves couldn't be loaded, so the normal
 * protection doesn't know them). Tombstone heads carry a hidden tag for this. Every handler returns
 * right away while the storage works.
 */
public final class LockedStorageListener implements Listener {

    private final GraveService service;

    public LockedStorageListener(final GraveService service) {
        this.service = service;
    }

    private boolean active() {
        return this.service.storage().locked();
    }

    private boolean isGrave(final Block block) {
        return this.service.isMarked(block);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(final PlayerInteractEvent event) {
        if (this.active() && event.getAction() == Action.RIGHT_CLICK_BLOCK && event.getClickedBlock() != null
            && this.isGrave(event.getClickedBlock())) {
            event.setCancelled(true);
            this.service.checkWritable(event.getPlayer()); // tells the player why
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        if (this.active() && this.isGrave(event.getBlock())) {
            event.setCancelled(true);
            this.service.checkWritable(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        if (this.active()) {
            event.blockList().removeIf(this::isGrave);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        if (this.active()) {
            event.blockList().removeIf(this::isGrave);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(final EntityChangeBlockEvent event) {
        if (this.active() && this.isGrave(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(final BlockPistonExtendEvent event) {
        if (this.active() && event.getBlocks().stream().anyMatch(this::isGrave)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(final BlockPistonRetractEvent event) {
        if (this.active() && event.getBlocks().stream().anyMatch(this::isGrave)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(final BlockBurnEvent event) {
        if (this.active() && this.isGrave(event.getBlock())) {
            event.setCancelled(true);
        }
    }
}
