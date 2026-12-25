package de.drhadrian.oStats.listener;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.command.Permissions;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.stats.VanillaCollector;
import de.drhadrian.oStats.ui.OpenDialogs;
import de.drhadrian.oStats.ui.ProfileMenus;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;

/**
 * Starts and ends sessions, and closes our dialogs and menus when a player dies, changes world or
 * leaves. The events come on the player's own thread (Folia: their region's): what needs the player
 * is read here, the rest runs on the global thread that owns oStats' state, in the order the events
 * came.
 */
public final class PlayerListener implements Listener {

    private final TrackingService tracking;
    private final OpenDialogs dialogs;
    private final ProfileMenus menus;
    private final Threads threads;
    private final VanillaCollector collector;

    public PlayerListener(final TrackingService tracking, final OpenDialogs dialogs, final ProfileMenus menus, final Threads threads,
                          final VanillaCollector collector) {
        this.tracking = tracking;
        this.dialogs = dialogs;
        this.menus = menus;
        this.threads = threads;
        this.collector = collector;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        final UUID id = player.getUniqueId();
        final String name = player.getName();
        final long firstPlayed = player.getFirstPlayed();
        final boolean excluded = player.hasPermission(Permissions.EXCLUDED);
        this.threads.onGlobal(() -> {
            this.tracking.join(id, name, firstPlayed);
            this.tracking.excludedByPermission(id, excluded);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        final Player player = event.getPlayer();
        final UUID id = player.getUniqueId();
        this.dialogs.forget(id);
        // Permissions may have changed while online; the last state is what counts while offline.
        final boolean excluded = player.hasPermission(Permissions.EXCLUDED);
        // The player is still there during the quit event, on their own thread: their last vanilla values are read now.
        final Map<String, Long> readings = this.readings(player);
        this.threads.onGlobal(() -> {
            this.menus.forget(id);
            this.tracking.excludedByPermission(id, excluded);
            this.tracking.quit(id, readings);
        });
    }

    private @Nullable Map<String, Long> readings(final Player player) {
        try {
            return this.collector.collect(player, this.tracking.config()::enabled);
        } catch (final RuntimeException e) {
            this.tracking.logger().error("Could not read the vanilla stats of " + player.getName() + " (" + player.getUniqueId() + ")", e);
            return null;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        this.close(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(final PlayerDeathEvent event) {
        this.close(event.getPlayer());
    }

    private void close(final Player player) {
        this.dialogs.closeFor(player);
        this.threads.onGlobal(() -> this.menus.closeFor(player));
    }
}
