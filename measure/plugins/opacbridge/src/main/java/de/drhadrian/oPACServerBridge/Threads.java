package de.drhadrian.oPACServerBridge;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Where code runs, for Paper and Folia alike (only Paper's region-aware schedulers are used; the
 * classic Bukkit scheduler doesn't exist on Folia).
 *
 * <ul>
 *   <li><b>The global thread</b> owns the plugin's own state (its registries, caches, services, menus):
 *       Paper's main thread, Folia's global region thread. Everything that changes that state runs
 *       there.</li>
 *   <li><b>A player's thread</b> is the only place to touch that player: read their statistics, open
 *       or change their inventory, show a dialog, play a sound. On Paper also the main thread; on
 *       Folia the thread of the region the player is in.</li>
 *   <li><b>A block's thread</b> ({@link #atLocation}) is the only place to touch blocks, chests and signs
 *       at a location; on Folia the thread of that location's region. Other entities: {@link #onEntity}.</li>
 *   <li><b>Async</b> for slow work that touches nothing of the game: files and network.</li>
 * </ul>
 * Tasks for a disabled plugin or a player who left are dropped.
 */
public final class Threads {

    /** The instance static helpers (e.g. sending a message with its sound) use to reach a player's thread; set while the plugin is enabled. */
    private static volatile @Nullable Threads current;

    private final Plugin plugin;

    public Threads(final Plugin plugin) {
        this.plugin = plugin;
    }

    /** Makes {@code threads} the one static helpers use (null: none, tasks then run where they are called). */
    public static void install(final @Nullable Threads threads) {
        current = threads;
    }

    /** Runs {@code task} on the player's thread (now, if this is it); without an installed instance, right here. */
    public static void forPlayer(final Player player, final Runnable task) {
        final Threads threads = current;
        if (threads == null) {
            task.run();
        } else {
            threads.onPlayer(player, task);
        }
    }

    private boolean enabled() {
        return this.plugin.isEnabled();
    }

    /** Runs {@code task} on a later tick of the global thread; dropped once the plugin is disabled. */
    public Executor global() {
        return task -> {
            if (this.enabled()) {
                try {
                    Bukkit.getGlobalRegionScheduler().execute(this.plugin, task);
                } catch (final IllegalPluginAccessException e) {
                    // disabled in the meantime
                }
            }
        };
    }

    /** Runs {@code task} on the global thread: now if this is it, otherwise on its next tick. */
    public void onGlobal(final Runnable task) {
        if (Bukkit.isGlobalTickThread()) {
            task.run();
        } else {
            this.global().execute(task);
        }
    }

    /** Slow work off every game thread (files, network). */
    public Executor async() {
        return task -> {
            if (this.enabled()) {
                try {
                    Bukkit.getAsyncScheduler().runNow(this.plugin, scheduled -> task.run());
                } catch (final IllegalPluginAccessException e) {
                    // disabled in the meantime
                }
            }
        };
    }

    /** Runs {@code task} on the player's thread: now if this thread owns the player, otherwise scheduled; dropped if they leave first. */
    public void onPlayer(final Player player, final Runnable task) {
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            task.run();
            return;
        }
        this.laterOnPlayer(player, task, null, 0);
    }

    /** {@link #onPlayer(Player, Runnable)} for a player by id; nothing happens when they aren't online. */
    public void onPlayer(final UUID id, final Runnable task) {
        final Player player = Bukkit.getPlayer(id);
        if (player != null) {
            this.onPlayer(player, task);
        }
    }

    /**
     * Runs {@code task} on the player's thread after {@code delayTicks} (at least the next tick);
     * {@code gone} runs instead (on some thread) when the player left first.
     */
    public void laterOnPlayer(final Player player, final Runnable task, final @Nullable Runnable gone, final long delayTicks) {
        if (!this.enabled()) {
            return;
        }
        try {
            final ScheduledTask scheduled = delayTicks <= 0
                ? player.getScheduler().run(this.plugin, t -> task.run(), gone)
                : player.getScheduler().runDelayed(this.plugin, t -> task.run(), gone, delayTicks);
            if (scheduled == null && gone != null) {
                gone.run(); // the player isn't there any more
            }
        } catch (final IllegalPluginAccessException e) {
            // disabled in the meantime
        }
    }

    /**
     * Runs {@code task} on the thread that owns the block at {@code location} (blocks, chests, signs
     * there): now if this thread owns it, otherwise on that region's next tick.
     */
    public void atLocation(final Location location, final Runnable task) {
        if (Bukkit.isOwnedByCurrentRegion(location)) {
            task.run();
            return;
        }
        if (!this.enabled()) {
            return;
        }
        try {
            Bukkit.getRegionScheduler().execute(this.plugin, location, task);
        } catch (final IllegalPluginAccessException e) {
            // disabled in the meantime
        }
    }

    /**
     * Runs {@code task} on the thread that owns {@code entity} (any entity; players: {@link #onPlayer}):
     * now if this thread owns it, otherwise scheduled; {@code gone} runs instead when the entity was removed first.
     */
    public void onEntity(final Entity entity, final Runnable task, final @Nullable Runnable gone) {
        if (Bukkit.isOwnedByCurrentRegion(entity)) {
            task.run();
            return;
        }
        if (!this.enabled()) {
            return;
        }
        try {
            final ScheduledTask scheduled = entity.getScheduler().run(this.plugin, t -> task.run(), gone);
            if (scheduled == null && gone != null) {
                gone.run(); // the entity isn't there any more
            }
        } catch (final IllegalPluginAccessException e) {
            // disabled in the meantime
        }
    }

    /** A repeating task that can be stopped. */
    public interface Repeating {
        /** Stops it; a run already started finishes, no further runs happen. */
        void cancel();
    }

    /** A repeating task on the global thread. */
    public Repeating timer(final Runnable task, final long delayTicks, final long periodTicks) {
        final AtomicBoolean stopped = new AtomicBoolean();
        final ScheduledTask scheduled = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this.plugin, t -> {
            if (!stopped.get()) {
                task.run();
            }
        }, Math.max(1, delayTicks), Math.max(1, periodTicks));
        return () -> stop(stopped, scheduled);
    }

    /** A repeating async task (for work that only touches files or the network). */
    public Repeating asyncTimer(final Runnable task, final long delayMillis, final long periodMillis) {
        final AtomicBoolean stopped = new AtomicBoolean();
        final ScheduledTask scheduled = Bukkit.getAsyncScheduler().runAtFixedRate(this.plugin, t -> {
            if (!stopped.get()) {
                task.run();
            }
        }, Math.max(1, delayMillis), Math.max(1, periodMillis), TimeUnit.MILLISECONDS);
        return () -> stop(stopped, scheduled);
    }

    /** The flag stops it for sure; the scheduler is told too, where it supports that (test servers may not). */
    private static void stop(final AtomicBoolean stopped, final ScheduledTask scheduled) {
        stopped.set(true);
        try {
            scheduled.cancel();
        } catch (final RuntimeException e) {
            // the flag is enough
        }
    }
}
