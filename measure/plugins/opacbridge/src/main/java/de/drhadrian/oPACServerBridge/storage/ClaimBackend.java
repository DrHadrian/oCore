package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;

import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.log.HistoryQuery;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/**
 * Where claims and their history are persisted. All methods may block (disk or network): call them off the game
 * threads, except {@link #load}, which runs once at startup. Implementations synchronize their methods, so calls on
 * one instance never overlap (the save timer, history lookups and the daily clean-up may come from different threads).
 */
public interface ClaimBackend {

    /** "yaml" or "mysql". */
    String type();

    /** Short human description for logs, without secrets. */
    String describe();

    /**
     * Loads everything into the (empty) store. Unreadable single records go to {@code warn} and are skipped.
     * Throws if the storage as a whole cannot be read, so the plugin never runs on an empty store by mistake.
     *
     * @return true if the full state should now be written back (a new or migrated storage)
     */
    boolean load(ClaimStore into, Consumer<String> warn) throws IOException;

    /** Writes the changes durably, all or nothing where the backend allows it. */
    void save(ChangeSet changes) throws IOException;

    /** Replaces whatever the storage holds with exactly this state (used when copying between backends). */
    void replaceAll(ChangeSet everything) throws IOException;

    // ------------------------------------------------------------------ history (logging.history)

    /** Appends history entries, oldest first. */
    void appendHistory(List<HistoryEntry> entries) throws IOException;

    /** Entries matching {@code query}, newest first, skipping {@code offset}, at most {@code limit}. */
    List<HistoryEntry> history(HistoryQuery query, int offset, int limit) throws IOException;

    /** Every history entry, oldest first (copying between backends). */
    List<HistoryEntry> allHistory() throws IOException;

    /** Replaces the whole history with exactly these entries (copying between backends). */
    void replaceHistory(List<HistoryEntry> entries) throws IOException;

    /** Deletes the entries from before {@code epochMillis} ({@code logging.keep-days}); returns how many. */
    int deleteHistoryBefore(long epochMillis) throws IOException;

    /**
     * Copies everything the storage holds aside before a migration overwrites it: YAML and SQLite into
     * {@code backups/} in the data folder, MySQL/MariaDB into copies of its tables with a {@code _bak_<time>} suffix.
     * Never changes the storage itself.
     *
     * @param reason part of the backup's name, e.g. {@code before-migration}
     * @return where the copy went, for the log
     */
    String backup(String reason) throws IOException;

    /** Verifies that the storage is reachable (cheap; used by the status command). */
    default void ping() throws IOException {
    }

    void close();
}
