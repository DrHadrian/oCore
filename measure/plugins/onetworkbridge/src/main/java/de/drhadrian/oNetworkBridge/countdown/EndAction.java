package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** What the server does when a countdown reaches zero (config {@code countdown.at-end}). */
public enum EndAction {
    /** Nothing: a Pelican schedule (or staff) restarts the server in its next step. The default (Adrian, 19 Dec). */
    NONE,
    /** A clean shutdown; Pelican's restart or the Panel starts the server again. */
    SHUTDOWN;

    public String configName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static @Nullable EndAction parse(final @Nullable String value) {
        if (value == null) {
            return null;
        }
        for (final EndAction action : values()) {
            if (action.configName().equals(value.trim().toLowerCase(Locale.ROOT))) {
                return action;
            }
        }
        return null;
    }
}
