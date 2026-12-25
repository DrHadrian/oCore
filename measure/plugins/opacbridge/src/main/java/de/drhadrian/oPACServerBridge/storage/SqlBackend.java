package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ChunkPos;
import de.drhadrian.oPACServerBridge.claims.ClaimStorage;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.log.HistoryQuery;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Shared SQL logic of the SQLite and MySQL/MariaDB backends. The two differ only in how a connection is opened
 * and in the {@link SqlDialect} used to create the tables. Changes are written as small batches inside a
 * transaction; a connection is opened per operation, so a restarted database never leaves a stale one behind.
 */
abstract class SqlBackend implements ClaimBackend {
    private static final int BATCH = 1000;

    private final SqlDialect dialect;
    protected final String ownersTable;
    protected final String claimsTable;
    protected final String historyTable;
    private boolean tablesReady;

    protected SqlBackend(SqlDialect dialect, String tablePrefix) {
        this.dialect = dialect;
        this.ownersTable = tablePrefix + "owners";
        this.claimsTable = tablePrefix + "claims";
        this.historyTable = tablePrefix + "history";
    }

    /** Opens a new connection; the caller closes it. */
    protected abstract Connection connect() throws SQLException;

    @Override
    public synchronized boolean load(ClaimStore into, Consumer<String> warn) throws IOException {
        int skipped = 0;
        String firstProblem = null;
        try (Connection db = connect()) {
            ensureTables(db);
            try (Statement st = db.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT uuid, name, color, claim_name FROM " + ownersTable)) {
                    while (rs.next()) {
                        try {
                            ClaimStore.Owner owner = new ClaimStore.Owner(rs.getString(2), rs.getInt(3) & 0xFFFFFF);
                            String title = rs.getString(4);
                            owner.claimName = title == null ? "" : title;
                            into.putOwner(UUID.fromString(rs.getString(1)), owner);
                        } catch (RuntimeException e) {
                            skipped++;
                            firstProblem = firstProblem != null ? firstProblem : "owner row " + rs.getString(1);
                        }
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT dimension, x, z, owner FROM " + claimsTable)) {
                    while (rs.next()) {
                        try {
                            into.claim(rs.getString(1), rs.getInt(2), rs.getInt(3), UUID.fromString(rs.getString(4)));
                        } catch (RuntimeException e) {
                            skipped++;
                            firstProblem = firstProblem != null ? firstProblem : "claim row " + rs.getString(1)
                                    + " " + rs.getInt(2) + "," + rs.getInt(3);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Could not read claims from " + type() + ": " + e.getMessage(), e);
        }
        if (skipped > 0) {
            warn.accept(skipped + " unreadable row(s) in the database were skipped (they were left untouched). "
                    + "First problem: " + firstProblem);
        }
        into.ensureOwnersForClaims();
        into.clearDirty();
        return false;
    }

    @Override
    public synchronized void save(ChangeSet changes) throws IOException {
        if (changes.isEmpty()) {
            return;
        }
        try (Connection db = connect()) {
            ensureTables(db);
            db.setAutoCommit(false);
            try {
                writeOwners(db, changes.owners());
                writeClaims(db, changes.claims());
                db.commit();
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(db);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("Could not save claims to " + type() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized void replaceAll(ChangeSet everything) throws IOException {
        try (Connection db = connect()) {
            ensureTables(db);
            db.setAutoCommit(false);
            try {
                try (Statement st = db.createStatement()) {
                    st.executeUpdate("DELETE FROM " + claimsTable);
                    st.executeUpdate("DELETE FROM " + ownersTable);
                }
                writeOwners(db, everything.owners());
                writeClaims(db, everything.claims());
                db.commit();
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(db);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("Could not write claims to " + type() + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ history

    private static final String HISTORY_COLUMNS = "created, action, actor, actor_uuid, owner_uuid, owner_name, "
            + "dimension, has_area, min_x, min_z, max_x, max_z, chunks, detail";

    @Override
    public synchronized void appendHistory(List<HistoryEntry> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }
        try (Connection db = connect()) {
            ensureTables(db);
            db.setAutoCommit(false);
            try {
                insertHistory(db, entries);
                db.commit();
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(db);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("Could not save the claim history to " + type() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized List<HistoryEntry> history(HistoryQuery query, int offset, int limit) throws IOException {
        String where = switch (query) {
            case HistoryQuery.ByPlayer by -> "actor_uuid = ? OR owner_uuid = ?";
            case HistoryQuery.At at -> "dimension = ? AND has_area = 1 AND min_x <= ? AND max_x >= ? "
                    + "AND min_z <= ? AND max_z >= ?";
        };
        try (Connection db = connect()) {
            ensureTables(db);
            try (PreparedStatement ps = db.prepareStatement("SELECT " + HISTORY_COLUMNS + " FROM " + historyTable
                    + " WHERE " + where + " ORDER BY created DESC, id DESC LIMIT ? OFFSET ?")) {
                int i = 1;
                switch (query) {
                    case HistoryQuery.ByPlayer by -> {
                        ps.setString(i++, by.player().toString());
                        ps.setString(i++, by.player().toString());
                    }
                    case HistoryQuery.At at -> {
                        ps.setString(i++, at.dimension());
                        ps.setInt(i++, at.chunkX());
                        ps.setInt(i++, at.chunkX());
                        ps.setInt(i++, at.chunkZ());
                        ps.setInt(i++, at.chunkZ());
                    }
                }
                ps.setInt(i++, Math.max(0, limit));
                ps.setInt(i, Math.max(0, offset));
                return readHistory(ps);
            }
        } catch (SQLException e) {
            throw new IOException("Could not read the claim history from " + type() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized List<HistoryEntry> allHistory() throws IOException {
        try (Connection db = connect()) {
            ensureTables(db);
            try (PreparedStatement ps = db.prepareStatement("SELECT " + HISTORY_COLUMNS + " FROM " + historyTable
                    + " ORDER BY created, id")) {
                return readHistory(ps);
            }
        } catch (SQLException e) {
            throw new IOException("Could not read the claim history from " + type() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized void replaceHistory(List<HistoryEntry> entries) throws IOException {
        try (Connection db = connect()) {
            ensureTables(db);
            db.setAutoCommit(false);
            try {
                try (Statement st = db.createStatement()) {
                    st.executeUpdate("DELETE FROM " + historyTable);
                }
                insertHistory(db, entries);
                db.commit();
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(db);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("Could not write the claim history to " + type() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized int deleteHistoryBefore(long epochMillis) throws IOException {
        int deleted = 0;
        try (Connection db = connect()) {
            ensureTables(db);
            // in batches, so a big clean-up never holds a long lock
            String sql = "DELETE FROM " + historyTable + " WHERE id IN (SELECT id FROM (SELECT id FROM " + historyTable
                    + " WHERE created < ? ORDER BY id LIMIT " + BATCH + ") AS old)";
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                while (true) {
                    ps.setLong(1, epochMillis);
                    int n = ps.executeUpdate();
                    deleted += n;
                    if (n < BATCH) {
                        break;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Could not delete old claim history in " + type() + ": " + e.getMessage(), e);
        }
        return deleted;
    }

    private void insertHistory(Connection db, List<HistoryEntry> entries) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO " + historyTable + " (" + HISTORY_COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            int pending = 0;
            for (HistoryEntry e : entries) {
                ps.setLong(1, e.time());
                ps.setString(2, e.action());
                ps.setString(3, e.actor());
                ps.setString(4, e.actorId() == null ? null : e.actorId().toString());
                ps.setString(5, e.ownerId() == null ? null : e.ownerId().toString());
                ps.setString(6, e.ownerName());
                ps.setString(7, e.dimension());
                ps.setInt(8, e.hasArea() ? 1 : 0);
                ps.setInt(9, e.minX());
                ps.setInt(10, e.minZ());
                ps.setInt(11, e.maxX());
                ps.setInt(12, e.maxZ());
                ps.setInt(13, e.chunks());
                ps.setString(14, e.detail());
                ps.addBatch();
                if (++pending % BATCH == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private static List<HistoryEntry> readHistory(PreparedStatement ps) throws SQLException {
        List<HistoryEntry> result = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String actorId = rs.getString(4);
                String ownerId = rs.getString(5);
                result.add(new HistoryEntry(rs.getLong(1), rs.getString(2), rs.getString(3),
                        actorId == null ? null : UUID.fromString(actorId),
                        ownerId == null ? null : UUID.fromString(ownerId),
                        rs.getString(6), rs.getString(7), rs.getInt(8) != 0, rs.getInt(9), rs.getInt(10),
                        rs.getInt(11), rs.getInt(12), rs.getInt(13), rs.getString(14)));
            }
        }
        return result;
    }

    @Override
    public synchronized void ping() throws IOException {
        try (Connection db = connect(); Statement st = db.createStatement()) {
            st.execute("SELECT 1");
        } catch (SQLException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @Override
    public synchronized String backup(String reason) throws IOException {
        try (Connection db = connect()) {
            ensureTables(db);
            return backupNow(db, reason);
        } catch (SQLException e) {
            throw new IOException("Could not back up " + type() + ": " + e.getMessage(), e);
        }
    }

    /** Copies the data aside (see {@link ClaimBackend#backup}); the connection is in auto-commit mode. */
    protected abstract String backupNow(Connection db, String reason) throws SQLException, IOException;

    @Override
    public void close() {
    }

    // ------------------------------------------------------------------ SQL

    private void ensureTables(Connection db) throws SQLException {
        if (tablesReady) {
            return;
        }
        try (Statement st = db.createStatement()) {
            for (String sql : dialect.createStatements(ownersTable, claimsTable, historyTable)) {
                st.executeUpdate(sql);
            }
        }
        tablesReady = true;
    }

    private void writeOwners(Connection db, List<ChangeSet.OwnerRow> owners) throws SQLException {
        if (owners.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = db.prepareStatement("REPLACE INTO " + ownersTable
                + " (uuid, name, color, claim_name) VALUES (?, ?, ?, ?)")) {
            int pending = 0;
            for (ChangeSet.OwnerRow o : owners) {
                ps.setString(1, o.id().toString());
                ps.setString(2, ClaimStorage.sanitize(o.name(), ClaimStorage.MAX_NAME));
                ps.setInt(3, o.color() & 0xFFFFFF);
                ps.setString(4, ClaimStorage.sanitize(o.claimName(), ClaimStorage.MAX_CLAIM_NAME));
                ps.addBatch();
                if (++pending % BATCH == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private void writeClaims(Connection db, List<ChangeSet.ClaimChange> claims) throws SQLException {
        if (claims.isEmpty()) {
            return;
        }
        try (PreparedStatement set = db.prepareStatement("REPLACE INTO " + claimsTable
                + " (dimension, x, z, owner) VALUES (?, ?, ?, ?)");
             PreparedStatement remove = db.prepareStatement("DELETE FROM " + claimsTable
                     + " WHERE dimension = ? AND x = ? AND z = ?")) {
            int setCount = 0;
            int removeCount = 0;
            for (ChangeSet.ClaimChange c : claims) {
                int x = ChunkPos.x(c.packed());
                int z = ChunkPos.z(c.packed());
                if (ChangeSet.NIL.equals(c.owner())) {
                    remove.setString(1, c.dimension());
                    remove.setInt(2, x);
                    remove.setInt(3, z);
                    remove.addBatch();
                    if (++removeCount % BATCH == 0) {
                        remove.executeBatch();
                    }
                } else {
                    set.setString(1, c.dimension());
                    set.setInt(2, x);
                    set.setInt(3, z);
                    set.setString(4, c.owner().toString());
                    set.addBatch();
                    if (++setCount % BATCH == 0) {
                        set.executeBatch();
                    }
                }
            }
            remove.executeBatch();
            set.executeBatch();
        }
    }

    private static void rollbackQuietly(Connection db) {
        try {
            db.rollback();
        } catch (SQLException ignored) {
            // the connection is closed right after; the server rolls back an open transaction itself
        }
    }
}
