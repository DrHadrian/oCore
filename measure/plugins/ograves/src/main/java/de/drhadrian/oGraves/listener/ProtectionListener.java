package de.drhadrian.oGraves.listener;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import de.drhadrian.oGraves.grave.GraveRegistry;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.StructureGrowEvent;

import java.util.List;

/**
 * Tombstones can't be destroyed or moved: not by explosions, pistons, flowing water or lava, fire,
 * mobs, falling blocks, growing trees or block updates. Players are handled by the grave listener
 * (breaking is cancelled there).
 */
public final class ProtectionListener implements Listener {

    private final GraveRegistry registry;

    public ProtectionListener(final GraveRegistry registry) {
        this.registry = registry;
    }

    private boolean isGrave(final Block block) {
        return this.registry.at(block) != null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        if (!this.registry.noBlocks()) {
            event.blockList().removeIf(this::isGrave);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        if (!this.registry.noBlocks()) {
            event.blockList().removeIf(this::isGrave);
        }
    }

    /** Withers, the dragon, endermen, ravagers, falling blocks landing in a tombstone, ... */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(final EntityChangeBlockEvent event) {
        if (this.isGrave(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(final BlockPistonExtendEvent event) {
        if (this.registry.noBlocks()) {
            return;
        }
        if (this.isGrave(event.getBlock().getRelative(event.getDirection())) || this.anyGrave(event.getBlocks())
            || this.anyLandsOnGrave(event.getBlocks(), event.getDirection())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(final BlockPistonRetractEvent event) {
        if (!this.registry.noBlocks() && this.anyGrave(event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    private boolean anyGrave(final List<Block> blocks) {
        for (final Block block : blocks) {
            if (this.isGrave(block)) {
                return true;
            }
        }
        return false;
    }

    private boolean anyLandsOnGrave(final List<Block> blocks, final BlockFace move) {
        for (final Block block : blocks) {
            if (this.isGrave(block.getRelative(move))) {
                return true;
            }
        }
        return false;
    }

    /** Water and lava flowing into a tombstone block. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFlow(final BlockFromToEvent event) {
        if (!this.registry.noBlocks() && this.isGrave(event.getToBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(final BlockBurnEvent event) {
        if (this.isGrave(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /** Blocks destroyed by game logic (e.g. losing their support). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDestroy(final BlockDestroyEvent event) {
        if (this.isGrave(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /** Trees and huge mushrooms growing into a tombstone. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onGrow(final StructureGrowEvent event) {
        if (!this.registry.noBlocks()) {
            event.getBlocks().removeIf((final BlockState state) -> this.isGrave(state.getBlock()));
        }
    }
}
