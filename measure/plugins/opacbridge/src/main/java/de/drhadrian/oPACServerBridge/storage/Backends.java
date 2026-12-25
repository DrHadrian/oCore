package de.drhadrian.oPACServerBridge.storage;

import java.nio.file.Path;

/** Creates the configured {@link ClaimBackend}. */
public final class Backends {
    private Backends() {
    }

    /**
     * @param type       "yaml"/"yml", "sqlite" or "mysql"/"mariadb"
     * @param dataFolder the plugin's data folder (claims.yml lives there)
     * @throws IllegalArgumentException with a message fit for the console if the settings are unusable
     */
    public static ClaimBackend create(String type, StorageConfig config, Path dataFolder, ClassLoader loader) {
        String canonical = StorageConfig.canonicalType(type);
        if (canonical == null) {
            throw new IllegalArgumentException("Unknown storage type '" + type + "' (use yaml, sqlite or mysql)");
        }
        return switch (canonical) {
            case "yaml" -> new YamlBackend(dataFolder.resolve("claims.yml"), dataFolder.resolve("claims.txt"));
            case "sqlite" -> new SqliteBackend(dataFolder.resolve("claims.db"), loader);
            default -> new MysqlBackend(config, loader);
        };
    }
}
