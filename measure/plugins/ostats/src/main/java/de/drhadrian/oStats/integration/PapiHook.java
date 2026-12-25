package de.drhadrian.oStats.integration;

import org.jspecify.annotations.Nullable;

/**
 * Registers the placeholders with PlaceholderAPI. Only called when PlaceholderAPI is enabled, so
 * the classes of PlaceholderAPI are never loaded without it (the plugin class only knows this one).
 */
public final class PapiHook {

    private PapiHook() {
    }

    /**
     * Registers the {@code %ostats_...%} placeholders.
     *
     * @return unregisters them again, or null when PlaceholderAPI refused them
     */
    public static @Nullable Runnable register(final Placeholders placeholders, final String version, final String authors) {
        final OStatsExpansion expansion = new OStatsExpansion(placeholders, version, authors);
        if (!expansion.register()) {
            return null;
        }
        return expansion::unregister;
    }
}
