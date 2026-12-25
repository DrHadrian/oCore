package de.drhadrian.oPACServerBridge.claims;

import de.drhadrian.oPACServerBridge.net.Protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Applies claim/unclaim requests to a {@link ClaimStore}. These claims are purely visual: no block
 * protection is involved, only ownership, per-player limits and sanity checks. Independent of Bukkit.
 */
public final class ClaimService {
    /** Chunk coordinates beyond this are rejected as garbage (30M blocks is about 1.9M chunks). */
    public static final int MAX_COORD = 2_000_000;

    public record Limits(int maxAreaChunks, int maxDistanceChunks) {
    }

    /** Who is asking, and where they stand (their dimension key and chunk). */
    public record Actor(UUID id, String name, boolean admin, int claimLimit,
                        String dimension, int chunkX, int chunkZ, int maxDistanceChunks) {
        /** {@code maxDistanceChunks} of -1 means "use the configured default"; 0 means no distance limit. */
        public Actor(UUID id, String name, boolean admin, int claimLimit, String dimension, int chunkX, int chunkZ) {
            this(id, name, admin, claimLimit, dimension, chunkX, chunkZ, -1);
        }
    }

    /** A set of chunks that changed owner. {@code owner == Protocol.NIL} means they were unclaimed. */
    public record Change(String dimension, UUID owner, long[] chunks) {
    }

    /**
     * Result of a request. {@code ownerIntroduced} is true when the actor just got their first claim,
     * so other clients must learn about their name and color before the claim delta arrives.
     */
    public record Outcome(int status, int changed, Note note, List<Change> changes, boolean ownerIntroduced,
                          List<Change> removedFrom) {
        /** @param removedFrom for unclaims: the removed chunks grouped by their previous owner (for the history) */
        public Outcome {
            changes = List.copyOf(changes);
            removedFrom = List.copyOf(removedFrom);
        }

        public Outcome(int status, int changed, Note note, List<Change> changes, boolean ownerIntroduced) {
            this(status, changed, note, changes, ownerIntroduced, List.of());
        }

        public static Outcome fail(int status, Note note) {
            return new Outcome(status, 0, note, List.of(), false);
        }
    }

    /**
     * Why a request was not (fully) carried out: a lang key suffix below {@code result.} plus plain-text arguments.
     * The server renders it in the player's language; this class stays free of any text.
     */
    public record Note(String key, List<String> args) {
        public static final Note NONE = null;

        public static Note of(String key, Object... args) {
            return new Note(key, java.util.Arrays.stream(args).map(String::valueOf).toList());
        }
    }

    private final ClaimStore store;
    private final Predicate<String> knownDimension;
    private volatile Limits limits;

    public ClaimService(ClaimStore store, Predicate<String> knownDimension, Limits limits) {
        this.store = store;
        this.knownDimension = knownDimension;
        this.limits = limits;
    }

    public void setLimits(Limits limits) {
        this.limits = limits;
    }

    public Outcome apply(Actor actor, Protocol.ClaimRequest req) {
        Limits lim = limits;
        if (!knownDimension.test(req.dimension())) {
            return Outcome.fail(Protocol.STATUS_UNKNOWN_DIMENSION, Note.of("unknown-dimension", req.dimension()));
        }
        if (Math.abs((long) req.left()) > MAX_COORD || Math.abs((long) req.right()) > MAX_COORD
                || Math.abs((long) req.top()) > MAX_COORD || Math.abs((long) req.bottom()) > MAX_COORD) {
            return Outcome.fail(Protocol.STATUS_INVALID, Note.of("out-of-range"));
        }
        long width = (long) req.right() - req.left() + 1;
        long height = (long) req.bottom() - req.top() + 1;
        if (width * height > lim.maxAreaChunks()) {
            return Outcome.fail(Protocol.STATUS_TOO_LARGE, Note.of("too-large", lim.maxAreaChunks()));
        }
        int maxDistance = actor.maxDistanceChunks() >= 0 ? actor.maxDistanceChunks() : lim.maxDistanceChunks();
        if (maxDistance > 0 && !actor.admin() && req.dimension().equals(actor.dimension())) {
            long dx = distanceToRange(actor.chunkX(), req.left(), req.right());
            long dz = distanceToRange(actor.chunkZ(), req.top(), req.bottom());
            if (Math.max(dx, dz) > maxDistance) {
                return Outcome.fail(Protocol.STATUS_TOO_FAR, Note.of("too-far", maxDistance));
            }
        }
        return req.action() == Protocol.ACTION_CLAIM ? claim(actor, req) : unclaim(actor, req);
    }

    private Outcome claim(Actor actor, Protocol.ClaimRequest req) {
        UUID me = actor.id();
        String dim = req.dimension();
        int countBefore = store.count(me);
        int count = countBefore;
        LongList claimed = new LongList();
        boolean limited = false;
        int alreadyOwned = 0;

        outer:
        for (long x = req.left(); x <= req.right(); x++) {
            for (long z = req.top(); z <= req.bottom(); z++) {
                UUID current = store.ownerAt(dim, (int) x, (int) z);
                if (current == null) {
                    if (count >= actor.claimLimit()) {
                        limited = true;
                        break outer;
                    }
                    store.ownerOrCreate(me, actor.name());
                    store.claim(dim, (int) x, (int) z, me);
                    claimed.add(ChunkPos.pack((int) x, (int) z));
                    count++;
                } else if (!current.equals(me)) {
                    alreadyOwned++;
                }
            }
        }

        int changed = claimed.size();
        int status;
        Note message = Note.NONE;
        if (changed > 0) {
            status = (limited || alreadyOwned > 0) ? Protocol.STATUS_PARTIAL : Protocol.STATUS_OK;
            if (limited) {
                message = Note.of("limit-reached", actor.claimLimit());
            } else if (alreadyOwned > 0) {
                message = Note.of("already-claimed-partial", alreadyOwned);
            }
        } else if (limited) {
            status = Protocol.STATUS_LIMIT_REACHED;
            message = Note.of("limit-reached", actor.claimLimit());
        } else if (alreadyOwned > 0) {
            status = Protocol.STATUS_ALREADY_CLAIMED;
            message = Note.of("already-claimed");
        } else {
            status = Protocol.STATUS_OK; // everything in the selection was already yours
        }

        List<Change> changes = changed == 0 ? List.of()
                : List.of(new Change(dim, me, sorted(claimed.toArray())));
        return new Outcome(status, changed, message, changes, changed > 0 && countBefore == 0);
    }

    private Outcome unclaim(Actor actor, Protocol.ClaimRequest req) {
        String dim = req.dimension();
        LongList removed = new LongList();
        Map<UUID, LongList> byOwner = new java.util.LinkedHashMap<>();
        int notOwner = 0;

        for (long x = req.left(); x <= req.right(); x++) {
            for (long z = req.top(); z <= req.bottom(); z++) {
                UUID current = store.ownerAt(dim, (int) x, (int) z);
                if (current == null) {
                    continue;
                }
                if (current.equals(actor.id()) || actor.admin()) {
                    store.unclaim(dim, (int) x, (int) z);
                    long packed = ChunkPos.pack((int) x, (int) z);
                    removed.add(packed);
                    byOwner.computeIfAbsent(current, k -> new LongList()).add(packed);
                } else {
                    notOwner++;
                }
            }
        }

        int changed = removed.size();
        int status;
        Note message = Note.NONE;
        if (changed > 0) {
            status = notOwner > 0 ? Protocol.STATUS_PARTIAL : Protocol.STATUS_OK;
            if (notOwner > 0) {
                message = Note.of("not-owner-partial", notOwner);
            }
        } else if (notOwner > 0) {
            status = Protocol.STATUS_NOT_OWNER;
            message = Note.of("not-owner");
        } else {
            status = Protocol.STATUS_OK; // nothing was claimed there
        }

        List<Change> changes = changed == 0 ? List.of()
                : List.of(new Change(dim, Protocol.NIL, sorted(removed.toArray())));
        List<Change> removedFrom = new ArrayList<>();
        byOwner.forEach((owner, chunks) -> removedFrom.add(new Change(dim, owner, chunks.toArray())));
        return new Outcome(status, changed, message, changes, false, removedFrom);
    }

    /** Removes all claims of a player; returns the resulting "unclaimed" changes for broadcasting. */
    public List<Change> unclaimAll(UUID owner) {
        List<Change> changes = new ArrayList<>();
        for (Map.Entry<String, long[]> e : store.unclaimAll(owner).entrySet()) {
            changes.add(new Change(e.getKey(), Protocol.NIL, e.getValue()));
        }
        return changes;
    }

    private static long distanceToRange(int p, int lo, int hi) {
        if (p < lo) {
            return (long) lo - p;
        }
        if (p > hi) {
            return (long) p - hi;
        }
        return 0;
    }

    private static long[] sorted(long[] a) {
        Arrays.sort(a);
        return a;
    }

    /** Tiny growable long list (avoids boxing for large selections). */
    private static final class LongList {
        private long[] data = new long[16];
        private int size;

        void add(long v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, size * 2);
            }
            data[size++] = v;
        }

        int size() {
            return size;
        }

        long[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }
}
