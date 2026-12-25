package de.drhadrian.oStats.command;

import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.stats.Privacy;
import org.bukkit.command.CommandSender;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;

/**
 * Who may look at or compare with whom: the permissions plus the target's privacy switches.
 * {@code ostats.admin.bypass-privacy} (and the console) see past the switches; a player always sees
 * themselves.
 */
public final class Access {

    /** What a privacy check decided. */
    public enum Result {
        ALLOWED,
        /** The sender lacks the permission. */
        NO_PERMISSION,
        /** The target's privacy switches don't allow it. */
        PRIVATE
    }

    private Access() {
    }

    /** May {@code viewer} (whose UUID is {@code viewerId}, null for the console) see the target's profile and playtime? */
    public static Result view(final CommandSender viewer, final @Nullable UUID viewerId, final UUID target, final PluginConfig config,
                              final Map<String, String> targetSettings, final String ownPermission) {
        if (target.equals(viewerId)) {
            return Permissions.has(viewer, ownPermission) ? Result.ALLOWED : Result.NO_PERMISSION;
        }
        if (!Permissions.has(viewer, Permissions.OTHERS)) {
            return Result.NO_PERMISSION;
        }
        if (config.privacy(Privacy.HIDE_PROFILE, targetSettings) && !Permissions.has(viewer, Permissions.BYPASS_PRIVACY)) {
            return Result.PRIVATE;
        }
        return Result.ALLOWED;
    }

    /**
     * May {@code viewer} (whose UUID is {@code viewerId}) see the target's shop stats, once they may
     * see the profile or compare? Not when the target hides them, unless it's the viewer themselves or
     * staff with {@code ostats.admin.bypass-privacy}.
     */
    public static boolean shops(final CommandSender viewer, final @Nullable UUID viewerId, final UUID target, final PluginConfig config,
                                final Map<String, String> targetSettings) {
        return target.equals(viewerId) || !config.privacy(Privacy.HIDE_SHOPS, targetSettings)
            || Permissions.has(viewer, Permissions.BYPASS_PRIVACY);
    }

    /** May {@code viewer} compare themselves with the target? A hidden profile can't be compared with either. */
    public static Result compare(final CommandSender viewer, final PluginConfig config, final Map<String, String> targetSettings) {
        if (!Permissions.has(viewer, Permissions.COMPARE)) {
            return Result.NO_PERMISSION;
        }
        final boolean closed = config.privacy(Privacy.HIDE_PROFILE, targetSettings) || config.privacy(Privacy.NO_COMPARE, targetSettings);
        if (closed && !Permissions.has(viewer, Permissions.BYPASS_PRIVACY)) {
            return Result.PRIVATE;
        }
        return Result.ALLOWED;
    }
}
