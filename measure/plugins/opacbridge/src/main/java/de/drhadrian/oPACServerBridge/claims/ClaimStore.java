package de.drhadrian.oPACServerBridge.claims;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * In-memory claim database: which player owns which chunk in which dimension, plus how each owner
 * looks on the map (name, color, optional claim title). Not thread-safe: use it from the global thread only.
 * The one exception is {@link #ownerNames()} (command suggestions), which is safe from any thread.
 */
public final class ClaimStore {

    /** How an owner's claims are displayed. Mutable; call {@link #markDirty()} after changing. */
    public static final class Owner {
        // volatile: ownerNames() reads names from other threads; changed only on the global thread
        public volatile String name;
        public volatile int color;
        public volatile String claimName = "";

        public Owner(String name, int color) {
            this.name = name;
            this.color = color;
        }
    }

    private final Map<String, Map<Long, UUID>> claims = new LinkedHashMap<>();
    /** Synchronized (iterate inside {@code synchronized (owners)}) so {@link #ownerNames()} works from any thread. */
    private final Map<UUID, Owner> owners = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<UUID, Integer> counts = new HashMap<>();
    /** Owner records changed since the last drain. */
    private boolean ownersDirty;
    /** Change journal: chunks whose owner changed since the last drain (NIL owner = now unclaimed). */
    private final Map<String, Map<Long, UUID>> journal = new LinkedHashMap<>();

    // ------------------------------------------------------------ claims

    public UUID ownerAt(String dimension, int x, int z) {
        Map<Long, UUID> map = claims.get(dimension);
        return map == null ? null : map.get(ChunkPos.pack(x, z));
    }

    /** Claims a free chunk. Returns false (and changes nothing) if somebody already owns it. */
    public boolean claim(String dimension, int x, int z, UUID owner) {
        Map<Long, UUID> map = claims.computeIfAbsent(dimension, k -> new HashMap<>());
        if (map.putIfAbsent(ChunkPos.pack(x, z), owner) != null) {
            return false;
        }
        counts.merge(owner, 1, Integer::sum);
        record(dimension, ChunkPos.pack(x, z), owner);
        return true;
    }

    /** Removes a claim. Returns the previous owner, or null if the chunk was not claimed. */
    public UUID unclaim(String dimension, int x, int z) {
        Map<Long, UUID> map = claims.get(dimension);
        if (map == null) {
            return null;
        }
        UUID previous = map.remove(ChunkPos.pack(x, z));
        if (previous != null) {
            counts.compute(previous, (k, v) -> v == null || v <= 1 ? null : v - 1);
            if (map.isEmpty()) {
                claims.remove(dimension);
            }
            record(dimension, ChunkPos.pack(x, z), ChangeSet.NIL);
        }
        return previous;
    }

    /** Removes every claim of an owner. Returns the removed chunks per dimension. */
    public Map<String, long[]> unclaimAll(UUID owner) {
        Map<String, long[]> removed = new LinkedHashMap<>();
        for (String dimension : new ArrayList<>(claims.keySet())) {
            Map<Long, UUID> map = claims.get(dimension);
            List<Long> keys = new ArrayList<>();
            for (Map.Entry<Long, UUID> e : map.entrySet()) {
                if (e.getValue().equals(owner)) {
                    keys.add(e.getKey());
                }
            }
            if (keys.isEmpty()) {
                continue;
            }
            long[] chunks = new long[keys.size()];
            for (int i = 0; i < chunks.length; i++) {
                chunks[i] = keys.get(i);
                map.remove(chunks[i]);
                record(dimension, chunks[i], ChangeSet.NIL);
            }
            Arrays.sort(chunks);
            removed.put(dimension, chunks);
            if (map.isEmpty()) {
                claims.remove(dimension);
            }
        }
        if (!removed.isEmpty()) {
            counts.remove(owner);
        }
        return removed;
    }

    public int count(UUID owner) {
        return counts.getOrDefault(owner, 0);
    }

    public int totalClaims() {
        int total = 0;
        for (int c : counts.values()) {
            total += c;
        }
        return total;
    }

    public Set<String> dimensions() {
        return new LinkedHashSet<>(claims.keySet());
    }

    public Set<UUID> ownersWithClaims() {
        return new LinkedHashSet<>(counts.keySet());
    }

    /** All claims of one dimension grouped by owner; chunks inside a group are sorted. */
    public List<ClaimGroup> groupsFor(String dimension) {
        Map<Long, UUID> map = claims.get(dimension);
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        Map<UUID, int[]> sizes = new LinkedHashMap<>();
        for (UUID id : map.values()) {
            sizes.computeIfAbsent(id, k -> new int[1])[0]++;
        }
        Map<UUID, long[]> arrays = new LinkedHashMap<>();
        Map<UUID, int[]> fill = new HashMap<>();
        for (Map.Entry<UUID, int[]> e : sizes.entrySet()) {
            arrays.put(e.getKey(), new long[e.getValue()[0]]);
            fill.put(e.getKey(), new int[1]);
        }
        for (Map.Entry<Long, UUID> e : map.entrySet()) {
            UUID id = e.getValue();
            arrays.get(id)[fill.get(id)[0]++] = e.getKey();
        }
        List<ClaimGroup> groups = new ArrayList<>();
        for (Map.Entry<UUID, long[]> e : arrays.entrySet()) {
            Arrays.sort(e.getValue());
            groups.add(new ClaimGroup(e.getKey(), e.getValue()));
        }
        return groups;
    }

    // ------------------------------------------------------------ owners

    public Owner owner(UUID id) {
        return owners.get(id);
    }

    /** Finds an owner by display name (case-insensitive), or null. */
    public UUID findOwnerIdByName(String name) {
        synchronized (owners) {
            for (Map.Entry<UUID, Owner> e : owners.entrySet()) {
                if (e.getValue().name.equalsIgnoreCase(name)) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    public Collection<UUID> allOwnerIds() {
        synchronized (owners) {
            return new ArrayList<>(owners.keySet());
        }
    }

    /** Display names of every owner except {@code except} (command suggestions). Safe from any thread. */
    public List<String> ownerNames(UUID except) {
        List<String> names = new ArrayList<>();
        synchronized (owners) {
            for (Map.Entry<UUID, Owner> e : owners.entrySet()) {
                if (!e.getKey().equals(except)) {
                    names.add(e.getValue().name);
                }
            }
        }
        return names;
    }

    /** Returns the owner record, creating one with a deterministic default color if missing. */
    public Owner ownerOrCreate(UUID id, String name) {
        Owner existing = owners.get(id);
        if (existing != null) {
            return existing;
        }
        Owner created = new Owner(name, defaultColor(id));
        owners.put(id, created);
        ownersDirty = true;
        return created;
    }

    /** Used when loading from disk: sets an owner record as-is. */
    public void putOwner(UUID id, Owner owner) {
        owners.put(id, owner);
        ownersDirty = true;
    }

    /** After loading: makes sure every claim owner has a display record. */
    public void ensureOwnersForClaims() {
        for (UUID id : counts.keySet()) {
            if (!owners.containsKey(id)) {
                owners.put(id, new Owner("Unknown", defaultColor(id)));
                ownersDirty = true;
            }
        }
    }

    // ------------------------------------------------------------ change journal

    private void record(String dimension, long packed, UUID owner) {
        journal.computeIfAbsent(dimension, k -> new HashMap<>()).put(packed, owner);
    }

    public boolean isDirty() {
        return ownersDirty || !journal.isEmpty();
    }

    /** Call after changing an {@link Owner} record in place. */
    public void markDirty() {
        ownersDirty = true;
    }

    /** Forgets all pending changes (used after loading). */
    public void clearDirty() {
        ownersDirty = false;
        journal.clear();
    }

    /**
     * Takes everything that changed since the last drain. A chunk changed several times appears once, with
     * its latest owner. Owner records are included (all of them) only if one changed.
     */
    public ChangeSet drainChanges() {
        List<ChangeSet.ClaimChange> list = new ArrayList<>();
        for (Map.Entry<String, Map<Long, UUID>> d : journal.entrySet()) {
            for (Map.Entry<Long, UUID> e : d.getValue().entrySet()) {
                list.add(new ChangeSet.ClaimChange(d.getKey(), e.getKey(), e.getValue()));
            }
        }
        ChangeSet result = new ChangeSet(list, ownersDirty ? ownerRows() : List.of());
        clearDirty();
        return result;
    }

    /**
     * Puts back changes that could not be written. Changes made since the drain win over the restored ones.
     */
    public void restoreChanges(ChangeSet failed) {
        for (ChangeSet.ClaimChange c : failed.claims()) {
            journal.computeIfAbsent(c.dimension(), k -> new HashMap<>()).putIfAbsent(c.packed(), c.owner());
        }
        if (!failed.owners().isEmpty()) {
            ownersDirty = true;
        }
    }

    /** Every claim and owner as a change set: what a fresh storage backend needs to hold the whole state. */
    public ChangeSet fullChangeSet() {
        List<ChangeSet.ClaimChange> list = new ArrayList<>();
        for (Map.Entry<String, Map<Long, UUID>> d : claims.entrySet()) {
            for (Map.Entry<Long, UUID> e : d.getValue().entrySet()) {
                list.add(new ChangeSet.ClaimChange(d.getKey(), e.getKey(), e.getValue()));
            }
        }
        return new ChangeSet(list, ownerRows());
    }

    /** Applies a change set (claims: last owner wins, NIL unclaims; owners are inserted or replaced). */
    public void apply(ChangeSet changes) {
        for (ChangeSet.ClaimChange c : changes.claims()) {
            int x = ChunkPos.x(c.packed());
            int z = ChunkPos.z(c.packed());
            unclaim(c.dimension(), x, z);
            if (!ChangeSet.NIL.equals(c.owner())) {
                claim(c.dimension(), x, z, c.owner());
            }
        }
        for (ChangeSet.OwnerRow o : changes.owners()) {
            Owner owner = new Owner(o.name(), o.color());
            owner.claimName = o.claimName();
            putOwner(o.id(), owner);
        }
    }

    private List<ChangeSet.OwnerRow> ownerRows() {
        List<ChangeSet.OwnerRow> rows = new ArrayList<>();
        synchronized (owners) {
            for (Map.Entry<UUID, Owner> e : owners.entrySet()) {
                Owner o = e.getValue();
                rows.add(new ChangeSet.OwnerRow(e.getKey(), o.name, o.color, o.claimName));
            }
        }
        return rows;
    }

    // ------------------------------------------------------------ colors

    public static int defaultColor(UUID id) {
        float hue = ((id.hashCode() & 0x7FFFFFFF) % 360) / 360f;
        return hsvToRgb(hue, 0.65f, 0.95f);
    }

    static int hsvToRgb(float h, float s, float v) {
        int i = (int) (h * 6);
        float f = h * 6 - i;
        float p = v * (1 - s);
        float q = v * (1 - f * s);
        float t = v * (1 - (1 - f) * s);
        float r, g, b;
        switch (i % 6) {
            case 0 -> { r = v; g = t; b = p; }
            case 1 -> { r = q; g = v; b = p; }
            case 2 -> { r = p; g = v; b = t; }
            case 3 -> { r = p; g = q; b = v; }
            case 4 -> { r = t; g = p; b = v; }
            default -> { r = v; g = p; b = q; }
        }
        return (Math.round(r * 255) << 16) | (Math.round(g * 255) << 8) | Math.round(b * 255);
    }
}
