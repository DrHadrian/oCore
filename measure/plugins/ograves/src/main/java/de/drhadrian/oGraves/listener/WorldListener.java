package de.drhadrian.oGraves.listener;

import de.drhadrian.oGraves.display.DisplayManager;
import de.drhadrian.oGraves.grave.BlockPos;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveRegistry;
import de.drhadrian.oGraves.grave.GraveService;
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

import java.util.List;
import java.util.UUID;

/**
 * Shows grave texts with their chunk and removes them again on unload; finishes work that needed
 * a loaded chunk (putting back the blocks of graves that expired while their chunk was unloaded).
 */
public final class WorldListener implements Listener {

    private final GraveService service;
    private final GraveRegistry registry;
    private final DisplayManager displays;

    public WorldListener(final GraveService service) {
        this.service = service;
        this.registry = service.registry();
        this.displays = service.displays();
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
        // Changing blocks or spawning entities while the chunk is still loading is asking for trouble; wait a tick
        // (on the region that owns the chunk, Folia).
        this.service.nextTickAt(new BlockPos(world.getUID(), x << 4, 0, z << 4), () -> {
            if (!world.isChunkLoaded(x, z)) {
                return;
            }
            for (final Grave grave : this.registry.inChunk(world.getUID(), x, z)) {
                this.service.onChunkReady(grave);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(final ChunkUnloadEvent event) {
        final Chunk chunk = event.getChunk();
        for (final Grave grave : this.registry.inChunk(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ())) {
            this.displays.hide(grave.id());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(final WorldUnloadEvent event) {
        final UUID world = event.getWorld().getUID();
        for (final Grave grave : List.copyOf(this.registry.all())) {
            if (grave.base().world().equals(world)) {
                this.displays.hide(grave.id());
            }
        }
    }

    /** Safety net: any grave text that comes back from disk is a leftover and gets removed. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(final EntitiesLoadEvent event) {
        for (final Entity entity : event.getEntities()) {
            this.displays.removeStray(entity);
        }
    }
}
