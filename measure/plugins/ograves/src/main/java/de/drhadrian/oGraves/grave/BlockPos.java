package de.drhadrian.oGraves.grave;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Immutable block position that does not hold a reference to the world object.
 */
public record BlockPos(UUID world, int x, int y, int z) {

    public static BlockPos of(final Block block) {
        return new BlockPos(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    public @Nullable World bukkitWorld() {
        return Bukkit.getWorld(this.world);
    }

    public @Nullable Block block() {
        final World w = this.bukkitWorld();
        return w == null ? null : w.getBlockAt(this.x, this.y, this.z);
    }

    public boolean isLoaded() {
        final World w = this.bukkitWorld();
        return w != null && w.isChunkLoaded(this.x >> 4, this.z >> 4);
    }

    /**
     * True if this thread may touch the block: its chunk is loaded and this thread ticks the region
     * that owns it (Paper: the main thread; Folia: that region's thread).
     */
    public boolean ownedHere() {
        final World w = this.bukkitWorld();
        return w != null && w.isChunkLoaded(this.x >> 4, this.z >> 4) && Bukkit.isOwnedByCurrentRegion(new Location(w, this.x, this.y, this.z));
    }

    /** The block {@code dy} blocks above (negative: below). */
    public BlockPos up(final int dy) {
        return new BlockPos(this.world, this.x, this.y + dy, this.z);
    }

    public ChunkPos chunk() {
        return new ChunkPos(this.world, this.x >> 4, this.z >> 4);
    }

    /** Center of the block (x/z) at the bottom of the block (y). */
    public @Nullable Location center() {
        final World w = this.bukkitWorld();
        return w == null ? null : new Location(w, this.x + 0.5, this.y, this.z + 0.5);
    }

    @Override
    public String toString() {
        final World w = this.bukkitWorld();
        return (w == null ? this.world.toString() : w.getName()) + " " + this.x + ", " + this.y + ", " + this.z;
    }

    public record ChunkPos(UUID world, int x, int z) {
    }
}
