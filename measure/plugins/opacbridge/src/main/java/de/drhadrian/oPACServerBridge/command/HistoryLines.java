package de.drhadrian.oPACServerBridge.command;

import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;
import java.util.Objects;

/** How history entries read in chat ({@code /claims history}); pure, safe from any thread. */
final class HistoryLines {
    private HistoryLines() {
    }

    /** One entry as a chat line. */
    static Component line(HistoryEntry e, Locale locale, ZoneId zone) {
        String time = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale)
                .format(Instant.ofEpochMilli(e.time()).atZone(zone));
        return Msg.of("opacbridge.history.entry", Argument.string("time", time),
                Argument.component("text", text(e)));
    }

    static Component text(HistoryEntry e) {
        Component actor = Component.text(e.actor());
        boolean other = e.ownerId() != null && !Objects.equals(e.ownerId(), e.actorId());
        Component owner = Component.text(e.ownerName() == null ? "?" : e.ownerName());
        String one = e.chunks() == 1 ? "-one" : "";
        return switch (e.action()) {
            case HistoryEntry.CLAIM -> Msg.of("opacbridge.history.claim" + one, Argument.component("actor", actor),
                    Argument.string("count", Integer.toString(e.chunks())),
                    Argument.component("for", other ? Msg.of("opacbridge.history.for", Argument.component("owner", owner))
                            : Component.empty()),
                    Argument.component("place", place(e)));
            case HistoryEntry.UNCLAIM -> Msg.of("opacbridge.history.unclaim" + one, Argument.component("actor", actor),
                    Argument.string("count", Integer.toString(e.chunks())),
                    Argument.component("of", of(other, owner)),
                    Argument.component("place", place(e)));
            case HistoryEntry.UNCLAIM_ALL -> Msg.of("opacbridge.history.unclaim-all" + one,
                    Argument.component("actor", actor), Argument.string("count", Integer.toString(e.chunks())),
                    Argument.component("of", of(other, owner)),
                    Argument.string("dimension", dimension(e.dimension())));
            case HistoryEntry.COLOR_CHANGED -> "reset".equals(e.detail())
                    ? Msg.of("opacbridge.history.color-reset", Argument.component("actor", actor),
                            Argument.component("of", of(other, owner)))
                    : Msg.of("opacbridge.history.color", Argument.component("actor", actor),
                            Argument.component("of", of(other, owner)), Argument.component("color", swatch(e.detail())));
            case HistoryEntry.TITLE_CHANGED -> e.detail() == null || e.detail().isEmpty()
                    ? Msg.of("opacbridge.history.title-reset", Argument.component("actor", actor),
                            Argument.component("of", of(other, owner)))
                    : Msg.of("opacbridge.history.title", Argument.component("actor", actor),
                            Argument.component("of", of(other, owner)), Argument.string("title", e.detail()));
            case HistoryEntry.ACTING_AS -> switch (String.valueOf(e.detail())) {
                case "server" -> Msg.of("opacbridge.history.acting-server", Argument.component("actor", actor));
                case "player" -> Msg.of("opacbridge.history.acting-player", Argument.component("actor", actor),
                        Argument.component("owner", owner));
                default -> Msg.of("opacbridge.history.acting-self", Argument.component("actor", actor));
            };
            case HistoryEntry.STORAGE_MIGRATED -> Msg.of("opacbridge.history.storage-migrated",
                    Argument.component("actor", actor), Argument.string("detail", String.valueOf(e.detail())));
            case HistoryEntry.STORAGE_SWITCHED -> Msg.of("opacbridge.history.storage-switched",
                    Argument.component("actor", actor), Argument.string("detail", String.valueOf(e.detail())));
            default -> Component.text(e.actor() + " " + e.action()); // an action of a newer version
        };
    }

    private static Component of(boolean other, Component owner) {
        return other ? Msg.of("opacbridge.history.of", Argument.component("owner", owner)) : Component.empty();
    }

    /** "in overworld at x 160 to 207, z -64 to -17" (block coordinates of the chunks' area). */
    static Component place(HistoryEntry e) {
        if (e.dimension() == null || !e.hasArea()) {
            return Component.empty();
        }
        return Msg.of("opacbridge.history.place", Argument.string("dimension", dimension(e.dimension())),
                Argument.string("x1", Integer.toString(e.minX() * 16)),
                Argument.string("x2", Integer.toString(e.maxX() * 16 + 15)),
                Argument.string("z1", Integer.toString(e.minZ() * 16)),
                Argument.string("z2", Integer.toString(e.maxZ() * 16 + 15)));
    }

    /** "minecraft:the_nether" reads as "the_nether"; other namespaces stay. */
    static String dimension(String key) {
        if (key == null) {
            return "?";
        }
        return key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
    }

    private static Component swatch(String hex) {
        TextColor color = hex == null ? null : TextColor.fromHexString(hex);
        return color == null ? Component.text(String.valueOf(hex)) : Component.text(hex, color);
    }
}
