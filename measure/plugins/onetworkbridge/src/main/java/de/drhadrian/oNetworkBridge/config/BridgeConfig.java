package de.drhadrian.oNetworkBridge.config;

import de.drhadrian.oNetworkBridge.countdown.Durations;
import de.drhadrian.oNetworkBridge.countdown.EndAction;
import org.bukkit.configuration.ConfigurationSection;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The settings from config.yml, read once per load and replaced as a whole (immutable, so any
 * thread may read it). Invalid values log a warning and fall back to the default.
 *
 * @param announceAt     seconds left at which chat announces the countdown, largest first, no duplicates
 * @param secret         {@code proxy.secret}: the network's request secret for servers outside Pelican (the environment
 *                       variable wins); never logged or shown, also not by {@link #toString()}
 */
public record BridgeConfig(String prefixName, String serverName, List<Integer> announceAt, boolean bossBar, boolean title,
                           int titleFromSeconds, boolean sound, EndAction endAction, int shutdownDelaySeconds, String secret,
                           List<ConfigProblem> problems) {

    public static final String DEFAULT_PREFIX = "Network";
    public static final List<Integer> DEFAULT_MARKS = List.of(600, 300, 120, 60, 30, 10, 5, 4, 3, 2, 1);
    public static final int DEFAULT_TITLE_FROM = 10;
    public static final int DEFAULT_SHUTDOWN_DELAY = 3;
    /** The longest wait before a shutdown at the end of a countdown. */
    public static final int MAX_SHUTDOWN_DELAY = 60;
    /** Velocity server names: letters, digits, '-', '_' and '.', at most 64 characters. */
    private static final Pattern SERVER_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int MAX_PREFIX = 32;

    public BridgeConfig {
        announceAt = List.copyOf(announceAt);
        problems = List.copyOf(problems);
    }

    /** Like the generated one, but the secret is never part of it (configs may end up in logs). */
    @Override
    public String toString() {
        return "BridgeConfig[prefixName=" + this.prefixName + ", serverName=" + this.serverName + ", announceAt=" + this.announceAt
            + ", bossBar=" + this.bossBar + ", title=" + this.title + ", titleFromSeconds=" + this.titleFromSeconds + ", sound=" + this.sound
            + ", endAction=" + this.endAction + ", shutdownDelaySeconds=" + this.shutdownDelaySeconds + ", secret="
            + (this.secret.isEmpty() ? "(none)" : "(set)") + ", problems=" + this.problems + "]";
    }

    /** The defaults, used when config.yml can't be read. */
    public static BridgeConfig defaults(final List<ConfigProblem> problems) {
        return new BridgeConfig(DEFAULT_PREFIX, "", DEFAULT_MARKS, true, true, DEFAULT_TITLE_FROM, true, EndAction.NONE,
            DEFAULT_SHUTDOWN_DELAY, "", problems);
    }

    public static BridgeConfig load(final ConfigurationSection yaml, final Logger logger) {
        final ConfigReader reader = new ConfigReader(yaml, logger, "config.yml");

        String prefix = reader.string("prefix-name", DEFAULT_PREFIX).strip();
        if (prefix.isEmpty() || prefix.length() > MAX_PREFIX) {
            reader.problem("prefix-name", prefix, "a name of 1 to " + MAX_PREFIX + " characters", DEFAULT_PREFIX);
            prefix = DEFAULT_PREFIX;
        }

        String serverName = reader.string("server-name", "").strip();
        if (!serverName.isEmpty() && !SERVER_NAME.matcher(serverName).matches()) {
            reader.problem("server-name", serverName, "a Velocity server name (letters, digits, - _ .)", "''");
            serverName = "";
        }

        final List<Integer> marks = new ArrayList<>();
        final List<String> rawMarks = reader.stringList("countdown.announce-at", DEFAULT_MARKS.stream().map(Durations::format).toList());
        for (final String raw : rawMarks) {
            final Integer seconds = Durations.parse(raw);
            if (seconds == null) {
                reader.problem("countdown.announce-at", raw, "durations like 5m or 30s", "(entry skipped)");
            } else if (!marks.contains(seconds)) {
                marks.add(seconds);
            }
        }
        marks.sort(Comparator.reverseOrder());

        final boolean bossBar = reader.bool("countdown.boss-bar", true);
        final boolean title = reader.bool("countdown.title", true);
        final int titleFrom = duration(reader, "countdown.title-from", DEFAULT_TITLE_FROM, 1, Durations.MAX_SECONDS);
        final boolean sound = reader.bool("countdown.sound", true);

        final String rawAction = reader.string("countdown.at-end", EndAction.NONE.configName());
        EndAction action = EndAction.parse(rawAction);
        if (action == null) {
            reader.problem("countdown.at-end", rawAction, "none or shutdown", EndAction.NONE.configName());
            action = EndAction.NONE;
        }
        final int delay = duration(reader, "countdown.shutdown-delay", DEFAULT_SHUTDOWN_DELAY, 0, MAX_SHUTDOWN_DELAY);
        final String secret = reader.string("proxy.secret", "").strip();

        return new BridgeConfig(prefix, serverName, marks, bossBar, title, titleFrom, sound, action, delay, secret, reader.problems());
    }

    /** A duration setting; {@code 0s} (or 0) is allowed only when {@code min} is 0. */
    private static int duration(final ConfigReader reader, final String key, final int def, final int min, final int max) {
        final String raw = reader.string(key, Durations.format(def)).strip();
        final Integer parsed = "0".equals(raw) || "0s".equals(raw) ? Integer.valueOf(0) : Durations.parse(raw);
        if (parsed == null || parsed < min || parsed > max) {
            reader.problem(key, raw, "a duration from " + Durations.format(Math.max(min, 1)) + " to " + Durations.format(max)
                + (min == 0 ? " (or 0s)" : ""), Durations.format(def));
            return def;
        }
        return parsed;
    }
}
