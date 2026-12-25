package de.drhadrian.oShops.storage;

import de.drhadrian.oShops.storage.sql.SqlBackend;
import de.drhadrian.oShops.storage.yaml.YamlBackend;
import org.slf4j.Logger;

/** Creates (but doesn't open) the backend for a storage type. */
public final class StorageBackends {

    private StorageBackends() {
    }

    /** @param readOnly for the source of a migration: never creates, upgrades or writes anything */
    public static StorageBackend create(final StorageType type, final StorageSettings settings, final Logger logger, final boolean readOnly) {
        return switch (type) {
            case YAML -> new YamlBackend(settings, logger, readOnly);
            case SQLITE, MYSQL -> new SqlBackend(type, settings, logger, readOnly);
        };
    }
}
