package de.drhadrian.oPACServerBridge.command;

import de.drhadrian.oPACServerBridge.Threads;
import de.drhadrian.oPACServerBridge.text.Msg;
import de.drhadrian.oPACServerBridge.ui.Sounds;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Locale;

/** Sends lang-system messages and plays the matching sound (at most one per action; none for the console). */
public final class Reply {
    private Reply() {
    }

    public static void plain(CommandSender to, String key, ComponentLike... args) {
        send(to, Msg.of(key, args), null);
    }

    public static void plain(CommandSender to, Component message) {
        send(to, message, null);
    }

    public static void success(CommandSender to, String key, ComponentLike... args) {
        send(to, Msg.of(key, args), Sounds.SUCCESS);
    }

    public static void warn(CommandSender to, String key, ComponentLike... args) {
        send(to, Msg.of(key, args), Sounds.WARN);
    }

    public static void error(CommandSender to, String key, ComponentLike... args) {
        send(to, Msg.of(key, args), Sounds.ERROR);
    }

    /** Safe from any thread: the message is only queued, the sound goes to the player's own thread (Folia). */
    public static void send(CommandSender to, Component message, Sound sound) {
        if (to instanceof Player player) {
            player.sendMessage(message); // safe from any thread (it only queues a packet), so messages keep their order
            if (sound != null) {
                Threads.forPlayer(player, () -> player.playSound(sound)); // touches the player: on their own thread
            }
        } else {
            // The console always reads English, whatever the host's locale is.
            ((Audience) to).sendMessage(GlobalTranslator.render(message, Locale.ENGLISH));
        }
    }
}
