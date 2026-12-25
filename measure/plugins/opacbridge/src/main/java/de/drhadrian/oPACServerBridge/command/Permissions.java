package de.drhadrian.oPACServerBridge.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/** One constant per permission; must match plugin.yml (checked by DescriptorTest). */
public final class Permissions {
    public static final String HELP = "opacbridge.command.help";
    public static final String INFO = "opacbridge.command.info";
    public static final String CLAIM = "opacbridge.command.claim";
    public static final String UNCLAIM = "opacbridge.command.unclaim";
    public static final String UNCLAIM_ALL = "opacbridge.command.unclaimall";
    public static final String OVERVIEW = "opacbridge.command.overview";
    public static final String COLOR = "opacbridge.command.color";
    public static final String NAME = "opacbridge.command.name";
    /** Your own claim history. */
    public static final String HISTORY = "opacbridge.command.history";

    public static final String VERSION = "opacbridge.admin.version";
    public static final String RELOAD = "opacbridge.admin.reload";
    public static final String STATUS = "opacbridge.admin.status";
    public static final String STORAGE = "opacbridge.admin.storage";
    /** Unclaim other players' chunks and ignore the reach limit. */
    public static final String BYPASS = "opacbridge.admin.bypass";
    public static final String ADMIN_SERVER = "opacbridge.admin.server";
    public static final String ADMIN_IMPERSONATE = "opacbridge.admin.impersonate";
    /** The claim history of any player and of the chunk you stand in. */
    public static final String HISTORY_OTHERS = "opacbridge.admin.history";

    /** Dynamic per-rank nodes, e.g. opacbridge.limit.500 or opacbridge.limit.unlimited. Not declared individually. */
    public static final String LIMIT_PREFIX = "opacbridge.limit.";
    public static final String DISTANCE_PREFIX = "opacbridge.distance.";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, CLAIM, UNCLAIM, UNCLAIM_ALL, OVERVIEW, COLOR, NAME,
            HISTORY, VERSION, RELOAD, STATUS, STORAGE, BYPASS, ADMIN_SERVER, ADMIN_IMPERSONATE, HISTORY_OTHERS);

    private Permissions() {
    }

    /**
     * Permission check for command nodes. Every permission defaults to false (even for operators), which would also
     * lock out the server console, so the console and RCON are always allowed; players need the permission granted.
     */
    public static boolean has(CommandSender sender, String permission) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender
                || sender.hasPermission(permission);
    }

    public static boolean any(CommandSender sender) {
        return ALL.stream().anyMatch(permission -> has(sender, permission));
    }
}
