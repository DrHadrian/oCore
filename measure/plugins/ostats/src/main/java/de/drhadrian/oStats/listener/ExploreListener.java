package de.drhadrian.oStats.listener;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.Biomes;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.TrackingService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts the biomes and dimensions players visit. Built to cost almost nothing on the hot move
 * event: it returns at once unless the player crossed into another 4x4x4 biome cell (the size the
 * game stores biomes in), then compares the biome with the player's last one by identity; only a
 * real change asks the registry for its name and the tracking service for a set lookup.
 */
public final class ExploreListener implements Listener {

    private final TrackingService tracking;
    private final Biomes biomes;
    private final Threads threads;
    /** Each player's entry is only touched on their own thread, but players are on different threads (Folia). */
    private final Map<UUID, Biome> lastBiome = new ConcurrentHashMap<>();

    public ExploreListener(final TrackingService tracking, final Biomes biomes, final Threads threads) {
        this.tracking = tracking;
        this.biomes = biomes;
        this.threads = threads;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(final PlayerMoveEvent event) {
        final Location from = event.getFrom();
        final Location to = event.getTo();
        if (from.getBlockX() >> 2 == to.getBlockX() >> 2 && from.getBlockY() >> 2 == to.getBlockY() >> 2
            && from.getBlockZ() >> 2 == to.getBlockZ() >> 2 && from.getWorld() == to.getWorld()) {
            return;
        }
        this.biome(event.getPlayer(), to);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(final PlayerTeleportEvent event) {
        final Player player = event.getPlayer();
        if (Bukkit.isOwnedByCurrentRegion(event.getTo())) {
            this.biome(player, event.getTo());
            return;
        }
        // Another region (Folia): its blocks can't be read from here. Checked once the player is there.
        this.lastBiome.remove(player.getUniqueId());
        this.threads.laterOnPlayer(player, () -> this.biome(player, player.getLocation()), null, 1);
    }

    /** After {@link PlayerListener} (registered first) started tracking the player. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        this.dimension(player, player.getWorld());
        this.biome(player, player.getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        this.dimension(event.getPlayer(), event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        this.lastBiome.remove(event.getPlayer().getUniqueId());
    }

    private void biome(final Player player, final Location at) {
        if (!this.biomes.available() || !this.tracking.config().enabled("explore.biomes")) {
            return;
        }
        final World world = at.getWorld();
        if (world == null) {
            return;
        }
        final Biome biome = world.getBiome(at.getBlockX(), at.getBlockY(), at.getBlockZ());
        if (this.lastBiome.put(player.getUniqueId(), biome) == biome) {
            return;
        }
        final String stat = this.biomes.statOf(biome);
        if (stat != null) {
            final UUID id = player.getUniqueId();
            this.threads.onGlobal(() -> this.tracking.visit(id, stat));
        }
    }

    private void dimension(final Player player, final World world) {
        if (!this.tracking.config().enabled("explore.dimensions") || world.getEnvironment() == World.Environment.CUSTOM) {
            return;
        }
        final UUID id = player.getUniqueId();
        final String stat = StatCatalog.DIMENSION + world.getEnvironment().name().toLowerCase(Locale.ROOT);
        this.threads.onGlobal(() -> this.tracking.visit(id, stat));
    }
}
