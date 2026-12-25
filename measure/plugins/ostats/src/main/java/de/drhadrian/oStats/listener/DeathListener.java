package de.drhadrian.oStats.listener;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.DeathCauses;
import de.drhadrian.oStats.stats.TrackingService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;

/** Counts what players die of (deaths that another plugin cancelled don't count). */
public final class DeathListener implements Listener {

    private final TrackingService tracking;
    private final Threads threads;

    public DeathListener(final TrackingService tracking, final Threads threads) {
        this.tracking = tracking;
        this.threads = threads;
    }

    /** On the player's thread: the cause is read here, counted on the global thread. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(final PlayerDeathEvent event) {
        final java.util.UUID id = event.getEntity().getUniqueId();
        final String cause = DeathCauses.of(event.getDamageSource());
        this.threads.onGlobal(() -> this.tracking.died(id, cause));
    }
}
