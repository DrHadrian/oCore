package de.drhadrian.oShops.text;

import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.shop.BlockPos;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Locale;

/**
 * oShops' helpers around {@link Msg} and {@link Format}: which locale a value is formatted for,
 * shop-specific values (item amounts, locations), and sending a message with the sound that
 * matches its meaning (guideline §6: at most one sound per action).
 */
public final class Texts {

    private final Format format;
    private volatile Locale defaultLocale; // changed on reload (global thread), read by every region

    public Texts(final Format format, final Locale defaultLocale) {
        this.format = format;
        this.defaultLocale = defaultLocale;
    }

    public Format format() {
        return this.format;
    }

    /** The server language (config {@code default-locale}): used for text that is stored, like item names. */
    public Locale defaultLocale() {
        return this.defaultLocale;
    }

    public void defaultLocale(final Locale locale) {
        this.defaultLocale = locale;
    }

    /** The locale values are formatted in for this sender: the client's for players, English for the console. */
    public static Locale localeOf(final @Nullable CommandSender sender) {
        return sender instanceof final Player player ? player.locale() : Locale.ENGLISH;
    }

    /** Renders a message for the server language, for anything that is stored instead of shown right away. */
    public Component stored(final Component component) {
        return GlobalTranslator.render(component, this.defaultLocale);
    }

    /** "16x Oak Log" for the locale. */
    public Component items(final int amount, final ComponentLike item, final Locale locale) {
        return this.format.itemAmount(amount, item, locale);
    }

    public Component number(final long value, final Locale locale) {
        return this.format.integer(value, locale);
    }

    public Component time(final long epochMillis, final Locale locale) {
        return this.format.dateTime(Instant.ofEpochMilli(epochMillis), locale);
    }

    /** "120, 64, -30 in Overworld"; the world name is translated for the main worlds. */
    public Component location(final BlockPos pos) {
        final World world = pos.bukkitWorld();
        return Component.translatable("oshops.shop.location",
            Argument.component("coordinates", this.format.coordinates(pos.x(), pos.y(), pos.z())),
            Argument.component("world", world == null ? Component.text("?") : this.format.world(world)));
    }

    /** Sends a message and, to players, the sound that matches it (null for none). */
    public static void send(final CommandSender sender, final Component message, final @Nullable Sound sound) {
        sender.sendMessage(message); // safe from any thread (it only queues a packet), so messages keep their order
        if (sound != null && sender instanceof final Player player) {
            Threads.forPlayer(player, () -> player.playSound(sound)); // touches the player: on their own thread (Folia)
        }
    }
}
