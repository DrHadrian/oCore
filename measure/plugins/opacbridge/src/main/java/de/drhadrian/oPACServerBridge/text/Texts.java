package de.drhadrian.oPACServerBridge.text;

import de.drhadrian.oPACServerBridge.Threads;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Sending a message with the sound that matches its meaning (guideline §6: at most one sound per action), the same
 * {@code Texts.send} the other o-plugins have; the shared {@code Diagnostics} uses it. Commands use {@code Reply}.
 */
public final class Texts {

    private Texts() {
    }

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
