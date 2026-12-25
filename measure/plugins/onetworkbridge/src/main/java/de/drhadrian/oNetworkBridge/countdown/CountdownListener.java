package de.drhadrian.oNetworkBridge.countdown;

import de.drhadrian.oNetworkBridge.Threads;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Players joining and leaving during a countdown, and the clean-stop hook.
 *
 * <p><b>The stop hook</b> (Paper and Folia 26.3, read from their source): {@code stopServer()}
 * disables the plugins before it kicks the players, and a plugin's own {@link PluginDisableEvent}
 * fires before {@code setEnabled(false)}: the plugin is still enabled (it may send plugin messages),
 * its listeners and channels are still registered and the players are still connected. In
 * {@code onDisable} sending is no longer allowed. {@code Server#isStopping()} is already true then,
 * so a plugin reload or a disable by another plugin never says "stopping".
 */
public final class CountdownListener implements Listener {

    private final Plugin plugin;
    private final Threads threads;
    private final CountdownService countdowns;
    private final BooleanSupplier stopping;

    /** @param stopping whether the server is stopping ({@code Server#isStopping()}) */
    public CountdownListener(final Plugin plugin, final Threads threads, final CountdownService countdowns, final BooleanSupplier stopping) {
        this.plugin = plugin;
        this.threads = threads;
        this.countdowns = countdowns;
        this.stopping = stopping;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        final UUID id = event.getPlayer().getUniqueId();
        this.threads.onGlobal(() -> this.countdowns.playerJoined(id)); // the countdown belongs to the global thread
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        final UUID id = event.getPlayer().getUniqueId();
        this.countdowns.playerLeft(id); // only forgets the player's boss bar (a concurrent map)
    }

    /** Our own disable event while the server stops: the last moment the proxy can still be told. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDisable(final PluginDisableEvent event) {
        if (event.getPlugin() == this.plugin && this.stopping.getAsBoolean()) {
            this.countdowns.serverStopping();
        }
    }
}
