package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.StatRepository;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * The leaderboards: one per stat with a board ({@link StatCatalog#boards()}) and period. A board is
 * computed when someone asks for it and then kept for {@code leaderboards.refresh-minutes}, so boards
 * nobody looks at cost nothing.
 *
 * <p>Computing reads every player's value of the stat (and, for "fewer is better" boards, their
 * active playtime in the same period) on the storage thread, after everything counted so far was
 * queued for writing. Ranking happens on the global thread, where bans and online players'
 * permissions can be checked. Left out: banned players, players with {@code ostats.exclude} (live
 * for online players, as last seen for offline ones), players staff excluded, and players who left
 * the leaderboards in their privacy settings. Equal values share a rank (1, 2, 2, 4), sorted by name.
 */
public final class Leaderboards {

    /** How many places a board shows. */
    public static final int SIZE = 100;

    /** What the server knows that the storage doesn't; asked on the global thread. */
    public interface Server {
        /** Every banned player. */
        Set<UUID> banned();

        /** The online players who have {@code ostats.exclude} right now. */
        Set<UUID> excludedOnline();
    }

    /** One board: a stat in a period. */
    public record Key(String stat, Period period) {
    }

    /** A ranked player. */
    public record Entry(UUID id, String name, long value, int rank) {
    }

    /**
     * Where a player stands on a board, also when they aren't shown on it (left the leaderboards,
     * excluded) or not ranked at all.
     *
     * @param rank          null when not ranked: nothing counted yet, or (fewer is better) not enough playtime
     * @param value         their value
     * @param needsPlaytime not ranked because they don't have the active playtime a "fewer is better" board needs
     */
    public record Standing(@Nullable Integer rank, long value, boolean needsPlaytime) {
    }

    /** A computed board. */
    public static final class Board {
        private final Key key;
        private final boolean fewestFirst;
        private final long minPlaytime;
        private final List<Entry> ranked;
        private final Map<UUID, Entry> byId = new HashMap<>();
        private final Map<UUID, Long> values;
        private final Map<UUID, Long> playtime;
        private final long computedAt;

        Board(final Key key, final boolean fewestFirst, final long minPlaytime, final List<Entry> ranked, final Map<UUID, Long> values,
              final Map<UUID, Long> playtime, final long computedAt) {
            this.key = key;
            this.fewestFirst = fewestFirst;
            this.minPlaytime = minPlaytime;
            this.ranked = List.copyOf(ranked);
            this.values = Map.copyOf(values);
            this.playtime = Map.copyOf(playtime);
            this.computedAt = computedAt;
            for (final Entry entry : this.ranked) {
                this.byId.put(entry.id(), entry);
            }
        }

        public Key key() {
            return this.key;
        }

        /** True for "fewer is better" boards (deaths, damage taken): the fewest come first. */
        public boolean fewestFirst() {
            return this.fewestFirst;
        }

        /** Active playtime (ms, same period) needed to be ranked on a "fewer is better" board. */
        public long minPlaytime() {
            return this.minPlaytime;
        }

        public long computedAt() {
            return this.computedAt;
        }

        /** The places shown: at most {@link #SIZE}. */
        public List<Entry> top() {
            return this.ranked.subList(0, Math.min(SIZE, this.ranked.size()));
        }

        /** Whether the player is on the board (not left out by privacy, an exclusion or a ban). */
        public boolean shown(final UUID player) {
            return this.byId.containsKey(player);
        }

        /** Every player ranked (more than the top for big servers). */
        public int rankedCount() {
            return this.ranked.size();
        }

        /** Where a player stands, also when they aren't shown (then: the rank they would have among the others). */
        public Standing standing(final UUID player) {
            final Entry entry = this.byId.get(player);
            if (entry != null) {
                return new Standing(entry.rank(), entry.value(), false);
            }
            final long value = this.values.getOrDefault(player, 0L);
            if (this.fewestFirst) {
                if (this.playtime.getOrDefault(player, 0L) < this.minPlaytime) {
                    return new Standing(null, value, true);
                }
            } else if (value <= 0) {
                return new Standing(null, 0, false);
            }
            int better = 0;
            for (final Entry other : this.ranked) {
                if (this.fewestFirst ? other.value() < value : other.value() > value) {
                    better++;
                } else {
                    break; // sorted: nobody after this one is better
                }
            }
            return new Standing(better + 1, value, false);
        }
    }

    private final TrackingService tracking;
    private final Server server;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Map<Key, Board> cache = new HashMap<>();
    private final Map<Key, CompletableFuture<Board>> loading = new HashMap<>();
    /** Raised by {@link #invalidate}, so boards computed from older data aren't cached. */
    private int generation;
    /** The last computed board of each key, for readers on any thread (placeholders); kept over invalidations until replaced. */
    private volatile Map<Key, Board> published = Map.of();
    /** When the boards were last invalidated: a published board computed before is due again. */
    private volatile long invalidatedAt;
    /** Keys a refresh was asked for from {@link #peek} and not finished yet. */
    private final Set<Key> requested = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public Leaderboards(final TrackingService tracking, final Server server, final Executor mainThread, final LongSupplier clock) {
        this.tracking = tracking;
        this.server = server;
        this.mainThread = mainThread;
        this.clock = clock;
    }

    /** Whether the board exists: the stat has one, its switch is on, and it has history for the period. */
    public boolean available(final Key key) {
        final StatCatalog.Definition definition = StatCatalog.get(key.stat());
        return definition != null && StatCatalog.hasBoard(key.stat()) && this.tracking.config().enabled(definition.setting())
            && (key.period() == Period.ALL_TIME || definition.daily());
    }

    /** The stats with a board right now, in display order. */
    public List<StatCatalog.Definition> stats() {
        final List<StatCatalog.Definition> out = new ArrayList<>();
        for (final StatCatalog.Definition definition : StatCatalog.boards()) {
            if (this.available(new Key(definition.key(), Period.ALL_TIME))) {
                out.add(definition);
            }
        }
        return out;
    }

    /** Whether the stat is a shop stat (its board leaves out who hides their shop stats). */
    public static boolean shopBoard(final String stat) {
        final StatCatalog.Definition definition = StatCatalog.get(stat);
        return definition != null && definition.category() == StatCategory.SHOPS;
    }

    /** Whether the board ranks the fewest first ("fewer is better", see {@link StatCatalog#better}). */
    public static boolean fewestFirst(final String stat) {
        return StatCatalog.better(stat) == StatCatalog.Better.LESS;
    }

    /** Forgets every computed board (privacy or exclusion changed, config reloaded, storage changed). */
    public void invalidate() {
        this.generation++;
        this.cache.clear();
        this.loading.clear();
        this.invalidatedAt = this.clock.getAsLong();
    }

    /**
     * The last computed board, from any thread, without waiting (placeholders): it may be up to
     * {@code leaderboards.refresh-minutes} old. When it is due (or there is none yet), a fresh one
     * is computed on the global thread for the next call. Null while there is none or the board doesn't exist.
     */
    public @Nullable Board peek(final Key key) {
        if (!this.available(key)) {
            return null;
        }
        final Board board = this.published.get(key);
        final long now = this.clock.getAsLong();
        final boolean due = board == null || now - board.computedAt() >= this.tracking.config().boardMinutes() * 60_000L
            || board.computedAt() < this.invalidatedAt;
        if (due && this.requested.add(key)) {
            this.mainThread.execute(() -> {
                try {
                    this.board(key).whenComplete((done, error) -> this.requested.remove(key));
                } catch (final RuntimeException e) {
                    this.requested.remove(key);
                }
            });
        }
        return board;
    }

    /** Boards in the cache (for the status line). */
    public int cached() {
        return this.cache.size();
    }

    /** The board, from the cache when it is fresh enough, otherwise computed. Global thread only; completes on the global thread. */
    public CompletableFuture<Board> board(final Key key) {
        if (!this.available(key)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("no leaderboard for " + key));
        }
        final long now = this.clock.getAsLong();
        final Board cached = this.cache.get(key);
        if (cached != null && now - cached.computedAt() < this.tracking.config().boardMinutes() * 60_000L) {
            return CompletableFuture.completedFuture(cached);
        }
        final CompletableFuture<Board> running = this.loading.get(key);
        if (running != null) {
            return running;
        }
        final StorageManager storage = this.tracking.storage();
        if (storage.locked()) {
            return CompletableFuture.failedFuture(new StorageException(storage.lockReason()));
        }
        this.tracking.flushAll(); // what was counted so far is read too (the reads queue after these writes)
        final CompletableFuture<Board> result = new CompletableFuture<>();
        this.loading.put(key, result);
        final int gen = this.generation;
        final boolean fewest = fewestFirst(key.stat());
        final int today = this.tracking.days().dayOf(now);
        final StatRepository stats = storage.stats();
        final CompletableFuture<Map<UUID, Long>> values = this.read(stats, key.stat(), key.period(), today);
        final CompletableFuture<Map<UUID, Long>> playtime = fewest ? this.read(stats, StatKeys.PLAYTIME_ACTIVE, key.period(), today)
            : CompletableFuture.completedFuture(Map.of());
        final CompletableFuture<List<PlayerRecord>> players = key.stat().equals(StatKeys.STREAK) ? storage.players().findAll()
            : CompletableFuture.completedFuture(List.of());
        final CompletableFuture<Map<UUID, String>> hidden = storage.playerSettings().valuesOf(Privacy.HIDE_TOPS.setting());
        // Shop boards also leave out who hides their shop stats.
        final CompletableFuture<Map<UUID, String>> shopsHidden = shopBoard(key.stat())
            ? storage.playerSettings().valuesOf(Privacy.HIDE_SHOPS.setting()) : CompletableFuture.completedFuture(Map.of());
        final CompletableFuture<Map<UUID, String>> byPermission = storage.playerSettings().valuesOf(TrackingService.EXCLUDE_PERMISSION);
        final CompletableFuture<Map<UUID, String>> byStaff = storage.playerSettings().valuesOf(TrackingService.EXCLUDE_STAFF);
        CompletableFuture.allOf(values, playtime, players, hidden, shopsHidden, byPermission, byStaff).whenComplete((v, error) -> this.mainThread.execute(() -> {
            if (gen == this.generation) {
                this.loading.remove(key);
            }
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            try {
                final Board board = this.rank(key, fewest, today, now, values.join(), playtime.join(), players.join(), hidden.join(),
                    shopsHidden.join(), byPermission.join(), byStaff.join());
                if (gen == this.generation) {
                    this.cache.put(key, board);
                }
                final Map<Key, Board> next = new HashMap<>(this.published);
                next.put(key, board);
                this.published = Map.copyOf(next);
                result.complete(board);
            } catch (final RuntimeException e) {
                result.completeExceptionally(e);
            }
        }));
        return result;
    }

    private CompletableFuture<Map<UUID, Long>> read(final StatRepository stats, final String stat, final Period period, final int today) {
        return period == Period.ALL_TIME ? stats.valuesOf(stat) : stats.sumsOf(stat, period.firstDay(today));
    }

    private Board rank(final Key key, final boolean fewest, final int today, final long now, final Map<UUID, Long> stored,
                       final Map<UUID, Long> playtime, final List<PlayerRecord> players, final Map<UUID, String> hidden,
                       final Map<UUID, String> shopsHidden, final Map<UUID, String> byPermission, final Map<UUID, String> byStaff) {
        final PluginConfig config = this.tracking.config();
        final Map<UUID, Long> values = new HashMap<>(stored);
        // The stored streak only ends when the player comes back: a streak whose last day is past is 0 now.
        for (final PlayerRecord record : players) {
            if (record.lastDay() < today - 1) {
                values.remove(record.id());
            }
        }
        final long minPlaytime = fewest ? config.fewestMinMillis(key.period()) : 0;
        final List<UUID> candidates = new ArrayList<>();
        if (fewest) {
            playtime.forEach((id, time) -> {
                if (time >= minPlaytime) {
                    candidates.add(id);
                }
            });
        } else {
            values.forEach((id, value) -> {
                if (value > 0) {
                    candidates.add(id);
                }
            });
        }
        final Set<UUID> banned = this.server.banned();
        final Set<UUID> excludedOnline = this.server.excludedOnline();
        final Privacy.Rule hideRule = config.rule(Privacy.HIDE_TOPS);
        final Privacy.Rule shopsRule = config.rule(Privacy.HIDE_SHOPS);
        final boolean shopBoard = shopBoard(key.stat());
        final List<Entry> shown = new ArrayList<>();
        for (final UUID id : candidates) {
            final boolean excludedByPermission = this.tracking.isOnline(id) ? excludedOnline.contains(id)
                : Boolean.parseBoolean(byPermission.get(id));
            if (banned.contains(id) || excludedByPermission || Boolean.parseBoolean(byStaff.get(id))
                || Privacy.HIDE_TOPS.on(hideRule, hidden.get(id)) || shopBoard && Privacy.HIDE_SHOPS.on(shopsRule, shopsHidden.get(id))) {
                continue;
            }
            final String name = this.tracking.known().name(id).orElse(null);
            if (name == null) {
                continue; // no player record (data without a player): nothing to show
            }
            shown.add(new Entry(id, name, values.getOrDefault(id, 0L), 0));
        }
        final Comparator<Entry> byValue = fewest ? Comparator.comparingLong(Entry::value) : Comparator.comparingLong(Entry::value).reversed();
        shown.sort(byValue.thenComparing(e -> e.name().toLowerCase(Locale.ROOT)).thenComparing(Entry::id));
        final List<Entry> ranked = new ArrayList<>(shown.size());
        for (int i = 0; i < shown.size(); i++) {
            final Entry e = shown.get(i);
            final int rank = i > 0 && ranked.get(i - 1).value() == e.value() ? ranked.get(i - 1).rank() : i + 1;
            ranked.add(new Entry(e.id(), e.name(), e.value(), rank));
        }
        return new Board(key, fewest, minPlaytime, Collections.unmodifiableList(ranked), values, playtime, now);
    }
}
