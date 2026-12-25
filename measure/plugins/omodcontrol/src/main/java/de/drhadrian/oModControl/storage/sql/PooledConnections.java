package de.drhadrian.oModControl.storage.sql;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.drhadrian.oModControl.storage.StorageSettings;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/** A HikariCP pool for MySQL/MariaDB (HikariCP is loaded through plugin.yml {@code libraries}). */
final class PooledConnections implements ConnectionSource {

    private final HikariDataSource pool;

    PooledConnections(final StorageSettings.Mysql mysql, final boolean readOnly) {
        final HikariConfig config = new HikariConfig();
        config.setPoolName("oModControl-MySQL");
        config.setDriverClassName("com.mysql.cj.jdbc.Driver"); // ships with Paper
        config.setJdbcUrl(mysql.jdbcUrl());
        config.setUsername(mysql.username());
        config.setPassword(mysql.password());
        config.setMaximumPoolSize(mysql.poolSize());
        config.setMinimumIdle(Math.min(2, mysql.poolSize()));
        config.setConnectionTimeout(10_000);
        config.setReadOnly(readOnly);
        for (final Map.Entry<String, String> option : mysql.driverProperties().entrySet()) {
            config.addDataSourceProperty(option.getKey(), option.getValue());
        }
        this.pool = new HikariDataSource(config); // connects right away, throws if it can't
    }

    @Override
    public Connection get() throws SQLException {
        return this.pool.getConnection();
    }

    @Override
    public void release(final Connection connection) throws SQLException {
        connection.close();
    }

    @Override
    public void close() {
        this.pool.close();
    }
}
