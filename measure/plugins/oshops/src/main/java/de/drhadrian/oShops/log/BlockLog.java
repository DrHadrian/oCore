package de.drhadrian.oShops.log;

import org.bukkit.Location;
import org.bukkit.block.Block;

/**
 * What oShops itself does to blocks and containers, for a block logger (CoreProtect, see
 * {@link BlockLogs}). Only what the block logger can't see on its own is reported: players placing,
 * breaking and opening shops are logged by CoreProtect itself.
 *
 * <p>Every method is called on the thread that owns the location, right before the change, after
 * every check has passed, so a refused action reports nothing. A logger never throws and never
 * stops the action.
 */
public interface BlockLog {

    /** Logs nothing: CoreProtect is missing, turned off in config.yml, or can't be used. */
    BlockLog NONE = new BlockLog() {
        @Override
        public void containerChange(final String actor, final Location location) {
        }

        @Override
        public void blockRemoval(final String actor, final Block block) {
        }
    };

    /** The contents of the container at {@code location} are about to be changed by {@code actor}. */
    void containerChange(String actor, Location location);

    /** {@code block} (and whatever is inside it) is about to be removed by {@code actor}. */
    void blockRemoval(String actor, Block block);
}
