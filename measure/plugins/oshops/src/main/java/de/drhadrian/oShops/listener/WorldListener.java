package de.drhadrian.oShops.listener;

import de.drhadrian.oShops.display.DisplayManager;
import de.drhadrian.oShops.shop.BlockPos;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopRegistry;
import de.drhadrian.oShops.shop.ShopService;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

/**
 * Spawns shop displays with their chunk and removes them again on unload.
 */
public final class WorldListener implements Listener {

    private final ShopService service;
    private final ShopRegistry registry;
    private final DisplayManager displays;

    public WorldListener(final ShopService service, final DisplayManager displays) {
        this.service = service;
        this.registry = service.registry();
        this.displays = displays;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(final ChunkLoadEvent event) {
        final Chunk chunk = event.getChunk();
        if (this.registry.inChunk(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ()).isEmpty()) {
            return;
        }
        final World world = chunk.getWorld();
        final int x = chunk.getX();
        final int z = chunk.getZ();
        // Spawning entities while the chunk is still loading is asking for trouble; wait a tick
        // (on the region that owns the chunk, Folia).
        this.service.nextTickAt(new BlockPos(world.getUID(), x << 4, 0, z << 4), () -> {
            if (!world.isChunkLoaded(x, z)) {
                return;
            }
            for (final Shop shop : this.registry.inChunk(world.getUID(), x, z)) {
                this.service.onChunkReady(shop);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(final ChunkUnloadEvent event) {
        final Chunk chunk = event.getChunk();
        for (final Shop shop : this.registry.inChunk(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ())) {
            this.displays.forget(shop);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(final WorldUnloadEvent event) {
        final java.util.UUID world = event.getWorld().getUID();
        for (final Shop shop : java.util.List.copyOf(this.registry.all())) {
            if (shop.anchor().world().equals(world)) {
                this.displays.forget(shop);
            }
        }
    }

    /** Safety net: anything tagged by us that comes back from disk is a leftover and gets removed. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(final EntitiesLoadEvent event) {
        for (final Entity entity : event.getEntities()) {
            this.displays.removeStray(entity);
        }
    }
}
