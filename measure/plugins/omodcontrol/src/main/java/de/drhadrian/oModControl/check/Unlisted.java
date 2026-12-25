package de.drhadrian.oModControl.check;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** What happens with mods or packs no rule covers yet. Either way they appear in the approval queue. */
public enum Unlisted {
    /** The player must remove it until staff allow it. */
    BLOCK,
    /** The player may keep it until staff block it. */
    ALLOW;

    public String configName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static @Nullable Unlisted parse(final String value) {
        for (final Unlisted unlisted : values()) {
            if (unlisted.configName().equals(value.trim().toLowerCase(Locale.ROOT))) {
                return unlisted;
            }
        }
        return null;
    }
}
