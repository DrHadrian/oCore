package de.drhadrian.oRadial.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands and actions (oradial.command.*)
    public static final String HELP = "oradial.command.help";
    public static final String INFO = "oradial.command.info";
    /** Opening the radial menu on another player (sneak + right-click them). */
    public static final String PLAYER_MENU = "oradial.command.player-menu";

    // ---- admin actions (oradial.admin.*)
    public static final String VERSION = "oradial.admin.version";
    public static final String RELOAD = "oradial.admin.reload";
    public static final String STATUS = "oradial.admin.status";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, PLAYER_MENU, VERSION, RELOAD, STATUS);

    /** Permissions that are flags rather than commands: declared in plugin.yml, in no wildcard, not in {@link #ALL}. */
    public static final List<String> FLAGS = List.of();

    private Permissions() {
    }

    /**
     * The permission check used everywhere. The server console (and RCON) may do everything: on
     * Paper it doesn't get permissions that default to false, and every permission here does.
     */
    public static boolean has(final CommandSender sender, final String permission) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender || sender.hasPermission(permission);
    }

    /** True if the sender has at least one plugin permission; the root command is hidden otherwise. */
    public static boolean any(final CommandSender sender) {
        return ALL.stream().anyMatch(permission -> has(sender, permission));
    }
}
