package de.drhadrian.oStats.storage;

import java.util.regex.Pattern;

/**
 * Rules for stat names: lowercase letters, digits, {@code .}, {@code _} and {@code -}, at most 64
 * characters (e.g. {@code playtime.active}). Every record checks its stat name, so nothing else can
 * reach a file or table.
 */
public final class StatKey {

    public static final int MAX_LENGTH = 64;
    private static final Pattern VALID = Pattern.compile("[a-z0-9._-]{1," + MAX_LENGTH + "}");

    private StatKey() {
    }

    public static boolean valid(final String stat) {
        return stat != null && VALID.matcher(stat).matches();
    }

    /** Returns the name, or throws when it breaks the rules. */
    public static String check(final String stat) {
        if (!valid(stat)) {
            throw new IllegalArgumentException("invalid stat name '" + stat + "'");
        }
        return stat;
    }
}
