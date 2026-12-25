package de.drhadrian.oShops.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands and actions (oshops.command.*)
    public static final String HELP = "oshops.command.help";
    public static final String INFO = "oshops.command.info";
    /** {@code /shop list}: your own shops. */
    public static final String LIST = "oshops.command.list";
    /** {@code /shop sales}: your own sales log. */
    public static final String SALES = "oshops.command.sales";
    /** Placing a shop block. */
    public static final String CREATE = "oshops.command.create";
    /** Buying from a shop. */
    public static final String BUY = "oshops.command.buy";

    // ---- admin actions (oshops.admin.*)
    public static final String VERSION = "oshops.admin.version";
    public static final String RELOAD = "oshops.admin.reload";
    public static final String STATUS = "oshops.admin.status";
    public static final String STORAGE = "oshops.admin.storage";
    public static final String INSPECT = "oshops.admin.inspect";
    /** {@code /shop list player|near}: other players' shops. */
    public static final String LIST_OTHERS = "oshops.admin.list";
    public static final String TP = "oshops.admin.tp";
    /** {@code /shop sales player} and {@code /shop purchases}. */
    public static final String SALES_OTHERS = "oshops.admin.sales";
    public static final String OPEN = "oshops.admin.open";
    public static final String EDIT = "oshops.admin.edit";
    public static final String TRANSFER = "oshops.admin.transfer";
    public static final String FREEZE = "oshops.admin.freeze";
    public static final String REMOVE = "oshops.admin.remove";
    /** {@code /shop pickup}, {@code /shop packed} and placing packed shops. */
    public static final String MOVE = "oshops.admin.move";
    /** {@code /shop purge}, {@code /shop prune} and {@code /shop cleanup}. */
    public static final String PURGE = "oshops.admin.purge";
    public static final String GIVE = "oshops.admin.give";
    /** Breaking any shop (also frozen and non-empty ones). */
    public static final String BREAK = "oshops.admin.break";
    /** Building on top of other players' shops. */
    public static final String BUILD = "oshops.admin.build";

    // ---- shop limits (documented exception to the scheme: oshops.limit.<number>)
    public static final String LIMIT_PREFIX = "oshops.limit.";
    public static final String LIMIT_UNLIMITED = "oshops.limit.unlimited";

    /** Every concrete command/admin permission (no wildcards, no limits). */
    public static final List<String> ALL = List.of(HELP, INFO, LIST, SALES, CREATE, BUY,
        VERSION, RELOAD, STATUS, STORAGE, INSPECT, LIST_OTHERS, TP, SALES_OTHERS, OPEN, EDIT, TRANSFER, FREEZE, REMOVE, MOVE,
        PURGE, GIVE, BREAK, BUILD);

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
