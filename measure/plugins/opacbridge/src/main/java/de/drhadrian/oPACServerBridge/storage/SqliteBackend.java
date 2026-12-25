package de.drhadrian.oPACServerBridge.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/**
 * Stores claims in a local SQLite file ({@code claims.db} in the data folder). The SQLite JDBC driver is bundled
 * with Paper; it is looked up through the plugin's class loader.
 */
public final class SqliteBackend extends SqlBackend {
    static final String DRIVER = "org.sqlite.JDBC";

    private final Path file;
    private final ClassLoader loader;

    public SqliteBackend(Path file, ClassLoader loader) {
        super(SqlDialect.SQLITE, "opacbridge_");
        this.file = file;
        this.loader = loader;
    }

    @Override
    public String type() {
        return "sqlite";
    }

    @Override
    public String describe() {
        return "SQLite file " + file.getFileName();
    }

    /** A consistent copy of the database file: {@code backups/claims-<reason>-<time>.db}. */
    @Override
    protected String backupNow(Connection db, String reason) throws SQLException, IOException {
        Path target = Backups.freshName(Backups.folder(file), "claims-" + reason, ".db");
        try (Statement st = db.createStatement()) {
            st.execute("VACUUM INTO '" + target.toAbsolutePath().toString().replace("'", "''") + "'");
        }
        return target.toString();
    }

    @Override
    protected Connection connect() throws SQLException {
        try {
            Class.forName(DRIVER, true, loader);
        } catch (ClassNotFoundException e) {
            throw new SQLException("The SQLite JDBC driver (" + DRIVER + ") is not available on this server.", e);
        }
        Properties properties = new Properties();
        properties.setProperty("busy_timeout", "5000");
        return DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath(), properties);
    }
}
