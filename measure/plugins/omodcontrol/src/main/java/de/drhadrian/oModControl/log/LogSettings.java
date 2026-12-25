package de.drhadrian.oModControl.log;

import de.drhadrian.oModControl.config.ConfigReader;

/**
 * The {@code logging} section of config.yml. oModControl changes no blocks and moves no items, so
 * nothing of it goes to CoreProtect: the shared {@code logging.coreprotect} switch doesn't exist here.
 *
 * @param files    one line per action in {@code logs/YYYY-MM-DD.log}
 * @param history  keep the actions in the storage ({@code /mods history})
 * @param keepDays delete log files and history entries older than this; 0 keeps them forever
 */
public record LogSettings(boolean files, boolean history, int keepDays) {

    public static final LogSettings DEFAULTS = new LogSettings(true, true, 0);

    public static LogSettings load(final ConfigReader r) {
        return new LogSettings(r.bool("logging.files", DEFAULTS.files()), r.bool("logging.history", DEFAULTS.history()),
            r.integer("logging.keep-days", DEFAULTS.keepDays(), 0, 36_500));
    }
}
