package de.drhadrian.oModControl.storage;

import de.drhadrian.oModControl.storage.sql.SqlBackend;
import de.drhadrian.oModControl.storage.yaml.YamlBackend;
import org.slf4j.Logger;

/** Creates the backend for a storage type. */
public final class StorageBackends {

    private StorageBackends() {
    }

    public static StorageBackend create(final StorageType type, final StorageSettings settings, final Logger logger, final boolean readOnly) {
        return switch (type) {
            case YAML -> new YamlBackend(settings, logger, readOnly);
            case SQLITE, MYSQL -> new SqlBackend(type, settings, logger, readOnly);
        };
    }
}
