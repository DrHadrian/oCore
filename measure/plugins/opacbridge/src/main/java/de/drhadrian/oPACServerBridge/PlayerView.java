package de.drhadrian.oPACServerBridge;

import de.drhadrian.oPACServerBridge.command.Permissions;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;

import java.util.Locale;
import java.util.UUID;

/**
 * What the plugin needs to know about a player, read on that player's own thread (Folia) and handed to the global
 * thread, which owns all claim data: who they are, where they stand, their language and their permissions.
 * Sending them a message or a plugin message is safe from any thread, so {@link #player()} is kept for that only;
 * never read anything else from it on another thread.
 *
 * @param ownLimit    claim limit for their own claims (highest opacbridge.limit.&lt;n&gt;, unlimited = MAX_VALUE)
 * @param ownDistance reach in chunks for their own claims (highest opacbridge.distance.&lt;n&gt;, 0 = unlimited)
 */
public record PlayerView(Player player, UUID id, String name, Locale locale, String dimension, int chunkX, int chunkZ,
                         boolean canClaim, boolean canUnclaim, boolean bypass, boolean adminServer,
                         boolean adminImpersonate, int ownLimit, int ownDistance) {

    /** Reads the player; call it on the player's own thread. */
    public static PlayerView of(Player player, BridgeConfig config) {
        Location location = player.getLocation();
        return new PlayerView(player, player.getUniqueId(), player.getName(), player.locale(),
                Main.dimensionOf(player.getWorld()), location.getBlockX() >> 4, location.getBlockZ() >> 4,
                player.hasPermission(Permissions.CLAIM), player.hasPermission(Permissions.UNCLAIM),
                player.hasPermission(Permissions.BYPASS), player.hasPermission(Permissions.ADMIN_SERVER),
                player.hasPermission(Permissions.ADMIN_IMPERSONATE),
                claimLimit(player, config.defaultClaimLimit()), distance(player, config.maxDistanceChunks()));
    }

    /** Highest granted opacbridge.limit.&lt;n&gt; permission, "unlimited", or {@code fallback}. */
    static int claimLimit(Player player, int fallback) {
        Integer best = null;
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            String permission = info.getPermission();
            if (!info.getValue() || !permission.startsWith(Permissions.LIMIT_PREFIX)) {
                continue;
            }
            String rest = permission.substring(Permissions.LIMIT_PREFIX.length());
            if (rest.equals("unlimited")) {
                return Integer.MAX_VALUE;
            }
            try {
                int value = Integer.parseInt(rest);
                if (best == null || value > best) {
                    best = value;
                }
            } catch (NumberFormatException ignored) {
                // not a number: not a limit node
            }
        }
        return best != null ? best : fallback;
    }

    /** Highest granted opacbridge.distance.&lt;n&gt; permission, "unlimited" (0), or {@code fallback}. */
    static int distance(Player player, int fallback) {
        Integer best = null;
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            String permission = info.getPermission();
            if (!info.getValue() || !permission.startsWith(Permissions.DISTANCE_PREFIX)) {
                continue;
            }
            String rest = permission.substring(Permissions.DISTANCE_PREFIX.length());
            if (rest.equals("unlimited")) {
                return 0;
            }
            try {
                int value = Integer.parseInt(rest);
                if (value <= 0) {
                    return 0;
                }
                if (best == null || value > best) {
                    best = value;
                }
            } catch (NumberFormatException ignored) {
                // not a number: not a distance node
            }
        }
        return best != null ? best : fallback;
    }
}
