package de.drhadrian.oPACServerBridge.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Stores claims in a MySQL or MariaDB database through JDBC (the MariaDB driver, which also talks to MySQL).
 * The tables ({@code <prefix>owners}, {@code <prefix>claims}, {@code <prefix>history}) are created on first use.
 * Changes are written as small batches inside a transaction.
 *
 * <p>Connections come from a HikariCP pool ({@code storage.mysql.pool-size}): they are reused, checked before
 * they are handed out and replaced when the database dropped them, so a restarted database never leaves a stale
 * one behind. The pool is created on first use, which is always off the game threads (startup aside), never in
 * the constructor: creating a backend (a migration, a switch) doesn't wait for the network.
 *
 * <p>The driver and HikariCP are loaded by name from plugin.yml's {@code libraries:}, so this class compiles and the
 * plugin starts without the driver as long as the server doesn't use MySQL.
 */
public final class MysqlBackend extends SqlBackend {
    static final String DRIVER = "org.mariadb.jdbc.Driver";
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._\\-]+|\\[[0-9A-Fa-f:.]+]");
    private static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_$\\-]{1,64}");
    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9_]{0,32}");
    private static final Set<String> SSL_MODES = Set.of("disable", "trust", "verify-ca", "verify-full");

    private final String url;
    private final String username;
    private final String password;
    private final int poolSize;
    private final int timeoutMs;
    private final String describe;
    private final ClassLoader loader;
    /** Created on first use; guarded by this (every database call of {@link SqlBackend} is synchronized). */
    private HikariDataSource pool;
    private boolean closed;

    public MysqlBackend(StorageConfig c, ClassLoader loader) {
        super(SqlDialect.MYSQL, c.tablePrefix());
        if (!HOST.matcher(c.host()).matches()) {
            throw new IllegalArgumentException("storage.mysql.host '" + c.host() + "' is not a valid host name");
        }
        if (!DATABASE.matcher(c.database()).matches()) {
            throw new IllegalArgumentException("storage.mysql.database may only contain letters, digits, _ $ and -");
        }
        if (!PREFIX.matcher(c.tablePrefix()).matches()) {
            throw new IllegalArgumentException("storage.mysql.table-prefix may only contain letters, digits and _ "
                    + "(max 32 characters)");
        }
        if (!SSL_MODES.contains(c.sslMode())) {
            throw new IllegalArgumentException("storage.mysql.ssl-mode must be one of " + SSL_MODES);
        }
        this.loader = loader;
        this.timeoutMs = c.connectTimeoutSeconds() * 1000;
        this.url = "jdbc:mariadb://" + c.host() + ":" + c.port() + "/" + c.database()
                + "?sslMode=" + c.sslMode() + "&connectTimeout=" + timeoutMs + "&socketTimeout=" + (timeoutMs * 3);
        this.username = c.username();
        this.password = c.password();
        this.poolSize = Math.max(1, c.poolSize());
        this.describe = "database " + c.database() + " on " + c.host() + ":" + c.port() + " (tables "
                + ownersTable + ", " + claimsTable + ")";
    }

    @Override
    public String type() {
        return "mysql";
    }

    @Override
    public String describe() {
        return describe;
    }

    /** Copies the owners, claims and history tables to {@code <table>_bak_<time>} (structure and rows). */
    @Override
    protected String backupNow(Connection db, String reason) throws SQLException {
        String suffix = Backups.tableSuffix();
        List<String> copies = new ArrayList<>();
        try (Statement st = db.createStatement()) {
            for (String table : List.of(ownersTable, claimsTable, historyTable)) {
                st.execute("CREATE TABLE " + table + suffix + " LIKE " + table);
                st.execute("INSERT INTO " + table + suffix + " SELECT * FROM " + table);
                copies.add(table + suffix);
            }
        }
        return "tables " + String.join(", ", copies);
    }

    /** A connection from the pool (closing it gives it back). Called inside the synchronized backend methods. */
    @Override
    protected Connection connect() throws SQLException {
        if (closed) {
            throw new SQLException("the MySQL/MariaDB storage is closed");
        }
        if (pool == null) {
            pool = createPool();
        }
        return pool.getConnection();
    }

    private HikariDataSource createPool() throws SQLException {
        try {
            // The driver lives in the plugin's library class loader, next to HikariCP.
            Class.forName(DRIVER, true, loader);
        } catch (ClassNotFoundException e) {
            throw new SQLException("The MariaDB JDBC driver (" + DRIVER + ") is not available. Paper downloads it "
                    + "from Maven Central at startup; check the server log for library download errors.", e);
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("OPACServerBridge-MySQL");
        config.setDriverClassName(DRIVER);
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(Math.min(2, poolSize));
        config.setConnectionTimeout(Math.max(250, timeoutMs)); // how long a caller waits for a connection
        try {
            return new HikariDataSource(config); // connects right away and fails if it can't
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SQLException(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), e);
        }
    }

    /** True once the pool exists (for tests). */
    synchronized boolean pooled() {
        return pool != null && !pool.isClosed();
    }

    /** Closes every pooled connection; the backend can't be used afterwards. Waits for a running call to finish. */
    @Override
    public synchronized void close() {
        closed = true;
        if (pool != null) {
            pool.close();
            pool = null;
        }
    }
}
