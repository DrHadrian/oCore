package de.drhadrian.oGraves.storage;

import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;

/**
 * A grave as stored. {@code x/y/z} is the tombstone's base block; the head sits on the block above.
 *
 * @param style          {@code headstone}, {@code wall} or {@code slab}
 * @param placedBase     block data of the base block this grave placed (kept, so a config change never affects existing graves)
 * @param originalBase   block data that was at the base position before, restored when the grave goes away
 * @param originalHead   block data that was at the head position before
 * @param contents       the items in it now, encoded by {@code GraveItems}
 * @param xp             experience points stored in the grave
 * @param state          {@code active} (in the world), {@code expired} (kept for staff), or finished:
 *                       {@code looted} (emptied), {@code restored} (given back by staff), {@code removed} (deleted by staff)
 * @param placed         true while the tombstone blocks are in the world
 * @param warned         true once the "expires soon" warning was sent
 * @param trusted        players allowed to loot it besides the owner, {@code uuid=name} joined with {@code ;}
 * @param snapshot       the items as they were when the player died (never changed afterwards), encoded by {@code GraveItems}
 * @param snapshotXp     the experience stored when the player died
 * @param finishedAt     when it was looted, restored or removed (0 while it is active or expired)
 * @param finishedBy     who did that: a player name, {@code #oGraves}, or empty while it isn't finished
 * @param finishedById   that player's id, null for {@code #oGraves} and unfinished graves
 */
public record GraveRecord(
    UUID id, UUID owner, String ownerName,
    UUID world, String worldName, int x, int y, int z,
    String style, String placedBase, String originalBase, String originalHead,
    byte[] contents, int xp,
    long createdAt, long expiresAt,
    String state, boolean placed, boolean warned, String trusted,
    byte[] snapshot, int snapshotXp, long finishedAt, String finishedBy, @Nullable UUID finishedById
) {

    /** States of graves that are gone from the world and kept only as history. */
    public static final Set<String> FINISHED = Set.of("looted", "restored", "removed");

    /** True if it was looted, restored or removed (history only). */
    public boolean finished() {
        return FINISHED.contains(this.state);
    }
}
