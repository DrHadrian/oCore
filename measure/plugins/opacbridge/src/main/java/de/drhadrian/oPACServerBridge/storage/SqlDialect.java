package de.drhadrian.oPACServerBridge.storage;

import java.util.List;

/** The few places where SQLite and MySQL/MariaDB differ. Everything else is shared in {@link SqlBackend}. */
enum SqlDialect {
    SQLITE {
        @Override
        List<String> createStatements(String owners, String claims, String history) {
            return List.of(
                    "CREATE TABLE IF NOT EXISTS " + owners + " ("
                            + "uuid TEXT NOT NULL PRIMARY KEY, "
                            + "name TEXT NOT NULL, "
                            + "color INTEGER NOT NULL, "
                            + "claim_name TEXT NOT NULL DEFAULT '')",
                    "CREATE TABLE IF NOT EXISTS " + claims + " ("
                            + "dimension TEXT NOT NULL, "
                            + "x INTEGER NOT NULL, "
                            + "z INTEGER NOT NULL, "
                            + "owner TEXT NOT NULL, "
                            + "PRIMARY KEY (dimension, x, z))",
                    "CREATE INDEX IF NOT EXISTS idx_" + claims + "_owner ON " + claims + " (owner)",
                    "CREATE TABLE IF NOT EXISTS " + history + " ("
                            + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                            + "created INTEGER NOT NULL, "
                            + "action TEXT NOT NULL, "
                            + "actor TEXT NOT NULL, "
                            + "actor_uuid TEXT, "
                            + "owner_uuid TEXT, "
                            + "owner_name TEXT, "
                            + "dimension TEXT, "
                            + "has_area INTEGER NOT NULL, "
                            + "min_x INTEGER NOT NULL, "
                            + "min_z INTEGER NOT NULL, "
                            + "max_x INTEGER NOT NULL, "
                            + "max_z INTEGER NOT NULL, "
                            + "chunks INTEGER NOT NULL, "
                            + "detail TEXT)",
                    "CREATE INDEX IF NOT EXISTS idx_" + history + "_actor ON " + history + " (actor_uuid, created)",
                    "CREATE INDEX IF NOT EXISTS idx_" + history + "_owner ON " + history + " (owner_uuid, created)",
                    "CREATE INDEX IF NOT EXISTS idx_" + history + "_place ON " + history + " (dimension, created)",
                    "CREATE INDEX IF NOT EXISTS idx_" + history + "_created ON " + history + " (created)");
        }
    },
    MYSQL {
        @Override
        List<String> createStatements(String owners, String claims, String history) {
            return List.of(
                    "CREATE TABLE IF NOT EXISTS " + owners + " ("
                            + "uuid CHAR(36) NOT NULL PRIMARY KEY, "
                            + "name VARCHAR(64) NOT NULL, "
                            + "color INT NOT NULL, "
                            + "claim_name VARCHAR(128) NOT NULL DEFAULT ''"
                            + ") DEFAULT CHARSET=utf8mb4",
                    "CREATE TABLE IF NOT EXISTS " + claims + " ("
                            + "dimension VARCHAR(128) NOT NULL, "
                            + "x INT NOT NULL, "
                            + "z INT NOT NULL, "
                            + "owner CHAR(36) NOT NULL, "
                            + "PRIMARY KEY (dimension, x, z), "
                            + "INDEX idx_owner (owner)"
                            + ") DEFAULT CHARSET=utf8mb4",
                    "CREATE TABLE IF NOT EXISTS " + history + " ("
                            + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, "
                            + "created BIGINT NOT NULL, "
                            + "action VARCHAR(32) NOT NULL, "
                            + "actor VARCHAR(100) NOT NULL, "
                            + "actor_uuid CHAR(36) NULL, "
                            + "owner_uuid CHAR(36) NULL, "
                            + "owner_name VARCHAR(100) NULL, "
                            + "dimension VARCHAR(128) NULL, "
                            + "has_area TINYINT NOT NULL, "
                            + "min_x INT NOT NULL, "
                            + "min_z INT NOT NULL, "
                            + "max_x INT NOT NULL, "
                            + "max_z INT NOT NULL, "
                            + "chunks INT NOT NULL, "
                            + "detail VARCHAR(100) NULL, "
                            + "INDEX idx_actor (actor_uuid, created), "
                            + "INDEX idx_owner (owner_uuid, created), "
                            + "INDEX idx_place (dimension, created), "
                            + "INDEX idx_created (created)"
                            + ") DEFAULT CHARSET=utf8mb4");
        }
    };

    abstract List<String> createStatements(String owners, String claims, String history);
}
