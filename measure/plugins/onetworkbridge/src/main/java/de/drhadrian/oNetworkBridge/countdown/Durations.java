package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Countdown lengths as admins type them: {@code 90} or {@code 90s} (seconds), {@code 5m},
 * {@code 2h}, and combinations in the order hours, minutes, seconds ({@code 1h30m}, {@code 1m30s}).
 */
public final class Durations {

    /** The longest countdown: one day. */
    public static final int MAX_SECONDS = 86_400;

    private static final Pattern UNITS = Pattern.compile("(?:(\\d{1,5})h)?(?:(\\d{1,5})m)?(?:(\\d{1,6})s)?");
    private static final Pattern PLAIN = Pattern.compile("\\d{1,6}");

    private Durations() {
    }

    /** The number of seconds, or null when the text isn't a duration (or is longer than a day, or zero). */
    public static @Nullable Integer parse(final @Nullable String text) {
        if (text == null) {
            return null;
        }
        final String value = text.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        long seconds;
        if (PLAIN.matcher(value).matches()) {
            seconds = Long.parseLong(value);
        } else {
            final Matcher m = UNITS.matcher(value);
            if (!m.matches()) {
                return null;
            }
            seconds = 0;
            if (m.group(1) != null) {
                seconds += Long.parseLong(m.group(1)) * 3_600;
            }
            if (m.group(2) != null) {
                seconds += Long.parseLong(m.group(2)) * 60;
            }
            if (m.group(3) != null) {
                seconds += Long.parseLong(m.group(3));
            }
        }
        if (seconds <= 0 || seconds > MAX_SECONDS) {
            return null;
        }
        return (int) seconds;
    }

    /** The shortest way to write {@code seconds} in the same notation ({@code 90} → {@code 1m30s}), for logs and config. */
    public static String format(final int seconds) {
        final int h = seconds / 3_600;
        final int m = seconds % 3_600 / 60;
        final int s = seconds % 60;
        final StringBuilder out = new StringBuilder();
        if (h > 0) {
            out.append(h).append('h');
        }
        if (m > 0) {
            out.append(m).append('m');
        }
        if (s > 0 || out.isEmpty()) {
            out.append(s).append('s');
        }
        return out.toString();
    }
}
