package de.drhadrian.oGraves.grave;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Piston;
import org.bukkit.block.data.type.PistonHead;

import java.util.Set;

/**
 * Which blocks a tombstone may replace (they are remembered and put back when the grave goes away).
 *
 * <p>Never replaced:
 * <ul>
 *   <li>blocks with block entity data: containers (so also oShops shops), signs, spawners, beds,
 *       banners, heads (so also other graves), ... Their data can't be restored from a block state;</li>
 *   <li>halves of two-block structures: doors, tall plants, beds, extended pistons and piston heads;</li>
 *   <li>blocks that hold the world together: bedrock, barriers, portals and their frames,
 *       reinforced deepslate.</li>
 * </ul>
 */
public final class BlockRules {

    private static final Set<Material> NEVER = Set.of(
        Material.BEDROCK, Material.BARRIER, Material.END_PORTAL, Material.END_PORTAL_FRAME, Material.END_GATEWAY,
        Material.NETHER_PORTAL, Material.REINFORCED_DEEPSLATE, Material.MOVING_PISTON, Material.STRUCTURE_VOID,
        Material.PISTON_HEAD);

    private BlockRules() {
    }

    public static boolean replaceable(final Block block) {
        if (NEVER.contains(block.getType())) {
            return false;
        }
        final BlockData data = block.getBlockData();
        if (data instanceof Door || data instanceof Bed || data instanceof PistonHead) {
            return false;
        }
        if (data instanceof final Piston piston && piston.isExtended()) {
            return false;
        }
        if (data instanceof final Bisected half) {
            // The other half of a two-block structure (tall grass, sunflowers, ...) is the same block.
            final Block other = block.getRelative(half.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN);
            if (other.getType() == block.getType()) {
                return false;
            }
        }
        return !(block.getState(false) instanceof TileState);
    }
}
