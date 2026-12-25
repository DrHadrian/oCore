package de.drhadrian.oStats.text;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.StatUnit;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * oStats' helpers around {@link Msg} and {@link Format}: which locale a value is formatted for, the
 * values oStats shows (numbers, play times, dates), and sending a message with the sound that
 * matches its meaning (guideline §6: at most one sound per action).
 */
public final class Texts {

    private volatile Format format;

    public Texts(final Format format) {
        this.format = format;
    }

    public Format format() {
        return this.format;
    }

    /** Replaces the formatter (after a reload changed the time zone). */
    public void format(final Format newFormat) {
        this.format = newFormat;
    }

    /** The locale values are formatted in for this sender: the client's for players, English for the console. */
    public static Locale localeOf(final @Nullable CommandSender sender) {
        return sender instanceof final Player player ? player.locale() : Locale.ENGLISH;
    }

    public Component number(final long value, final Locale locale) {
        return this.format.integer(value, locale);
    }

    /** "45 %" for 0.45. */
    public Component percent(final double ratio, final Locale locale) {
        return this.format.percent(ratio, locale);
    }

    public Component date(final long epochMillis, final Locale locale) {
        return this.format.date(Instant.ofEpochMilli(epochMillis), locale);
    }

    public Component dateTime(final long epochMillis, final Locale locale) {
        return this.format.dateTime(Instant.ofEpochMilli(epochMillis), locale);
    }

    /** "2h 5m" for milliseconds; negative values show as zero. */
    public Component duration(final long millis, final Locale locale) {
        return this.format.duration(Duration.ofMillis(Math.max(0, millis)), locale);
    }

    /**
     * A stored stat value as players read it: numbers, durations, distances (centimetres, shown in
     * km/m or blocks as {@code distanceUnit} says) or damage (vanilla tenths, shown in hearts).
     */
    public Component value(final StatUnit unit, final long value, final Locale locale, final String distanceUnit) {
        return switch (unit) {
            case COUNT -> this.number(value, locale);
            case DURATION -> this.duration(value, locale);
            case DISTANCE -> this.distance(value, locale, distanceUnit);
            case DAMAGE -> Component.translatable("ostats.unit.hearts",
                Argument.component("value", this.format.decimal(Math.round(value / 2.0) / 10.0, locale)));
        };
    }

    /** Centimetres as "1,234.5 km" / "350 m", or "12,345 blocks". */
    public Component distance(final long centimetres, final Locale locale, final String distanceUnit) {
        if ("blocks".equals(distanceUnit)) {
            return Component.translatable("ostats.unit.blocks", Argument.component("value", this.number(centimetres / 100, locale)));
        }
        if (centimetres < 100_000) {
            return Component.translatable("ostats.unit.m", Argument.component("value", this.number(centimetres / 100, locale)));
        }
        return Component.translatable("ostats.unit.km",
            Argument.component("value", this.format.decimal(Math.round(centimetres / 10_000.0) / 10.0, locale)));
    }

    /** Sends a message and, to players, the sound that matches it (null for none). */
    public static void send(final CommandSender sender, final Component message, final @Nullable Sound sound) {
        sender.sendMessage(message); // safe from any thread (it only queues a packet), so messages keep their order
        if (sound != null && sender instanceof final Player player) {
            Threads.forPlayer(player, () -> player.playSound(sound)); // touches the player: on their own thread (Folia)
        }
    }

    /** Sends a lang message with the sound that matches it. */
    public static void send(final CommandSender sender, final @Nullable Sound sound, final String key, final ComponentLike... args) {
        send(sender, Msg.of(key, args), sound);
    }
}
