package de.drhadrian.oPACServerBridge.claims;

/** Packs chunk coordinates into one long: x in the high 32 bits, z in the low 32 bits. */
public final class ChunkPos {
    private ChunkPos() {
    }

    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    public static int x(long packed) {
        return (int) (packed >> 32);
    }

    public static int z(long packed) {
        return (int) packed;
    }
}
