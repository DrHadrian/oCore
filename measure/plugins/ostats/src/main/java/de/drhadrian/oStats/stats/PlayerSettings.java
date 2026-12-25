package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.config.PluginConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The settings players change themselves, in the profile GUI and on the website: which exist, which
 * values they take, and whether the admin locked them. Both places check a change here, so the
 * website can never set something the GUI couldn't.
 */
public final class PlayerSettings {

    /** Set while the player's account is linked with the website ({@code /profile link}); only they can change it. */
    public static final String WEB_LINKED = "web.linked";
    private static final List<String> SWITCH = List.of("false", "true");

    private PlayerSettings() {
    }

    /** Every setting players can change, in display order: distance unit, then the privacy switches (the shop one only with oShops). */
    public static List<String> changeable(final PluginConfig config) {
        final List<String> out = new ArrayList<>();
        out.add(TrackingService.DISTANCE_UNIT);
        for (final Privacy privacy : Privacy.values()) {
            if (privacy != Privacy.HIDE_SHOPS || config.shops()) {
                out.add(privacy.setting());
            }
        }
        return out;
    }

    /** The privacy switch behind a setting, or null. */
    public static @Nullable Privacy privacy(final String setting) {
        for (final Privacy privacy : Privacy.values()) {
            if (privacy.setting().equals(setting)) {
                return privacy;
            }
        }
        return null;
    }

    /** The values a setting takes. */
    public static List<String> choices(final String setting) {
        return setting.equals(TrackingService.DISTANCE_UNIT) ? TrackingService.DISTANCE_UNITS : SWITCH;
    }

    /** Whether the admin locked the setting (players can't change it). */
    public static boolean locked(final PluginConfig config, final String setting) {
        final Privacy privacy = privacy(setting);
        return privacy != null && config.rule(privacy).locked();
    }

    /** The value a player who never changed the setting has. */
    public static String defaultValue(final PluginConfig config, final String setting) {
        final Privacy privacy = privacy(setting);
        return privacy == null ? config.distanceUnit() : Boolean.toString(config.rule(privacy).defaultValue());
    }

    /** Whether a player may set {@code setting} to {@code value} right now. */
    public static boolean allowed(final PluginConfig config, final String setting, final String value) {
        return changeable(config).contains(setting) && choices(setting).contains(value) && !locked(config, setting);
    }

    /** The value that applies for a player with these stored settings (a locked switch always has the default). */
    public static String effective(final PluginConfig config, final String setting, final Map<String, String> stored) {
        final Privacy privacy = privacy(setting);
        if (privacy != null) {
            return Boolean.toString(privacy.on(config.rule(privacy), stored));
        }
        final String value = stored.get(setting);
        return value != null && choices(setting).contains(value) ? value : defaultValue(config, setting);
    }

    /** Whether the player's account is linked with the website. */
    public static boolean linked(final Map<String, String> stored) {
        return Boolean.parseBoolean(stored.get(WEB_LINKED));
    }
}
