package de.drhadrian.oStats.config;

import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.TrackingService;
import org.bukkit.configuration.file.FileConfiguration;
import org.slf4j.Logger;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Snapshot of config.yml values. Rebuilt on reload.
 *
 * @param prefixName        display name in the chat prefix ({@code Stats »}); plain text
 * @param zone              time zone for days, weeks and months (streaks, daily history, dates)
 * @param afkMinutes        minutes without activity after which a player counts as AFK (the whole idle stretch then counts as AFK)
 * @param saveSeconds       how often tracked time is written to the storage
 * @param keepDays          how many days of daily history are kept (the all-time values are kept forever)
 * @param importVanilla     import vanilla playtime once, on the first start
 * @param distanceUnit      {@code km} or {@code blocks} for players who didn't choose
 * @param stats             the switches under {@code stats.} by name ({@link StatCatalog#settings()}); off = not counted, not shown
 * @param boardMinutes      how old a cached leaderboard may get before it is computed again
 * @param fewestMinHours    per period: active playtime (hours, same period) a player needs to be ranked on "fewer is better" boards
 * @param privacy           the admin's default and lock for each privacy switch
 * @param webExportMinutes  how often the JSON files for the website are written (minutes); 0 = only by command
 * @param shops             whether oShops is installed (set at runtime, not in the file): the shop stats only count then
 * @param problems          invalid values found while loading, for the status check
 */
public record PluginConfig(
    String prefixName,
    ZoneId zone,
    int afkMinutes,
    int saveSeconds,
    int keepDays,
    boolean importVanilla,
    String distanceUnit,
    Map<String, Boolean> stats,
    int boardMinutes,
    Map<Period, Integer> fewestMinHours,
    Map<Privacy, Privacy.Rule> privacy,
    int webExportMinutes,
    boolean shops,
    List<ConfigProblem> problems
) {

    public static final int DEFAULT_AFK_MINUTES = 5;
    public static final int DEFAULT_SAVE_SECONDS = 60;
    /** Enough for "this month" (31 days) plus the month before. */
    public static final int DEFAULT_KEEP_DAYS = 62;
    /** "This month" needs at least 31 days of history. */
    public static final int MIN_KEEP_DAYS = 35;

    public static final int DEFAULT_BOARD_MINUTES = 5;
    /** The switches of the shop stats start with this. */
    public static final String SHOPS = "shops.";
    /** Defaults for {@code leaderboards.fewest-first-min-hours}. */
    public static final Map<Period, Integer> DEFAULT_FEWEST_MIN_HOURS = Map.of(Period.ALL_TIME, 10, Period.MONTH, 5, Period.WEEK, 2);

    public PluginConfig {
        stats = Map.copyOf(stats);
        fewestMinHours = Map.copyOf(fewestMinHours);
        privacy = Map.copyOf(privacy);
        problems = List.copyOf(problems);
    }

    /** Everything on; for tests and as the shape of the defaults. */
    public static Map<String, Boolean> allStatsOn() {
        final Map<String, Boolean> out = new LinkedHashMap<>();
        StatCatalog.settings().forEach(setting -> out.put(setting, true));
        return out;
    }

    /** Every privacy switch open and unlocked; for tests and as the shape of the defaults. */
    public static Map<Privacy, Privacy.Rule> openPrivacy() {
        final Map<Privacy, Privacy.Rule> out = new EnumMap<>(Privacy.class);
        for (final Privacy p : Privacy.values()) {
            out.put(p, Privacy.Rule.OPEN);
        }
        return out;
    }

    /** The admin's rule for a privacy switch. */
    public Privacy.Rule rule(final Privacy switchName) {
        return this.privacy.getOrDefault(switchName, Privacy.Rule.OPEN);
    }

    /** Whether a privacy switch is on for a player with these stored settings. */
    public boolean privacy(final Privacy switchName, final Map<String, String> settings) {
        return switchName.on(this.rule(switchName), settings);
    }

    /** Active playtime in milliseconds a player needs in {@code period} to be ranked on a "fewer is better" board. */
    public long fewestMinMillis(final Period period) {
        return this.fewestMinHours.getOrDefault(period, DEFAULT_FEWEST_MIN_HOURS.get(period)) * 3_600_000L;
    }

    /** Whether a switch under {@code stats.} is on (unknown switches are on); the shop switches only while oShops is installed. */
    public boolean enabled(final String setting) {
        if (!this.shops && setting.startsWith(SHOPS)) {
            return false;
        }
        return this.stats.getOrDefault(setting, true);
    }

    /** The same config with oShops installed or not. */
    public PluginConfig withShops(final boolean installed) {
        return new PluginConfig(this.prefixName, this.zone, this.afkMinutes, this.saveSeconds, this.keepDays, this.importVanilla,
            this.distanceUnit, this.stats, this.boardMinutes, this.fewestMinHours, this.privacy, this.webExportMinutes, installed,
            this.problems);
    }

    public long afkMillis() {
        return this.afkMinutes * 60_000L;
    }

    /**
     * Reads and validates config.yml. Invalid values are reported (key, bad value, default used)
     * and replaced by their default; see {@link #problems()}.
     */
    public static PluginConfig load(final FileConfiguration c, final Logger logger) {
        final ConfigReader r = new ConfigReader(c, logger, "config.yml");

        String prefixName = r.string("prefix-name", "Stats").trim();
        if (prefixName.isEmpty() || prefixName.length() > 32) {
            r.problem("prefix-name", prefixName, "1 to 32 characters", "'Stats'");
            prefixName = "Stats";
        }

        final String rawZone = r.string("time-zone", "server").trim();
        ZoneId zone = ZoneId.systemDefault();
        if (!rawZone.equalsIgnoreCase("server")) {
            try {
                zone = ZoneId.of(rawZone);
            } catch (final DateTimeException e) {
                r.problem("time-zone", rawZone, "server or a time zone like Europe/Berlin", "server");
            }
        }

        return new PluginConfig(
            prefixName,
            zone,
            r.integer("tracking.afk-minutes", DEFAULT_AFK_MINUTES, 1, 120),
            r.integer("tracking.save-seconds", DEFAULT_SAVE_SECONDS, 10, 600),
            r.integer("history.keep-days", DEFAULT_KEEP_DAYS, MIN_KEEP_DAYS, 3660),
            r.bool("import.vanilla", true),
            distanceUnit(r),
            stats(r),
            r.integer("leaderboards.refresh-minutes", DEFAULT_BOARD_MINUTES, 1, 60),
            fewestMinHours(r),
            privacy(r),
            r.integer("web-export.minutes", 0, 0, 1440),
            false,
            r.problems());
    }

    private static String distanceUnit(final ConfigReader r) {
        final String raw = r.string("display.distance-unit", "km").trim().toLowerCase(Locale.ROOT);
        if (TrackingService.DISTANCE_UNITS.contains(raw)) {
            return raw;
        }
        r.problem("display.distance-unit", raw, "km or blocks", "km");
        return "km";
    }

    private static Map<Period, Integer> fewestMinHours(final ConfigReader r) {
        final Map<Period, Integer> out = new EnumMap<>(Period.class);
        for (final Period period : Period.values()) {
            out.put(period, r.integer("leaderboards.fewest-first-min-hours." + period.id(), DEFAULT_FEWEST_MIN_HOURS.get(period), 0, 100_000));
        }
        return out;
    }

    private static Map<Privacy, Privacy.Rule> privacy(final ConfigReader r) {
        final Map<Privacy, Privacy.Rule> out = new EnumMap<>(Privacy.class);
        for (final Privacy p : Privacy.values()) {
            out.put(p, new Privacy.Rule(r.bool("privacy." + p.id() + ".default", false), r.bool("privacy." + p.id() + ".locked", false)));
        }
        return out;
    }

    private static Map<String, Boolean> stats(final ConfigReader r) {
        final Map<String, Boolean> out = new LinkedHashMap<>();
        for (final String setting : StatCatalog.settings()) {
            out.put(setting, r.bool("stats." + setting, true));
        }
        return out;
    }
}
