package de.drhadrian.oStats.stats;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * The privacy switches players have in their profile settings. Each is stored as a setting
 * ({@code privacy.<id>} = {@code true}/{@code false}) only once the player changed it; until then the
 * admin's default applies, and a locked switch always uses the default.
 */
public enum Privacy {
    /** Other players can't open the profile or see the playtime (and can't compare with it). */
    HIDE_PROFILE("hide-profile"),
    /** Left out of every leaderboard. */
    HIDE_TOPS("hide-tops"),
    /** Other players can't compare themselves with this player. */
    NO_COMPARE("no-compare"),
    /** Left out of the website's data (the JSON files and the web API) completely. */
    HIDE_WEBSITE("hide-website"),
    /** Others don't see the shop stats: not on the profile, in a compare, on the shop leaderboards or the website. */
    HIDE_SHOPS("hide-shops");

    /** The admin's setting for one switch. */
    public record Rule(boolean defaultValue, boolean locked) {
        public static final Rule OPEN = new Rule(false, false);
    }

    private final String id;

    Privacy(final String id) {
        this.id = id;
    }

    /** Name in config.yml and lang keys. */
    public String id() {
        return this.id;
    }

    /** The stored setting's name. */
    public String setting() {
        return "privacy." + this.id;
    }

    /** Whether the switch is on for a player with these stored settings. */
    public boolean on(final Rule rule, final Map<String, String> settings) {
        return this.on(rule, settings.get(this.setting()));
    }

    /** Whether the switch is on for a player whose stored value is {@code stored} (null = never changed). */
    public boolean on(final Rule rule, final @Nullable String stored) {
        if (rule.locked() || stored == null) {
            return rule.defaultValue();
        }
        return Boolean.parseBoolean(stored);
    }
}
