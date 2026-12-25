package de.drhadrian.oModControl.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands (omodcontrol.command.*)
    public static final String HELP = "omodcontrol.command.help";
    public static final String INFO = "omodcontrol.command.info";

    // ---- admin actions (omodcontrol.admin.*)
    public static final String VERSION = "omodcontrol.admin.version";
    public static final String RELOAD = "omodcontrol.admin.reload";
    public static final String STATUS = "omodcontrol.admin.status";
    public static final String STORAGE = "omodcontrol.admin.storage";
    /** Changing rules: {@code add}, {@code rule}, {@code remove}, {@code minversion}, deciding in the queue. */
    public static final String RULES = "omodcontrol.admin.rules";
    /** Looking at rules and players: {@code rules}, {@code inspect}. */
    public static final String INSPECT = "omodcontrol.admin.inspect";
    /** {@code /mods exempt} (up to an hour) and {@code unexempt}. */
    public static final String EXEMPT = "omodcontrol.admin.exempt";
    /** Exemptions longer than an hour. */
    public static final String EXEMPT_LONG = "omodcontrol.admin.exempt-long";
    /** The modpack: {@code /mods pack ...}, updates, rollback, game version changes. */
    public static final String PACK = "omodcontrol.admin.pack";
    /** {@code /mods history}: the logged staff actions. */
    public static final String HISTORY = "omodcontrol.admin.history";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, VERSION, RELOAD, STATUS, STORAGE, RULES, INSPECT, EXEMPT, EXEMPT_LONG,
        PACK, HISTORY);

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
