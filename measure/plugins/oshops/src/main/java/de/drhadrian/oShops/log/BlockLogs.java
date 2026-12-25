package de.drhadrian.oShops.log;

import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Picks the block logger on startup and on {@code /shop reload}: CoreProtect when it is installed,
 * usable and {@code logging.coreprotect} is on, otherwise {@link BlockLog#NONE}. CoreProtect is an
 * optional soft dependency; nothing of it is loaded unless the plugin is there.
 */
public final class BlockLogs {

    /** Name of the plugin in its descriptor. */
    public static final String PLUGIN = "CoreProtect";
    /** Main class of the real CoreProtect plugin; checked by name, so the class is never loaded without it. */
    private static final String MAIN_CLASS = "net.coreprotect.CoreProtect";

    /** Whether CoreProtect gets the logs, and if not, why. */
    public enum State {
        /** Logging to CoreProtect. */
        ACTIVE,
        /** {@code logging.coreprotect: false} in config.yml. */
        OFF,
        /** CoreProtect is not installed (or not enabled). */
        MISSING,
        /** CoreProtect's API is turned off in its own config. */
        API_OFF,
        /** CoreProtect is older than {@link #minApi()}. */
        TOO_OLD,
        /** Something else went wrong; the server log says what. */
        FAILED
    }

    /**
     * @param version    CoreProtect's version, null when it isn't installed
     * @param apiVersion CoreProtect's API version, 0 when unknown
     */
    public record Resolved(BlockLog log, State state, @Nullable String version, int apiVersion) {
    }

    private BlockLogs() {
    }

    /** The oldest CoreProtect API version oShops works with. */
    public static int minApi() {
        return 12; // keep in sync with CoreProtectLog.MIN_API (not referenced, so the class stays unloaded)
    }

    /** Finds CoreProtect and logs one line about the result. Never throws. */
    public static Resolved resolve(final Server server, final boolean enabled, final Logger logger) {
        final Plugin plugin = server.getPluginManager().getPlugin(PLUGIN);
        final String version = plugin == null ? null : plugin.getPluginMeta().getVersion();
        final Resolved resolved;
        if (!enabled) {
            resolved = new Resolved(BlockLog.NONE, State.OFF, version, 0);
        } else if (plugin == null || !plugin.isEnabled()) {
            resolved = new Resolved(BlockLog.NONE, State.MISSING, null, 0);
        } else if (!MAIN_CLASS.equals(plugin.getClass().getName())) {
            logger.warn("The plugin called CoreProtect (" + plugin.getClass().getName() + ") is not CoreProtect; nothing is logged to it.");
            resolved = new Resolved(BlockLog.NONE, State.FAILED, version, 0);
        } else {
            Resolved connected;
            try {
                connected = CoreProtectLog.connect(plugin, logger);
                if (connected.state() == State.FAILED) {
                    logger.warn("Could not connect to CoreProtect " + version + " (it offers no API); nothing is logged to it.");
                }
            } catch (final RuntimeException | LinkageError e) {
                logger.warn("Could not connect to CoreProtect " + version + "; nothing is logged to it.", e);
                connected = new Resolved(BlockLog.NONE, State.FAILED, version, 0);
            }
            resolved = connected;
        }
        switch (resolved.state()) {
            case ACTIVE -> logger.info("Logging purchases and shop pickups to CoreProtect " + version + ".");
            case OFF -> {
                if (version != null) {
                    logger.info("CoreProtect is installed, but logging to it is turned off (logging.coreprotect in config.yml).");
                }
            }
            case MISSING -> {
                // Optional: nothing to say.
            }
            case API_OFF -> logger.warn("CoreProtect " + version + " has its API turned off (api-enabled in its config.yml); nothing is logged to it.");
            case TOO_OLD -> logger.warn("CoreProtect " + version + " is too old (API " + resolved.apiVersion() + ", needs " + minApi()
                + " or newer, CoreProtect 24.0+); nothing is logged to it.");
            case FAILED -> {
                // Logged above, with the reason.
            }
        }
        return resolved;
    }
}
