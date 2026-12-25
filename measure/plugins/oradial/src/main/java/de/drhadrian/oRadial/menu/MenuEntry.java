package de.drhadrian.oRadial.menu;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * One entry of the player menu, as configured in config.yml ({@code menu.entries.<id>}).
 *
 * @param id             the entry's name in the config (lowercase letters, digits, -)
 * @param icon           the item shown, e.g. {@code minecraft:name_tag}
 * @param action         what choosing it does
 * @param value          the command or text, with {@code <player>} and {@code <uuid>} filled in for the target
 * @param labels         the label per language code ({@code en}, {@code de}, ...) as MiniMessage; empty for
 *                       the built-in entries, whose labels are in the lang files ({@code oradial.entry.<id>})
 * @param permission     shown only to viewers with this permission; null for everyone who may open the menu
 * @param requiresPlugin shown only while this plugin is enabled (e.g. oStats); null for always
 */
public record MenuEntry(String id, String icon, EntryAction action, String value, Map<String, String> labels,
                        @Nullable String permission, @Nullable String requiresPlugin) {

    /** Entries whose labels are in the lang files; any other entry needs a {@code label} in the config. */
    public static final java.util.List<String> BUILT_IN = java.util.List.of("message", "copy-name", "stats");

    public MenuEntry {
        labels = Map.copyOf(labels);
    }

    /** The lang key of a built-in entry's label. */
    public String langKey() {
        return "oradial.entry." + this.id;
    }

    /**
     * The configured label for a language code like {@code de} or {@code pt_BR}: that code, else its
     * language ({@code pt}), else English, else any; null when the entry has no configured labels
     * (then the lang key is used).
     */
    public @Nullable String label(final String code) {
        if (this.labels.isEmpty()) {
            return null;
        }
        final String own = this.labels.get(code);
        if (own != null) {
            return own;
        }
        final int underscore = code.indexOf('_');
        final String language = underscore < 0 ? null : this.labels.get(code.substring(0, underscore));
        if (language != null) {
            return language;
        }
        final String english = this.labels.get("en");
        return english != null ? english : this.labels.values().iterator().next();
    }
}
