package de.drhadrian.oModControl.check;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** What staff decided about a mod or pack. */
public enum Decision {
    /** Every player must have it. */
    REQUIRED,
    /** Suggested to every player who doesn't have it; optional. */
    RECOMMENDED,
    /** Allowed, nothing more. */
    ALLOWED,
    /** Not allowed. */
    BLOCKED;

    /** The value stored and used in commands ({@code required}, ...). */
    public String configName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** True for everything a player may have. */
    public boolean allows() {
        return this != BLOCKED;
    }

    public static @Nullable Decision parse(final String value) {
        for (final Decision decision : values()) {
            if (decision.configName().equals(value.trim().toLowerCase(Locale.ROOT))) {
                return decision;
            }
        }
        return null;
    }
}
