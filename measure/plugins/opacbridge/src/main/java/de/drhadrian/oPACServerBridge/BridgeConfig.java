package de.drhadrian.oPACServerBridge;

import de.drhadrian.oPACServerBridge.claims.ClaimService;
import de.drhadrian.oPACServerBridge.claims.ClaimStorage;
import de.drhadrian.oPACServerBridge.storage.StorageConfig;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.function.Consumer;

/** Typed view of config.yml with sane lower bounds. */
public record BridgeConfig(int defaultClaimLimit, int maxAreaChunks, int maxDistanceChunks,
                           int requestsPerSecond, int saveIntervalSeconds,
                           String serverClaimName, int serverClaimColor, boolean adminActionsIgnoreLimits,
                           StorageConfig storage, boolean logFiles, boolean logHistory, int logKeepDays) {

    /** One selection is processed on the main thread, so its size is capped whatever the config says. */
    static final int MAX_AREA_CAP = 100_000;

    public static BridgeConfig from(FileConfiguration c) {
        return from(c, problem -> { });
    }

    /** Reads the config; every invalid value is reported to {@code warn} (key, bad value, default used). */
    public static BridgeConfig from(FileConfiguration c, Consumer<String> warn) {
        StorageConfig storage = StorageConfig.from(c);
        if (StorageConfig.canonicalType(storage.type()) == null) {
            warn.accept("storage.type = " + storage.type() + " is not yaml, sqlite or mysql; using sqlite");
            storage = storage.withType("sqlite");
        }
        storage = storage.withPoolSize(atLeast(c, "storage.mysql.pool-size", StorageConfig.POOL_SIZE, 1,
                StorageConfig.MAX_POOL_SIZE, warn));
        return new BridgeConfig(
                atLeast(c, "default-claim-limit", 100, 0, Integer.MAX_VALUE, warn),
                atLeast(c, "max-area-chunks", 256, 1, MAX_AREA_CAP, warn),
                atLeast(c, "max-distance-chunks", 0, 0, Integer.MAX_VALUE, warn),
                atLeast(c, "requests-per-second", 10, 1, 1000, warn),
                atLeast(c, "save-interval-seconds", 30, 5, Integer.MAX_VALUE, warn),
                ClaimStorage.sanitize(nonBlank(c.getString("server-claims.name"), "Server"), ClaimStorage.MAX_NAME),
                color(c, warn),
                c.getBoolean("admin-actions-ignore-limits", true),
                storage,
                bool(c, "logging.files", true, warn),
                bool(c, "logging.history", true, warn),
                atLeast(c, "logging.keep-days", 0, 0, 36_500, warn));
    }

    private static boolean bool(FileConfiguration c, String key, boolean fallback, Consumer<String> warn) {
        if (c.contains(key) && !c.isBoolean(key)) {
            warn.accept(key + " = " + c.get(key) + " is not true or false; using " + fallback);
            return fallback;
        }
        return c.getBoolean(key, fallback);
    }

    private static int atLeast(FileConfiguration c, String key, int fallback, int min, int max, Consumer<String> warn) {
        if (c.contains(key) && !c.isInt(key)) {
            warn.accept(key + " = " + c.get(key) + " is not a whole number; using " + fallback);
            return fallback;
        }
        int value = c.getInt(key, fallback);
        int clamped = Math.max(min, Math.min(max, value));
        if (clamped != value) {
            warn.accept(key + " = " + value + " is out of range (" + min + " to " + max + "); using " + clamped);
        }
        return clamped;
    }

    private static int color(FileConfiguration c, Consumer<String> warn) {
        String text = c.getString("server-claims.color");
        int parsed = parseColor(text, -1);
        if (parsed < 0) {
            if (text != null) {
                warn.accept("server-claims.color = " + text + " is not a #RRGGBB color; using #AA0000");
            }
            return 0xAA0000;
        }
        return parsed;
    }

    public ClaimService.Limits limits() {
        return new ClaimService.Limits(maxAreaChunks, maxDistanceChunks);
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /** Accepts "#RRGGBB" or "RRGGBB"; anything else gives the fallback. */
    static int parseColor(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        String hex = text.trim();
        if (hex.startsWith("#")) {
            hex = hex.substring(1);
        }
        if (!hex.matches("[0-9a-fA-F]{6}")) {
            return fallback;
        }
        return Integer.parseInt(hex, 16);
    }
}
