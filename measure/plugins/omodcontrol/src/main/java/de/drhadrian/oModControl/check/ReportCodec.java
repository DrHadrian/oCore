package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.protocol.Protocol;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns a player's reported entries and the actions they got into text for {@code ReportRecord}
 * and back: one line each, fields separated by tabs. Client texts never contain tabs or line breaks
 * (the protocol refuses control characters); names from Modrinth are cleaned.
 */
public final class ReportCodec {

    private ReportCodec() {
    }

    public static String entries(final List<Entry> entries) {
        final StringBuilder out = new StringBuilder();
        for (final Entry e : entries) {
            out.append(e.kind().name().toLowerCase(Locale.ROOT)).append('\t').append(clean(e.id())).append('\t').append(clean(e.version()))
                .append('\t').append(clean(e.fileName())).append('\t').append(e.sha512() == null ? "" : e.sha512()).append('\t')
                .append(clean(e.parent())).append('\n');
        }
        return out.toString();
    }

    /** Entries read back; lines that can't be read are skipped. */
    public static List<Entry> readEntries(final String text) {
        final List<Entry> out = new ArrayList<>();
        for (final String line : text.split("\n")) {
            final String[] f = line.split("\t", -1);
            if (f.length != 6) {
                continue;
            }
            try {
                out.add(new Entry(Entry.Kind.valueOf(f[0].toUpperCase(Locale.ROOT)), f[1], f[2], f[3], f[4].isEmpty() ? null : f[4], f[5]));
            } catch (final IllegalArgumentException e) {
                // skipped
            }
        }
        return out;
    }

    public static String actions(final List<Protocol.Action> actions) {
        final StringBuilder out = new StringBuilder();
        for (final Protocol.Action a : actions) {
            out.append(a.type().name().toLowerCase(Locale.ROOT)).append('\t').append(a.required()).append('\t').append(clean(a.name()))
                .append('\t').append(clean(a.project())).append('\t').append(clean(a.fileName())).append('\n');
        }
        return out.toString();
    }

    /** One stored action: what, required, name, project, file name. */
    public record StoredAction(Protocol.ActionType type, boolean required, String name, String project, String fileName) {
    }

    public static List<StoredAction> readActions(final String text) {
        final List<StoredAction> out = new ArrayList<>();
        for (final String line : text.split("\n")) {
            final String[] f = line.split("\t", -1);
            if (f.length != 5) {
                continue;
            }
            final Protocol.@Nullable ActionType type = type(f[0]);
            if (type != null) {
                out.add(new StoredAction(type, Boolean.parseBoolean(f[1]), f[2], f[3], f[4]));
            }
        }
        return out;
    }

    private static Protocol.@Nullable ActionType type(final String name) {
        try {
            return Protocol.ActionType.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    private static String clean(final String text) {
        return text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
