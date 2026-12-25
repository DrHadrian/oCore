package de.drhadrian.oGraves.log;

import net.coreprotect.CoreProtect;
import net.coreprotect.CoreProtectAPI;
import org.bukkit.Location;
import org.bukkit.block.BlockState;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Logs to CoreProtect. The only class that uses CoreProtect's classes: it is loaded only after
 * {@link BlockLogs} found the CoreProtect plugin, so oGraves runs without CoreProtect installed.
 */
final class CoreProtectLog implements BlockLog {

    /** The oldest CoreProtect API this works with (API 12 = CoreProtect 24.0). */
    static final int MIN_API = 12;
    private static final long WARN_EVERY_MS = 10 * 60 * 1000L;

    private final CoreProtectAPI api;
    private final Logger logger;
    private final AtomicLong lastWarning = new AtomicLong();

    private CoreProtectLog(final CoreProtectAPI api, final Logger logger) {
        this.api = api;
        this.logger = logger;
    }

    /** Connects to {@code plugin}, which {@link BlockLogs} checked is the CoreProtect plugin. */
    static BlockLogs.Resolved connect(final Plugin plugin, final Logger logger) {
        final String version = plugin.getPluginMeta().getVersion();
        if (!(plugin instanceof final CoreProtect coreProtect)) {
            return new BlockLogs.Resolved(BlockLog.NONE, BlockLogs.State.FAILED, version, 0);
        }
        final CoreProtectAPI api = coreProtect.getAPI();
        if (api == null) {
            return new BlockLogs.Resolved(BlockLog.NONE, BlockLogs.State.FAILED, version, 0);
        }
        final int apiVersion = api.APIVersion();
        if (apiVersion < MIN_API) {
            return new BlockLogs.Resolved(BlockLog.NONE, BlockLogs.State.TOO_OLD, version, apiVersion);
        }
        if (!api.isEnabled()) {
            return new BlockLogs.Resolved(BlockLog.NONE, BlockLogs.State.API_OFF, version, apiVersion);
        }
        return new BlockLogs.Resolved(new CoreProtectLog(api, logger), BlockLogs.State.ACTIVE, version, apiVersion);
    }

    @Override
    public void removed(final String actor, final BlockState before) {
        try {
            if (!this.api.logRemoval(actor, before)) {
                this.warn("the removal of the block at " + describe(before.getLocation()) + " by " + actor, null);
            }
        } catch (final RuntimeException | LinkageError e) {
            this.warn("the removal of the block at " + describe(before.getLocation()) + " by " + actor, e);
        }
    }

    @Override
    public void placed(final String actor, final BlockState after) {
        try {
            if (!this.api.logPlacement(actor, after)) {
                this.warn("the placement of the block at " + describe(after.getLocation()) + " by " + actor, null);
            }
        } catch (final RuntimeException | LinkageError e) {
            this.warn("the placement of the block at " + describe(after.getLocation()) + " by " + actor, e);
        }
    }

    @Override
    public void interaction(final String actor, final Location location) {
        try {
            if (!this.api.logInteraction(actor, location)) {
                this.warn("the use of the grave at " + describe(location) + " by " + actor, null);
            }
        } catch (final RuntimeException | LinkageError e) {
            this.warn("the use of the grave at " + describe(location) + " by " + actor, e);
        }
    }

    /** At most one warning every ten minutes; the action itself always stays done. */
    private void warn(final String what, final @Nullable Throwable error) {
        final long now = System.currentTimeMillis();
        final long last = this.lastWarning.get();
        if (now - last < WARN_EVERY_MS || !this.lastWarning.compareAndSet(last, now)) {
            return;
        }
        final String message = "CoreProtect did not log " + what + "."
            + " Further warnings like this are held back for ten minutes.";
        if (error == null) {
            this.logger.warn(message);
        } else {
            this.logger.warn(message, error);
        }
    }

    private static String describe(final Location location) {
        return (location.getWorld() == null ? "?" : location.getWorld().getName())
            + " " + location.getBlockX() + ", " + location.getBlockY() + ", " + location.getBlockZ();
    }
}
