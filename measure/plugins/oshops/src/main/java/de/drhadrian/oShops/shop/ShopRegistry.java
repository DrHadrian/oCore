package de.drhadrian.oShops.shop;

import org.bukkit.block.Block;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory index of all shops. Every region thread reads it ("is there a shop at this block?")
 * without hopping, so the maps are concurrent; changes are synchronized, so an index never sees a
 * shop half moved (Folia: different regions change different shops at the same time).
 */
public final class ShopRegistry {

    private final Map<UUID, Shop> byId = new ConcurrentHashMap<>();
    private final Map<BlockPos, Shop> byBlock = new ConcurrentHashMap<>();
    private final Map<BlockPos.ChunkPos, Set<Shop>> byChunk = new ConcurrentHashMap<>();

    public synchronized void add(final Shop shop) {
        this.byId.put(shop.id(), shop);
        this.index(shop);
    }

    public synchronized void remove(final Shop shop) {
        this.unindex(shop);
        this.byId.remove(shop.id());
    }

    /** Call before changing a shop's anchor/extension, then {@link #index(Shop)} afterwards. */
    public synchronized void unindex(final Shop shop) {
        this.byBlock.remove(shop.anchor());
        if (shop.extension() != null) {
            this.byBlock.remove(shop.extension());
        }
        final Set<Shop> set = this.byChunk.get(shop.anchor().chunk());
        if (set != null) {
            set.remove(shop);
            if (set.isEmpty()) {
                this.byChunk.remove(shop.anchor().chunk());
            }
        }
    }

    public synchronized void index(final Shop shop) {
        this.byBlock.put(shop.anchor(), shop);
        if (shop.extension() != null) {
            this.byBlock.put(shop.extension(), shop);
        }
        this.byChunk.computeIfAbsent(shop.anchor().chunk(), k -> ConcurrentHashMap.newKeySet()).add(shop);
    }

    public @Nullable Shop at(final @Nullable Block block) {
        if (block == null || this.byBlock.isEmpty()) {
            return null;
        }
        return this.byBlock.get(BlockPos.of(block));
    }

    public @Nullable Shop at(final BlockPos pos) {
        return this.byBlock.get(pos);
    }

    public @Nullable Shop byId(final UUID id) {
        return this.byId.get(id);
    }

    public Collection<Shop> inChunk(final UUID world, final int chunkX, final int chunkZ) {
        final Set<Shop> set = this.byChunk.get(new BlockPos.ChunkPos(world, chunkX, chunkZ));
        return set == null ? Collections.emptyList() : java.util.List.copyOf(set);
    }

    public Collection<Shop> all() {
        return Collections.unmodifiableCollection(this.byId.values());
    }

    public boolean isEmpty() {
        return this.byId.isEmpty();
    }
}
