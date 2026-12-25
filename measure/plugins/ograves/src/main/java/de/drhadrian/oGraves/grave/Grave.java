package de.drhadrian.oGraves.grave;

import de.drhadrian.oGraves.storage.GraveRecord;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A grave in memory; every change is saved through the grave service.
 *
 * <p>Threads (Folia): a grave belongs to the region that owns its tombstone's block and is only
 * changed on that region's thread (Paper: the main thread). Other threads (lists, suggestions,
 * health checks) may read it: every field is volatile, and the items and trusted players are
 * immutable copies that are replaced as a whole, so a reader sees a consistent value that may be a
 * tick old.
 *
 * <p>{@link #base()} is the tombstone's base block (wall or slab), the player head sits on
 * {@link #head()}, the block above.
 */
public final class Grave {

    private final UUID id;
    private final UUID owner;
    private volatile String ownerName;
    private final BlockPos base;
    private final String worldName;
    private final TombstoneStyle style;
    private final String placedBase;
    private final String originalBase;
    private final String originalHead;
    private final long createdAt;
    private volatile List<GraveItem> items = List.of();
    /** The stored item data when it couldn't be read; kept unchanged so nothing is lost. */
    private volatile byte @Nullable [] unreadableContents;
    private volatile int xp;
    /** The items and experience when the player died; never changed afterwards. */
    private volatile byte[] snapshot = new byte[0];
    private volatile int snapshotXp;
    private volatile long expiresAt;
    private volatile GraveState state;
    private volatile boolean placed;
    private volatile boolean warned;
    private volatile Map<UUID, String> trusted = Map.of();
    /** Item hand-overs to a player in another region that aren't finished yet (see GraveService); the grave can't finish meanwhile. */
    private volatile int handOvers;
    /** Changes with every change of the contents, so menus and dialogs can tell when they are stale. */
    private volatile int revision;

    public Grave(final UUID id, final UUID owner, final String ownerName, final BlockPos base, final String worldName,
                 final TombstoneStyle style, final String placedBase, final String originalBase, final String originalHead,
                 final long createdAt, final long expiresAt) {
        this.id = id;
        this.owner = owner;
        this.ownerName = ownerName;
        this.base = base;
        this.worldName = worldName;
        this.style = style;
        this.placedBase = placedBase;
        this.originalBase = originalBase;
        this.originalHead = originalHead;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.state = GraveState.ACTIVE;
    }

    // ------------------------------------------------------------------ identity and place

    public UUID id() {
        return this.id;
    }

    public UUID owner() {
        return this.owner;
    }

    public String ownerName() {
        return this.ownerName;
    }

    public void ownerName(final String name) {
        this.ownerName = name;
    }

    public boolean isOwner(final Player player) {
        return this.owner.equals(player.getUniqueId());
    }

    public BlockPos base() {
        return this.base;
    }

    public BlockPos head() {
        return this.base.up(1);
    }

    public String worldName() {
        return this.worldName;
    }

    public TombstoneStyle style() {
        return this.style;
    }

    public String placedBase() {
        return this.placedBase;
    }

    public String originalBase() {
        return this.originalBase;
    }

    public String originalHead() {
        return this.originalHead;
    }

    public long createdAt() {
        return this.createdAt;
    }

    // ------------------------------------------------------------------ contents

    /** The items, in their stored order. Immutable; change them with {@link #items(List)}. */
    public List<GraveItem> items() {
        return this.items;
    }

    /** Replaces the items (the grave's thread only). */
    public void items(final List<GraveItem> newItems) {
        this.items = List.copyOf(newItems);
        this.revision++;
    }

    public int itemCount() {
        return GraveItems.count(this.items);
    }

    public int xp() {
        return this.xp;
    }

    public void xp(final int value) {
        this.xp = Math.max(0, value);
        this.revision++;
    }

    /** Nothing left to take: no items and no experience. */
    public boolean isEmpty() {
        return this.items.isEmpty() && this.xp == 0 && this.unreadableContents == null;
    }

    /** True when the stored items couldn't be read (see the server log); such a grave can't be looted. */
    public boolean unreadable() {
        return this.unreadableContents != null;
    }

    public void unreadableContents(final byte @Nullable [] data) {
        this.unreadableContents = data;
    }

    public int revision() {
        return this.revision;
    }

    // ------------------------------------------------------------------ life cycle

    public long expiresAt() {
        return this.expiresAt;
    }

    public void expiresAt(final long time) {
        this.expiresAt = time;
    }

    public GraveState state() {
        return this.state;
    }

    public void state(final GraveState newState) {
        this.state = newState;
    }

    public boolean isActive() {
        return this.state == GraveState.ACTIVE;
    }

    /** True while the tombstone blocks are in the world. */
    public boolean placed() {
        return this.placed;
    }

    public void placed(final boolean value) {
        this.placed = value;
    }

    public boolean warned() {
        return this.warned;
    }

    public void warned(final boolean value) {
        this.warned = value;
    }

    // ------------------------------------------------------------------ trust

    /** Players allowed to loot this grave besides the owner, by UUID with their last known name. */
    public Map<UUID, String> trusted() {
        return this.trusted;
    }

    public boolean isTrusted(final UUID player) {
        return this.trusted.containsKey(player);
    }

    /** Returns false if the player was already trusted (the name is refreshed anyway). */
    public boolean trust(final UUID player, final String name) {
        final Map<UUID, String> changed = new LinkedHashMap<>(this.trusted);
        final boolean added = changed.put(player, name) == null;
        this.trusted = Collections.unmodifiableMap(changed);
        return added;
    }

    public boolean untrust(final UUID player) {
        if (!this.trusted.containsKey(player)) {
            return false;
        }
        final Map<UUID, String> changed = new LinkedHashMap<>(this.trusted);
        changed.remove(player);
        this.trusted = Collections.unmodifiableMap(changed);
        return true;
    }

    /** Owner or trusted. Staff access is a permission, checked by the caller. */
    public boolean mayLoot(final UUID player) {
        return this.owner.equals(player) || this.trusted.containsKey(player);
    }

    // ------------------------------------------------------------------ storage

    public GraveRecord record() {
        return this.record(this.state, 0L, "", null);
    }

    /**
     * The record of this grave once it is finished ({@code state} looted, restored or removed by
     * {@code by} at {@code at}): what is in it now, and the snapshot from the death.
     */
    public GraveRecord record(final GraveState recordState, final long at, final String by, final @Nullable UUID byId) {
        final byte[] contents = this.unreadableContents != null ? this.unreadableContents : GraveItems.encode(this.items);
        return new GraveRecord(this.id, this.owner, this.ownerName, this.base.world(), this.worldName, this.base.x(), this.base.y(),
            this.base.z(), this.style.id(), this.placedBase, this.originalBase, this.originalHead, contents, this.xp, this.createdAt,
            this.expiresAt, recordState.id(), this.placed, this.warned, encodeTrusted(this.trusted), this.snapshot, this.snapshotXp,
            at, by, byId);
    }

    /** What was in the grave when the player died (encoded by {@link GraveItems}), and the experience. */
    public byte[] snapshot() {
        return this.snapshot;
    }

    public int snapshotXp() {
        return this.snapshotXp;
    }

    /** Set once, when the grave is created or loaded. */
    public void snapshot(final byte[] items, final int experience) {
        this.snapshot = items.clone();
        this.snapshotXp = experience;
    }

    /** {@code uuid=name;uuid=name}. Player names never contain {@code =} or {@code ;}. */
    public static String encodeTrusted(final Map<UUID, String> trusted) {
        final StringBuilder out = new StringBuilder();
        for (final Map.Entry<UUID, String> entry : trusted.entrySet()) {
            if (!out.isEmpty()) {
                out.append(';');
            }
            out.append(entry.getKey()).append('=').append(entry.getValue().replace("=", "").replace(";", ""));
        }
        return out.toString();
    }

    /** Reads what {@link #encodeTrusted} wrote; malformed entries are skipped. */
    public static Map<UUID, String> decodeTrusted(final @Nullable String text) {
        final Map<UUID, String> out = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (final String entry : text.split(";")) {
            final int eq = entry.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                out.put(UUID.fromString(entry.substring(0, eq).trim()), entry.substring(eq + 1).trim());
            } catch (final IllegalArgumentException ignored) {
                // not a UUID: skip the entry
            }
        }
        return out;
    }

    /** Loads the trusted players read from storage. */
    public void loadTrusted(final Map<UUID, String> players) {
        this.trusted = Collections.unmodifiableMap(new LinkedHashMap<>(players));
    }

    // ------------------------------------------------------------------ hand-overs

    /** True while items of this grave are on their way to a player in another region. */
    public boolean handingOver() {
        return this.handOvers > 0;
    }

    /** A hand-over started (the grave's thread only). */
    public void handOverStarted() {
        this.handOvers++;
    }

    /** A hand-over ended, delivered or not (the grave's thread only). */
    public void handOverEnded() {
        this.handOvers = Math.max(0, this.handOvers - 1);
    }

    @Override
    public String toString() {
        return "Grave[" + this.id + " of " + this.ownerName + " at " + this.worldName + " " + this.base.x() + ", " + this.base.y()
            + ", " + this.base.z() + ", " + this.state.id() + "]";
    }
}
