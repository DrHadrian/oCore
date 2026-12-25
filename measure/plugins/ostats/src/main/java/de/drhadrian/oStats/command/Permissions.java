package de.drhadrian.oStats.command;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;

import java.util.List;

/**
 * Every permission the plugin checks, one constant each; must match plugin.yml (checked by
 * DescriptorTest). All default to false, operators included: grant them with a permissions plugin.
 */
public final class Permissions {

    // ---- player commands and actions (ostats.command.*)
    public static final String HELP = "ostats.command.help";
    public static final String INFO = "ostats.command.info";
    /** {@code /profile}: your own profile GUI. */
    public static final String PROFILE = "ostats.command.profile";
    /** {@code /profile playtime}: your own playtime. */
    public static final String PLAYTIME = "ostats.command.playtime";
    /** Looking at other players' stats ({@code /profile <player>}, {@code /profile playtime <player>}). */
    public static final String OTHERS = "ostats.command.others";
    /** The leaderboards ({@code /profile top}, the Leaderboards button). */
    public static final String TOP = "ostats.command.top";
    /** Comparing yourself with another player ({@code /profile compare}, the Compare buttons). */
    public static final String COMPARE = "ostats.command.compare";
    /** {@code /profile link} and {@code unlink}: logging in to the website to change your settings there. */
    public static final String LINK = "ostats.command.link";

    // ---- admin actions (ostats.admin.*)
    public static final String VERSION = "ostats.admin.version";
    public static final String RELOAD = "ostats.admin.reload";
    public static final String STATUS = "ostats.admin.status";
    public static final String STORAGE = "ostats.admin.storage";
    /** {@code /profile inspect}: a player's details and session log. */
    public static final String INSPECT = "ostats.admin.inspect";
    /** {@code /profile exclude} and {@code include}: leaving players out of the leaderboards. */
    public static final String EXCLUDE = "ostats.admin.exclude";
    /** {@code /profile set}: overwriting a player's stat. */
    public static final String SET = "ostats.admin.set";
    /** {@code /profile reset}: resetting a player's stat or the whole player. */
    public static final String RESET = "ostats.admin.reset";
    /** {@code /profile remove}: deleting everything about a player. */
    public static final String REMOVE = "ostats.admin.remove";
    /** {@code /profile import}: adding the players the server knows. */
    public static final String IMPORT = "ostats.admin.import";
    /** {@code /profile export}: writing every player's stats to a CSV file. */
    public static final String EXPORT = "ostats.admin.export";
    /** Opening hidden profiles and comparing with players who don't allow it. */
    public static final String BYPASS_PRIVACY = "ostats.admin.bypass-privacy";

    // ---- flags (not commands; not part of any wildcard)
    /**
     * Players with this are left out of the leaderboards (remembered while they are offline). Not in
     * {@code ostats.*}, so admins with the wildcard stay ranked.
     */
    public static final String EXCLUDED = "ostats.exclude";

    /** Every concrete command/admin permission (no wildcards). */
    public static final List<String> ALL = List.of(HELP, INFO, PROFILE, PLAYTIME, OTHERS, TOP, COMPARE, LINK, VERSION, RELOAD, STATUS, STORAGE,
        INSPECT, EXCLUDE, BYPASS_PRIVACY, SET, RESET, REMOVE, IMPORT, EXPORT);

    /** Permissions that are flags rather than commands: declared in plugin.yml, in no wildcard, not in {@link #ALL}. */
    public static final List<String> FLAGS = List.of(EXCLUDED);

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
