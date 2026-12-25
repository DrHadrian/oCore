package de.drhadrian.oRadial.config;

import de.drhadrian.oRadial.menu.EntryAction;
import de.drhadrian.oRadial.menu.MenuEntry;
import de.drhadrian.oRadial.menu.MenuSettings;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * config.yml after validation. Invalid values are logged and replaced by their default; every
 * problem is kept in {@link #problems()} for the config health check.
 *
 * @param prefixName display name in the chat prefix ({@code Radial »}); plain text
 * @param menu       the player menu
 */
public record PluginConfig(String prefixName, MenuSettings menu, List<ConfigProblem> problems) {

    private static final String FILE = "config.yml";
    private static final Pattern ID = Pattern.compile("[a-z0-9-]{1,32}");
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2,3}(_[A-Z]{2})?");
    private static final Pattern PERMISSION = Pattern.compile("[A-Za-z0-9_.*-]{1,100}");
    private static final Pattern PLUGIN = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Set<String> ENTRY_SETTINGS = Set.of("icon", "action", "value", "label", "permission", "requires-plugin");
    private static final int MAX_VALUE = 256;
    private static final int MAX_LABEL = 64;

    public PluginConfig {
        problems = List.copyOf(problems);
    }

    /**
     * Reads and validates config.yml.
     *
     * @param knownItem whether an item id like {@code minecraft:name_tag} exists
     */
    public static PluginConfig load(final ConfigurationSection c, final Logger logger, final Predicate<String> knownItem) {
        final ConfigReader r = new ConfigReader(c, logger, FILE);

        String prefixName = r.string("prefix-name", "Radial").trim();
        if (prefixName.isEmpty() || prefixName.length() > 32) {
            r.problem("prefix-name", prefixName, "1 to 32 characters", "'Radial'");
            prefixName = "Radial";
        }

        final boolean requireSneak = r.bool("menu.require-sneak", true);
        final double radius = r.decimal("menu.radius", 1.0, 0.5, 3.0);
        final double iconSize = r.decimal("menu.icon-size", 0.35, 0.1, 1.5);
        final double hoverRadius = r.decimal("menu.hover-radius", 0.35, 0.1, 1.5);
        final double maxDistance = r.decimal("menu.max-distance", 5.0, 2.0, 10.0);
        final int timeout = r.integer("menu.timeout-seconds", 20, 3, 300);
        final boolean panels = r.bool("menu.panels", true);
        final boolean labels = r.bool("menu.labels", true);
        final boolean hoverSound = r.bool("menu.hover-sound", true);
        final List<MenuEntry> entries = entries(c, r, knownItem);

        return new PluginConfig(prefixName,
            new MenuSettings(requireSneak, radius, iconSize, hoverRadius, maxDistance, timeout, panels, labels, hoverSound, entries),
            r.problems());
    }

    private static List<MenuEntry> entries(final ConfigurationSection c, final ConfigReader r, final Predicate<String> knownItem) {
        final Object raw = c.get("menu.entries");
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof ConfigurationSection section)) {
            r.problem("menu.entries", raw, "a list of entries (see the comments in the bundled config.yml)", "(no entries)");
            return List.of();
        }
        final List<MenuEntry> out = new ArrayList<>();
        for (final String id : section.getKeys(false)) {
            final String key = "menu.entries." + id;
            if (out.size() == MenuSettings.MAX_ENTRIES) {
                r.problem(key, id, "at most " + MenuSettings.MAX_ENTRIES + " entries", "(entry left out)");
                continue;
            }
            final MenuEntry entry = entry(c, r, id, key, knownItem);
            if (entry != null) {
                out.add(entry);
            }
        }
        return out;
    }

    /** One entry, or null (with a problem) when it can't be used. */
    private static @Nullable MenuEntry entry(final ConfigurationSection c, final ConfigReader r, final String id, final String key,
                                             final Predicate<String> knownItem) {
        if (!ID.matcher(id).matches()) {
            r.problem(key, id, "a name of lowercase letters, digits and -", "(entry left out)");
            return null;
        }
        if (!c.isConfigurationSection(key)) {
            r.problem(key, c.get(key), "an entry with icon, action and value", "(entry left out)");
            return null;
        }
        for (final String setting : c.getConfigurationSection(key).getKeys(false)) {
            if (!ENTRY_SETTINGS.contains(setting)) {
                r.problem(key + "." + setting, c.get(key + "." + setting), "one of " + String.join(", ", ENTRY_SETTINGS.stream().sorted().toList()),
                    "(ignored)");
            }
        }

        String icon = r.string(key + ".icon", "minecraft:paper").trim().toLowerCase(Locale.ROOT);
        if (!icon.contains(":")) {
            icon = "minecraft:" + icon;
        }
        if (!knownItem.test(icon)) {
            r.problem(key + ".icon", icon, "an item like minecraft:name_tag", "minecraft:paper");
            icon = "minecraft:paper";
        }

        final String actionName = r.string(key + ".action", "");
        final EntryAction action = EntryAction.parse(actionName);
        if (action == null) {
            r.problem(key + ".action", actionName, "command, suggest or copy", "(entry left out)");
            return null;
        }

        final String value = r.string(key + ".value", "");
        if (value.isBlank() || value.length() > MAX_VALUE || value.contains("\n")) {
            r.problem(key + ".value", value, "one line of 1 to " + MAX_VALUE + " characters", "(entry left out)");
            return null;
        }

        final Map<String, String> labels = labels(c, r, key);
        if (labels.isEmpty() && !MenuEntry.BUILT_IN.contains(id)) {
            r.problem(key + ".label", "(missing)", "a label per language, e.g. en: \"Trade\" and de: \"Handeln\"", "(entry left out)");
            return null;
        }

        // A broken restriction leaves the entry out: showing a staff entry to everyone would be worse.
        final String permission = r.string(key + ".permission", "").trim();
        if (!permission.isEmpty() && !PERMISSION.matcher(permission).matches()) {
            r.problem(key + ".permission", permission, "a permission node", "(entry left out)");
            return null;
        }
        final String plugin = r.string(key + ".requires-plugin", "").trim();
        if (!plugin.isEmpty() && !PLUGIN.matcher(plugin).matches()) {
            r.problem(key + ".requires-plugin", plugin, "a plugin name like oStats", "(entry left out)");
            return null;
        }
        return new MenuEntry(id, icon, action, value, labels, permission.isEmpty() ? null : permission, plugin.isEmpty() ? null : plugin);
    }

    private static Map<String, String> labels(final ConfigurationSection c, final ConfigReader r, final String key) {
        final Object raw = c.get(key + ".label");
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof ConfigurationSection section)) {
            r.problem(key + ".label", raw, "a label per language, e.g. en: \"Trade\"", "(no label)");
            return Map.of();
        }
        final Map<String, String> out = new LinkedHashMap<>();
        for (final String language : section.getKeys(false)) {
            final Object text = section.get(language);
            if (!LANGUAGE.matcher(language).matches() || !(text instanceof String s) || s.isBlank() || s.length() > MAX_LABEL) {
                r.problem(key + ".label." + language, text, "text of 1 to " + MAX_LABEL + " characters under a language code like en", "(ignored)");
                continue;
            }
            out.put(language, s);
        }
        return out;
    }
}
