package de.drhadrian.oGraves.grave;

import org.bukkit.block.Block;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory index of all graves: by id, and for graves whose tombstone is in the world also by
 * block (base and head) and by chunk.
 *
 * <p>Every region thread reads it ("is there a grave at this block?") without hopping (Folia), so
 * the maps are concurrent; changes are synchronized, so an index never sees a grave half moved
 * (different regions change different graves at the same time). Same as oShops' registry.
 */
public final class GraveRegistry {

    private final Map<UUID, Grave> byId = new ConcurrentHashMap<>();
    private final Map<BlockPos, Grave> byBlock = new ConcurrentHashMap<>();
    private final Map<BlockPos.ChunkPos, Set<Grave>> byChunk = new ConcurrentHashMap<>();

    public synchronized void add(final Grave grave) {
        this.byId.put(grave.id(), grave);
        this.index(grave);
    }

    public synchronized void remove(final Grave grave) {
        this.unindex(grave);
        this.byId.remove(grave.id());
    }

    /**
     * Indexes the tombstone blocks while {@link Grave#placed()} is true. Call {@link #unindex}
     * before changing that flag and this afterwards.
     */
    public synchronized void index(final Grave grave) {
        if (!grave.placed()) {
            return;
        }
        this.byBlock.put(grave.base(), grave);
        this.byBlock.put(grave.head(), grave);
        this.byChunk.computeIfAbsent(grave.base().chunk(), k -> ConcurrentHashMap.newKeySet()).add(grave);
    }

    public synchronized void unindex(final Grave grave) {
        this.byBlock.remove(grave.base(), grave);
        this.byBlock.remove(grave.head(), grave);
        final Set<Grave> set = this.byChunk.get(grave.base().chunk());
        if (set != null) {
            set.remove(grave);
            if (set.isEmpty()) {
                this.byChunk.remove(grave.base().chunk());
            }
        }
    }

    /** The grave whose tombstone (base or head) is this block, or null. */
    public @Nullable Grave at(final @Nullable Block block) {
        if (block == null || this.byBlock.isEmpty()) {
            return null;
        }
        return this.byBlock.get(BlockPos.of(block));
    }

    public @Nullable Grave at(final BlockPos pos) {
        return this.byBlock.get(pos);
    }

    public @Nullable Grave byId(final UUID id) {
        return this.byId.get(id);
    }

    /** Graves whose tombstone is in this chunk. */
    public Collection<Grave> inChunk(final UUID world, final int chunkX, final int chunkZ) {
        final Set<Grave> set = this.byChunk.get(new BlockPos.ChunkPos(world, chunkX, chunkZ));
        return set == null ? Collections.emptyList() : List.copyOf(set);
    }

    /** Every grave (active and expired). */
    public Collection<Grave> all() {
        return Collections.unmodifiableCollection(this.byId.values());
    }

    /** Graves of one player, oldest first. */
    public List<Grave> ofOwner(final UUID owner) {
        final List<Grave> out = new ArrayList<>();
        for (final Grave grave : this.byId.values()) {
            if (grave.owner().equals(owner)) {
                out.add(grave);
            }
        }
        out.sort(Comparator.comparingLong(Grave::createdAt));
        return out;
    }

    /** True if no tombstone is in the world (protection handlers return early then). */
    public boolean noBlocks() {
        return this.byBlock.isEmpty();
    }

    public boolean isEmpty() {
        return this.byId.isEmpty();
    }
}
