package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Restart reasons ({@code PROTOCOL.md} §3): 1 to 64 characters of plain text, never parsed as
 * MiniMessage. A known key ({@code daily-restart}, {@code update}, ...) is shown translated
 * ({@code onetworkbridge.reason.<key>}); anything else is shown exactly as written, as plain text.
 * A reason can come from the proxy, so it is checked here before it is used anywhere.
 */
public final class Reasons {

    public static final int MAX_LENGTH = 64;

    /** The reasons with a translation in the bundled lang files (suggested by the command). */
    public static final List<String> KNOWN = List.of("daily-restart", "update", "maintenance", "event");

    private Reasons() {
    }

    /** 1 to 64 characters (code points), no control characters (line breaks, tabs, ...). */
    public static boolean valid(final @Nullable String reason) {
        if (reason == null || reason.isEmpty()) {
            return false;
        }
        final int length = reason.codePointCount(0, reason.length());
        return length <= MAX_LENGTH && reason.codePoints().noneMatch(Character::isISOControl);
    }
}
