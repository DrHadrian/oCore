package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.function.Consumer;

/**
 * Copies all claims (and the claim history) into another storage backend, verifies the result with counts and a checksum over every
 * record, and restores the target's previous content if anything goes wrong. A target that already holds data is backed up first
 * ({@link ClaimBackend#backup}). Blocking: run it off the main thread.
 */
public final class StorageMigrator {
    private StorageMigrator() {
    }

    /**
     * @param claims   chunks written, @param owners owner records written, @param replaced claims the target held before,
     * @param history  history entries written, @param backup where the target's old data went (or why there is none)
     */
    public record Result(int claims, int owners, int replaced, int history, String backup) {
    }

    /** Number of claims the target currently holds (used to ask before overwriting). */
    public static int countClaims(ClaimBackend target, Consumer<String> warn) throws IOException {
        ClaimStore store = new ClaimStore();
        target.load(store, warn);
        return store.totalClaims();
    }

    /** Reads a whole backend into a change set. */
    public static ChangeSet read(ClaimBackend source, Consumer<String> warn) throws IOException {
        ClaimStore store = new ClaimStore();
        source.load(store, warn);
        return store.fullChangeSet();
    }

    /** Copies claims and owners only (the target's history is left as it is). */
    public static Result migrate(ChangeSet data, ClaimBackend target, Consumer<String> warn) throws IOException {
        return migrate(data, null, target, warn);
    }

    /**
     * Copies claims, owners and (if not null) the whole claim history. On any failure the target gets back what it
     * held before, history included.
     */
    public static Result migrate(ChangeSet data, java.util.List<HistoryEntry> history, ClaimBackend target,
                                 Consumer<String> warn) throws IOException {
        ClaimStore previous = new ClaimStore();
        target.load(previous, warn); // fails here, before anything is touched, if the target is unusable
        ChangeSet backup = previous.fullChangeSet();
        java.util.List<HistoryEntry> historyBackup = history == null ? null : target.allHistory();
        // What this migration overwrites goes aside first; if that fails, nothing is touched.
        boolean overwrites = !backup.claims().isEmpty() || !backup.owners().isEmpty()
                || historyBackup != null && !historyBackup.isEmpty();
        String backupPlace;
        try {
            backupPlace = overwrites ? target.backup("before-migration") : "not needed, the target was empty";
        } catch (IOException | RuntimeException e) {
            throw new IOException("could not back up the target before overwriting it: " + e.getMessage(), e);
        }
        IOException failure = null;
        try {
            target.replaceAll(data);
            ClaimStore after = new ClaimStore();
            target.load(after, warn);
            ChangeSet written = after.fullChangeSet();
            if (written.claims().size() != data.claims().size() || written.owners().size() != data.owners().size()) {
                failure = new IOException("verification failed: expected " + data.claims().size() + " claims and "
                        + data.owners().size() + " owners but found " + written.claims().size() + " and "
                        + written.owners().size());
            } else if (!checksum(data).equals(checksum(written))) {
                failure = new IOException("verification failed: the copied records differ from the source");
            } else if (history != null) {
                target.replaceHistory(history);
                int copied = target.allHistory().size();
                if (copied != history.size()) {
                    failure = new IOException("verification failed: expected " + history.size()
                            + " history entries but found " + copied);
                }
            }
        } catch (IOException | RuntimeException e) {
            failure = e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
        if (failure != null) {
            try {
                target.replaceAll(backup);
                if (historyBackup != null) {
                    target.replaceHistory(historyBackup);
                }
            } catch (IOException | RuntimeException restoreError) {
                failure.addSuppressed(restoreError);
            }
            throw failure;
        }
        return new Result(data.claims().size(), data.owners().size(), backup.claims().size(),
                history == null ? 0 : history.size(), backupPlace);
    }

    /** Order-independent SHA-256 over every claim and owner record. */
    public static String checksum(ChangeSet data) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        data.claims().stream()
                .sorted(Comparator.comparing(ChangeSet.ClaimChange::dimension)
                        .thenComparingLong(ChangeSet.ClaimChange::packed))
                .forEach(c -> update(digest, "C|" + c.dimension() + "|" + c.packed() + "|" + c.owner()));
        data.owners().stream()
                .sorted(Comparator.comparing(o -> o.id().toString()))
                .forEach(o -> update(digest, "O|" + o.id() + "|" + o.name() + "|" + (o.color() & 0xFFFFFF) + "|"
                        + o.claimName()));
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void update(MessageDigest digest, String line) {
        digest.update(line.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }
}
