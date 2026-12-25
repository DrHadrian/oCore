package de.drhadrian.oPACServerBridge.log;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * One logged action, as kept in the claim history (all storage backends) and written to the log files.
 * Immutable, safe to pass between threads.
 *
 * @param time      when it happened (epoch milliseconds)
 * @param action    one of {@link #CLAIM}, {@link #UNCLAIM}, …
 * @param actor     the player who did it, or {@link ActionLog#AUTOMATIC} when no player is behind it
 * @param actorId   the player's UUID; null for {@link ActionLog#AUTOMATIC}
 * @param ownerId   whose claims or settings changed (the server's fixed id for server claims); null for storage actions
 * @param ownerName that owner's name at the time
 * @param dimension where (e.g. {@code minecraft:overworld}); null for actions without a place
 * @param minX      the changed chunks' bounding box (chunk coordinates), only with a dimension and an area
 * @param chunks    how many chunks changed (0 for actions without chunks)
 * @param detail    the rest: a color, a claim title, whom an admin now claims for, a storage type
 */
public record HistoryEntry(long time, String action, String actor, @Nullable UUID actorId,
                           @Nullable UUID ownerId, @Nullable String ownerName,
                           @Nullable String dimension, boolean hasArea, int minX, int minZ, int maxX, int maxZ,
                           int chunks, @Nullable String detail) {

    /** Claimed chunks (map selection or /claims claim); detail is empty. */
    public static final String CLAIM = "CLAIM";
    /** Unclaimed chunks; one entry per previous owner. */
    public static final String UNCLAIM = "UNCLAIM";
    /** All claims of the owner removed (/claims unclaimall); one entry per dimension, without an area. */
    public static final String UNCLAIM_ALL = "UNCLAIM_ALL";
    /** detail: {@code #RRGGBB}, or {@code reset}. */
    public static final String COLOR_CHANGED = "COLOR_CHANGED";
    /** detail: the new claim title, or empty when it was removed. */
    public static final String TITLE_CHANGED = "TITLE_CHANGED";
    /** An admin now claims for someone else or themselves; detail: {@code self}, {@code server} or {@code player}. */
    public static final String ACTING_AS = "ACTING_AS";
    /** detail: {@code <from> -> <to>, <n> claims}. */
    public static final String STORAGE_MIGRATED = "STORAGE_MIGRATED";
    /** detail: {@code <from> -> <to>}. */
    public static final String STORAGE_SWITCHED = "STORAGE_SWITCHED";

    /** Longest stored text (names, titles, details); longer text is cut. */
    public static final int MAX_TEXT = 100;

    public HistoryEntry {
        actor = cut(actor);
        ownerName = ownerName == null ? null : cut(ownerName);
        detail = detail == null ? null : cut(detail);
    }

    /** True if {@code (x, z)} in {@code dimension} lies inside this entry's area. */
    public boolean covers(String dimension, int x, int z) {
        return this.hasArea && dimension.equals(this.dimension)
                && x >= this.minX && x <= this.maxX && z >= this.minZ && z <= this.maxZ;
    }

    /** True if the player did it or it changed their claims or settings. */
    public boolean involves(UUID player) {
        return player.equals(this.actorId) || player.equals(this.ownerId);
    }

    private static String cut(String text) {
        String flat = text.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        return flat.length() > MAX_TEXT ? flat.substring(0, MAX_TEXT) : flat;
    }
}
