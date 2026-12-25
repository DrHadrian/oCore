package de.drhadrian.oModControl.storage.sql;

import java.sql.Connection;
import java.sql.SQLException;

/** Hands out connections: one shared connection for SQLite, a pool for MySQL/MariaDB. */
interface ConnectionSource extends AutoCloseable {

    Connection get() throws SQLException;

    /** Gives a connection from {@link #get} back (closing returns a pooled one to the pool). */
    void release(Connection connection) throws SQLException;

    @Override
    void close();
}
