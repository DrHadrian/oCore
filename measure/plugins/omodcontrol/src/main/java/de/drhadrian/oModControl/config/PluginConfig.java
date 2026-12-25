package de.drhadrian.oModControl.config;

import de.drhadrian.oModControl.check.CheckSettings;
import de.drhadrian.oModControl.log.LogSettings;
import de.drhadrian.oModControl.pack.PackSettings;
import org.bukkit.configuration.file.FileConfiguration;
import org.slf4j.Logger;

import java.util.List;

/**
 * Snapshot of config.yml values. Rebuilt on reload.
 *
 * @param prefixName display name in the chat prefix ({@code Mods »}); plain text
 * @param check      the mod check's settings
 * @param logging    what is logged and how long
 * @param pack       the modpack's settings
 * @param problems   invalid values found while loading, for the status check
 */
public record PluginConfig(String prefixName, CheckSettings check, LogSettings logging, PackSettings pack, List<ConfigProblem> problems) {

    public static final String DEFAULT_PREFIX = "Mods";
    /** Longest prefix name (it starts every chat message). */
    public static final int MAX_PREFIX = 32;

    public PluginConfig {
        problems = List.copyOf(problems);
    }

    /**
     * Reads and validates config.yml. Invalid values are reported (key, bad value, default used)
     * and replaced by their default; see {@link #problems()}.
     */
    public static PluginConfig load(final FileConfiguration c, final Logger logger) {
        final ConfigReader r = new ConfigReader(c, logger, "config.yml");
        String prefixName = r.string("prefix-name", DEFAULT_PREFIX).trim();
        if (prefixName.isEmpty() || prefixName.length() > MAX_PREFIX) {
            r.problem("prefix-name", prefixName, "1 to " + MAX_PREFIX + " characters", DEFAULT_PREFIX);
            prefixName = DEFAULT_PREFIX;
        }
        final CheckSettings check = CheckSettings.load(r);
        final LogSettings logging = LogSettings.load(r);
        final PackSettings pack = PackSettings.load(r);
        return new PluginConfig(prefixName, check, logging, pack, r.problems());
    }
}
