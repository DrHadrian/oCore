package de.drhadrian.oGraves.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands and actions (ograves.command.*)
    public static final String HELP = "ograves.command.help";
    public static final String INFO = "ograves.command.info";
    /** Getting a grave on death and looting graves you own or are trusted for. */
    public static final String LOOT = "ograves.command.loot";
    /** {@code /grave list}: your own graves. */
    public static final String LIST = "ograves.command.list";
    /** {@code /grave trust} and {@code /grave untrust}. */
    public static final String TRUST = "ograves.command.trust";

    // ---- admin actions (ograves.admin.*)
    public static final String VERSION = "ograves.admin.version";
    public static final String RELOAD = "ograves.admin.reload";
    public static final String STATUS = "ograves.admin.status";
    public static final String STORAGE = "ograves.admin.storage";
    public static final String INSPECT = "ograves.admin.inspect";
    /** {@code /grave list player|near|expired}: other players' graves. */
    public static final String LIST_OTHERS = "ograves.admin.list";
    public static final String TP = "ograves.admin.tp";
    /** Looking into and taking from any grave ({@code /grave open}, sneak + right-click). */
    public static final String OPEN = "ograves.admin.open";
    public static final String RESTORE = "ograves.admin.restore";
    public static final String EXTEND = "ograves.admin.extend";
    public static final String REMOVE = "ograves.admin.remove";
    /** {@code /grave purge} and {@code /grave cleanup}. */
    public static final String PURGE = "ograves.admin.purge";
    public static final String LOG = "ograves.admin.log";
    /** {@code /grave history}: all graves of a player, also emptied, restored and removed ones. */
    public static final String HISTORY = "ograves.admin.history";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, LOOT, LIST, TRUST,
        VERSION, RELOAD, STATUS, STORAGE, INSPECT, LIST_OTHERS, TP, OPEN, RESTORE, EXTEND, REMOVE, PURGE, LOG, HISTORY);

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
