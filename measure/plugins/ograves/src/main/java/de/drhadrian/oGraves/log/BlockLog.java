package de.drhadrian.oGraves.log;

import org.bukkit.Location;
import org.bukkit.block.BlockState;

/**
 * What oGraves itself does to blocks, for a block logger (CoreProtect, see {@link BlockLogs}).
 * Only what the block logger can't see on its own is reported: tombstones being built and taken
 * away by the plugin, and players looting a grave.
 *
 * <p>Called on the thread that owns the location, once the change succeeded. A logger never throws
 * and never stops the action.
 */
public interface BlockLog {

    /** Logs nothing: CoreProtect is missing, turned off in config.yml, or can't be used. */
    BlockLog NONE = new BlockLog() {
        @Override
        public void removed(final String actor, final BlockState before) {
        }

        @Override
        public void placed(final String actor, final BlockState after) {
        }

        @Override
        public void interaction(final String actor, final Location location) {
        }
    };

    /** {@code actor} replaced the block that was {@code before} (captured right before the change). */
    void removed(String actor, BlockState before);

    /** {@code actor} put {@code after} there (captured right after the change). */
    void placed(String actor, BlockState after);

    /**
     * {@code actor} used the block at {@code location} (looting a grave). CoreProtect can only log
     * item moves for real containers, so looting shows up as a click on the head; the items go to
     * the action log and the loot history.
     */
    void interaction(String actor, Location location);
}
