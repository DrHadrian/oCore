package de.drhadrian.oRadial.menu;

import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** What choosing an entry does. */
public enum EntryAction {
    /** Runs a command as the viewer (with their own permissions), e.g. {@code profile <player>}. */
    COMMAND,
    /** Sends the viewer a chat line; clicking it puts the text into their chat box, e.g. {@code /msg <player> }. */
    SUGGEST,
    /** Sends the viewer a chat line; clicking it copies the text to their clipboard, e.g. the target's name. */
    COPY;

    /** The config name ({@code command}, {@code suggest}, {@code copy}). */
    public String configName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static @Nullable EntryAction parse(final String name) {
        for (final EntryAction action : values()) {
            if (action.configName().equalsIgnoreCase(name.trim())) {
                return action;
            }
        }
        return null;
    }
}
