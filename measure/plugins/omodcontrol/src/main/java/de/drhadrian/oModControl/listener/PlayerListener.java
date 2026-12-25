package de.drhadrian.oModControl.listener;

import de.drhadrian.oModControl.ui.OpenDialogs;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Closes our dialogs on death and world change, and forgets them on quit (guideline §9). */
public final class PlayerListener implements Listener {

    private final OpenDialogs dialogs;

    public PlayerListener(final OpenDialogs dialogs) {
        this.dialogs = dialogs;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        this.dialogs.forget(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        this.dialogs.closeFor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(final PlayerDeathEvent event) {
        this.dialogs.closeFor(event.getPlayer());
    }
}
