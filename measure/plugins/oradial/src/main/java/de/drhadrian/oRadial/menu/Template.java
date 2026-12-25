package de.drhadrian.oRadial.menu;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Fills the target into an entry's command or text. Only real Minecraft names are filled in, so a
 * name can never smuggle extra words or commands into what is run.
 */
public final class Template {

    /** A Java edition player name. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    private Template() {
    }

    public static boolean validName(final String name) {
        return NAME.matcher(name).matches();
    }

    /**
     * {@code value} with {@code <player>} and {@code <uuid>} replaced.
     *
     * @throws IllegalArgumentException if {@code name} is not a valid player name
     */
    public static String fill(final String value, final String name, final UUID uuid) {
        if (!validName(name)) {
            throw new IllegalArgumentException("not a player name: " + name);
        }
        return value.replace("<player>", name).replace("<uuid>", uuid.toString());
    }

    /** A command for {@code performCommand}: without a leading slash. */
    public static String command(final String filled) {
        final String trimmed = filled.trim();
        return trimmed.startsWith("/") ? trimmed.substring(1) : trimmed;
    }
}
