package de.drhadrian.oModControl.log;

import org.jspecify.annotations.Nullable;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The shared log line format of the o-plugins:
 * {@code <time> oModControl <ACTION> actor=<name> uuid=<uuid> <key>=<value> ...}. Values with spaces,
 * {@code "} or {@code =} are quoted, with {@code "} and {@code \} escaped; line breaks become spaces;
 * player-written text is cut to 100 characters. Plain English, never MiniMessage.
 */
public final class LogLine {

    public static final String PLUGIN = "oModControl";
    /** Longest player-written value (reasons, names) that is written. */
    public static final int MAX_PLAYER_TEXT = 100;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private LogLine() {
    }

    /** Details in the order they are given; a null value leaves the key out. */
    public static Map<String, String> details(final @Nullable String... keysAndValues) {
        if (keysAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("keys and values come in pairs");
        }
        final Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            final String key = keysAndValues[i];
            if (key == null || !key.matches("[a-z][a-z0-9-]*")) {
                throw new IllegalArgumentException("keys are lower case with hyphens: " + key);
            }
            if (keysAndValues[i + 1] != null) {
                out.put(key, keysAndValues[i + 1]);
            }
        }
        return out;
    }

    /**
     * One line.
     *
     * @param target whom it was about (written as {@code player=} and {@code player-uuid=}), or null
     */
    public static String format(final long at, final ZoneId zone, final String action, final Actor actor, final @Nullable Actor target,
                                final Map<String, String> details) {
        if (!action.matches("[A-Z][A-Z0-9_]*")) {
            throw new IllegalArgumentException("actions are upper case with underscores: " + action);
        }
        final StringBuilder out = new StringBuilder()
            .append(ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), zone).truncatedTo(ChronoUnit.SECONDS).format(TIME))
            .append(' ').append(PLUGIN).append(' ').append(action)
            .append(" actor=").append(value(actor.name()));
        if (actor.id() != null) {
            out.append(" uuid=").append(actor.id());
        }
        if (target != null) {
            out.append(" player=").append(value(target.name()));
            if (target.id() != null) {
                out.append(" player-uuid=").append(target.id());
            }
        }
        out.append(detailsText(details).isEmpty() ? "" : " " + detailsText(details));
        return out.toString();
    }

    /** {@code key=value key=value}, for the log line and the history entry. */
    public static String detailsText(final Map<String, String> details) {
        final StringBuilder out = new StringBuilder();
        for (final Map.Entry<String, String> e : details.entrySet()) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(e.getKey()).append('=').append(value(e.getValue()));
        }
        return out.toString();
    }

    /** A value as written: plain, or quoted and escaped when it needs it. */
    static String value(final String raw) {
        final String flat = raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ');
        if (!flat.isEmpty() && flat.chars().noneMatch(c -> c == ' ' || c == '"' || c == '=' || c == '\\' || c == '\t')) {
            return flat;
        }
        return '"' + flat.replace("\\", "\\\\").replace("\"", "\\\"").replace('\t', ' ') + '"';
    }

    /** Player-written text, cut to {@value #MAX_PLAYER_TEXT} characters. */
    public static String playerText(final String text) {
        return text.length() > MAX_PLAYER_TEXT ? text.substring(0, MAX_PLAYER_TEXT) : text;
    }

    public static UUID newId() {
        return UUID.randomUUID();
    }
}
