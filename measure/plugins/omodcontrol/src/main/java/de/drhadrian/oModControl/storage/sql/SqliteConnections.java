package de.drhadrian.oModControl.storage.sql;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** One connection to the SQLite file, reused for everything (SQLite allows one writer anyway). */
final class SqliteConnections implements ConnectionSource {

    private final File file;
    private final boolean readOnly;
    private Connection connection;

    SqliteConnections(final File file, final boolean readOnly) {
        this.file = file;
        this.readOnly = readOnly;
    }

    @Override
    public Connection get() throws SQLException {
        if (this.connection == null || this.connection.isClosed()) {
            try {
                Class.forName("org.sqlite.JDBC"); // ships with Paper
            } catch (final ClassNotFoundException e) {
                throw new SQLException("The SQLite driver is missing", e);
            }
            final Properties properties = new Properties();
            if (this.readOnly) {
                properties.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
            }
            this.connection = DriverManager.getConnection("jdbc:sqlite:" + this.file.getAbsolutePath(), properties);
            if (!this.readOnly) {
                try (Statement st = this.connection.createStatement()) {
                    st.execute("PRAGMA journal_mode=WAL");
                    st.execute("PRAGMA synchronous=NORMAL");
                }
            }
        }
        return this.connection;
    }

    @Override
    public void release(final Connection connection) {
        // shared connection, stays open
    }

    @Override
    public void close() {
        if (this.connection != null) {
            try {
                this.connection.close();
            } catch (final SQLException ignored) {
                // closing anyway
            }
            this.connection = null;
        }
    }
}
