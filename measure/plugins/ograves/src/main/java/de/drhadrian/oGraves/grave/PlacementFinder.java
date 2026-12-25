package de.drhadrian.oGraves.grave;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Finds where a tombstone goes: exactly at the death spot if both its blocks may be replaced,
 * otherwise at the nearest spot around it where they may. Pure logic, so it can be tested without a
 * server; the caller decides which single blocks may be replaced.
 */
public final class PlacementFinder {

    /** Answers whether one block position may be replaced by a tombstone block. */
    @FunctionalInterface
    public interface BlockCheck {
        boolean replaceable(int x, int y, int z);
    }

    /** A spot for the tombstone: its base block; the head goes on the block above. */
    public record Spot(int x, int y, int z) {
    }

    private PlacementFinder() {
    }

    /**
     * @param x      death block x
     * @param y      death block y (the block at the player's feet)
     * @param z      death block z
     * @param minY   lowest buildable y of the world (inclusive)
     * @param maxY   highest buildable y of the world (exclusive)
     * @param radius how far to look around the death spot (0 = only the death spot)
     * @return the spot, or null if there is none within the radius
     */
    public static @Nullable Spot find(final int x, final int y, final int z, final int minY, final int maxY, final int radius,
                                      final BlockCheck check) {
        if (maxY - minY < 2) {
            return null;
        }
        // The tombstone is two blocks tall: keep base and head inside the world.
        final int startY = Math.max(minY, Math.min(y, maxY - 2));
        if (fits(x, startY, z, minY, maxY, check)) {
            return new Spot(x, startY, z);
        }
        final List<int[]> offsets = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx != 0 || dy != 0 || dz != 0) {
                        offsets.add(new int[]{dx, dy, dz});
                    }
                }
            }
        }
        // Nearest first; on a tie prefer staying at the same height, then going up (out of the ground).
        offsets.sort(Comparator.<int[]>comparingInt(o -> o[0] * o[0] + o[1] * o[1] + o[2] * o[2])
            .thenComparingInt(o -> Math.abs(o[1]))
            .thenComparingInt(o -> -o[1])
            .thenComparingInt(o -> o[0])
            .thenComparingInt(o -> o[2]));
        for (final int[] o : offsets) {
            final int cy = startY + o[1];
            if (fits(x + o[0], cy, z + o[2], minY, maxY, check)) {
                return new Spot(x + o[0], cy, z + o[2]);
            }
        }
        return null;
    }

    private static boolean fits(final int x, final int y, final int z, final int minY, final int maxY, final BlockCheck check) {
        return y >= minY && y + 1 < maxY && check.replaceable(x, y, z) && check.replaceable(x, y + 1, z);
    }
}
