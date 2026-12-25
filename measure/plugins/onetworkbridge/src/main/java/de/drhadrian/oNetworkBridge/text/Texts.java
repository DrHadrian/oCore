package de.drhadrian.oNetworkBridge.text;

import de.drhadrian.oNetworkBridge.Threads;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

/**
 * Sending a message with the sound that matches its meaning (guideline §6: at most one sound per
 * action), and the locale values are formatted in for a sender. The {@code send} methods are the
 * shared {@code Texts.send} pattern of the guidelines.
 */
public final class Texts {

    private Texts() {
    }

    /** The locale values are formatted in for this sender: the client's for players, English for the console. */
    public static Locale localeOf(final @Nullable CommandSender sender) {
        return sender instanceof final Player player ? player.locale() : Locale.ENGLISH;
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
