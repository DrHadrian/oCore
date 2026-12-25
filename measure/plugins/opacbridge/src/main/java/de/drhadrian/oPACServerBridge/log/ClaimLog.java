package de.drhadrian.oPACServerBridge.log;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Where every logged action goes: the log file right away ({@code logging.files}), and the history queue
 * ({@code logging.history}), which the save timer writes to the active storage together with the claims.
 * Safe from any thread.
 */
public final class ClaimLog {
    private final ActionLog files;
    private final ConcurrentLinkedDeque<HistoryEntry> pending = new ConcurrentLinkedDeque<>();
    private volatile boolean history;

    public ClaimLog(ActionLog files) {
        this.files = files;
    }

    /** Applies {@code logging.files} and {@code logging.history}; turning one off stops new entries only. */
    public void configure(boolean files, boolean history) {
        this.files.enabled(files);
        this.history = history;
    }

    public boolean filesEnabled() {
        return this.files.enabled();
    }

    public boolean historyEnabled() {
        return this.history;
    }

    public ActionLog files() {
        return this.files;
    }

    /** Logs one action that already happened. */
    public void record(HistoryEntry entry) {
        this.files.write(entry);
        if (this.history) {
            this.pending.addLast(entry);
        }
    }

    /** Whether history entries wait to be written. */
    public boolean hasPending() {
        return !this.pending.isEmpty();
    }

    /** Takes every waiting history entry, oldest first. */
    public List<HistoryEntry> drain() {
        List<HistoryEntry> batch = new ArrayList<>();
        for (HistoryEntry entry; (entry = this.pending.pollFirst()) != null; ) {
            batch.add(entry);
        }
        return batch;
    }

    /** Puts entries back whose write failed, in front of newer ones (keeps the order). */
    public void requeue(List<HistoryEntry> failed) {
        for (int i = failed.size() - 1; i >= 0; i--) {
            this.pending.addFirst(failed.get(i));
        }
    }

    /** Waiting entries, oldest first, without taking them (for history lookups before the next save). */
    public Collection<HistoryEntry> pendingSnapshot() {
        return List.copyOf(this.pending);
    }

    // ------------------------------------------------------------------ building entries

    /** Name of who did it: the player, or {@link ActionLog#AUTOMATIC}. */
    public static String actorName(CommandSender sender) {
        return sender instanceof Player player ? player.getName() : ActionLog.AUTOMATIC;
    }

    public static @Nullable UUID actorId(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    /** An action without a place (look, acting as, storage). */
    public static HistoryEntry simple(String action, String actor, @Nullable UUID actorId,
                                      @Nullable UUID ownerId, @Nullable String ownerName, @Nullable String detail) {
        return new HistoryEntry(System.currentTimeMillis(), action, actor, actorId, ownerId, ownerName,
                null, false, 0, 0, 0, 0, 0, detail);
    }

    /** Chunks claimed or unclaimed in one dimension; the area is the bounding box of {@code packedChunks}. */
    public static HistoryEntry chunks(String action, String actor, @Nullable UUID actorId, UUID ownerId,
                                      @Nullable String ownerName, String dimension, long[] packedChunks) {
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (long packed : packedChunks) {
            int x = de.drhadrian.oPACServerBridge.claims.ChunkPos.x(packed);
            int z = de.drhadrian.oPACServerBridge.claims.ChunkPos.z(packed);
            minX = Math.min(minX, x);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxZ = Math.max(maxZ, z);
        }
        boolean area = packedChunks.length > 0;
        return new HistoryEntry(System.currentTimeMillis(), action, actor, actorId, ownerId, ownerName,
                dimension, area, area ? minX : 0, area ? minZ : 0, area ? maxX : 0, area ? maxZ : 0,
                packedChunks.length, null);
    }

    /** All claims of an owner in one dimension removed: no area (they can be spread anywhere). */
    public static HistoryEntry unclaimAll(String actor, @Nullable UUID actorId, UUID ownerId, @Nullable String ownerName,
                                          String dimension, int chunks) {
        return new HistoryEntry(System.currentTimeMillis(), HistoryEntry.UNCLAIM_ALL, actor, actorId, ownerId,
                ownerName, dimension, false, 0, 0, 0, 0, chunks, null);
    }
}
