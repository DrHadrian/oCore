package de.drhadrian.oModControl.log;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Who did something: a player, or {@link #PLUGIN} when no player was behind it (the console, RCON,
 * command blocks, timers). {@code /execute as <player>} counts as that player.
 *
 * @param name the player's name, or {@code #oModControl}
 * @param id   the player's UUID, or null
 */
public record Actor(String name, @Nullable UUID id) {

    public static final Actor PLUGIN = new Actor("#oModControl", null);

    public static Actor player(final Player player) {
        return new Actor(player.getName(), player.getUniqueId());
    }

    public static Actor of(final CommandSender sender) {
        return sender instanceof final Player player ? player(player) : PLUGIN;
    }

    public boolean isPlayer() {
        return this.id != null;
    }
}
