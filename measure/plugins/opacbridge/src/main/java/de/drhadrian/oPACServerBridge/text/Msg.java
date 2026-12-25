package de.drhadrian.oPACServerBridge.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;

/**
 * Builds lang messages. The result is a translatable component that the server renders in each
 * viewer's client language; arguments are passed with
 * {@link net.kyori.adventure.text.minimessage.translation.Argument}. Shared class: keep it
 * identical in all plugins.
 */
public final class Msg {

    private Msg() {
    }

    /** Translatable message with the base text colour applied. */
    public static Component of(final String key, final ComponentLike... args) {
        return Component.translatable(key, args).color(Palette.TEXT);
    }
}
