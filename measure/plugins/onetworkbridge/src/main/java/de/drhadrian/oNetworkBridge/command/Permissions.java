package de.drhadrian.oNetworkBridge.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands (onetworkbridge.command.*)
    public static final String HELP = "onetworkbridge.command.help";
    public static final String INFO = "onetworkbridge.command.info";

    // ---- admin actions (onetworkbridge.admin.*)
    public static final String VERSION = "onetworkbridge.admin.version";
    public static final String RELOAD = "onetworkbridge.admin.reload";
    public static final String STATUS = "onetworkbridge.admin.status";
    /** {@code /bridge restart <time> [reason]} and {@code /bridge restart cancel}. */
    public static final String RESTART = "onetworkbridge.admin.restart";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, VERSION, RELOAD, STATUS, RESTART);

    private Permissions() {
    }

    /**
     * The permission check used everywhere. The server console (and RCON) may do everything: on
     * Paper it doesn't get permissions that default to false, and every permission here does. This
     * is how a Pelican schedule (which types into the console) can run {@code bridge restart}.
     */
    public static boolean has(final CommandSender sender, final String permission) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender || sender.hasPermission(permission);
    }

    /** True if the sender has at least one plugin permission; the root command is hidden otherwise. */
    public static boolean any(final CommandSender sender) {
        return ALL.stream().anyMatch(permission -> has(sender, permission));
    }
}
