package de.drhadrian.oStats.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.PlayerSettings;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.RecordType;
import de.drhadrian.oStats.storage.StatRecord;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Sends the website what changed. The Minecraft server publishes, the website serves: visitors never
 * cause any work here.
 *
 * <ul>
 *   <li>The storage tells it which players changed ({@link StorageManager.Watcher}); every
 *       {@code website.publish-minutes} (or right after a settings change from the website) their
 *       documents are built and the ones that really changed are sent, together with the
 *       leaderboards, the catalog and the community goals when those changed.</li>
 *   <li>A <b>full sync</b> sends everything (unchanged documents only by name): on the first round,
 *       once a day (week and month roll over, streaks end), after a reload, another storage, or when
 *       the website lost its data. Afterwards the website drops whatever wasn't part of it.</li>
 *   <li>Reading runs on the storage thread, building and sending off every game thread; the state
 *       here belongs to the global thread. One round at a time; failures are retried with a growing
 *       pause and logged without flooding the console.</li>
 * </ul>
 */
public final class WebPublisher implements StorageManager.Watcher {

    public static final int PROTOCOL = 1;
    /** Players read per round; the rest follow in the next rounds. */
    static final int MAX_PLAYERS = 500;
    /**
     * Bytes of documents per request; one larger document gets a request of its own. Below the
     * website's default body limit (512 kB).
     */
    static final int MAX_REQUEST = 400_000;
    private static final long FIRST_RETRY = 15_000;
    private static final long LOG_EVERY = 15 * 60_000;
    /** Shortest pause between two rounds asked for with {@link #soon()}. */
    private static final long SOON_GAP = 2_000;

    /** The website wants a full sync (its data doesn't match). {@code forget}: it lost documents, send everything in full. */
    static final class ResyncException extends RuntimeException {
        final boolean forget;

        ResyncException(final boolean forget) {
            super(forget ? "the website is missing documents" : "the website wants everything again");
            this.forget = forget;
        }
    }

    /** What the status shows. */
    public record Status(long lastSuccess, String lastError, int documents, boolean running) {
    }

    /** One player as read from the storage ({@code record} null: not stored, e.g. removed). */
    record PlayerData(UUID id, @Nullable PlayerRecord record, Map<String, Long> totals, Map<String, Long> week,
                              Map<String, Long> month, Map<String, Long> reached, Map<String, String> settings) {
    }

    /** Everything one round read (global thread values and storage results); {@code asked}: the players of an update. */
    record Snapshot(boolean full, PluginConfig config, int today, long now, List<Milestone> personal, List<Milestone> goals,
                            Map<String, Long> goalProgress, Map<String, Long> goalsReached, Map<String, Map<Period, Leaderboards.Board>> boards,
                            Map<UUID, String> hideWebsite, List<PlayerData> players, Set<UUID> asked) {
    }

    /** What a round sends and what is published afterwards. */
    record Plan(List<byte[]> requests, Map<String, String> next) {
    }

    private final TrackingService tracking;
    private final Leaderboards boards;
    private final MilestoneService milestones;
    private final Executor mainThread;
    private final Executor io;
    private final LongSupplier clock;
    private final Logger logger;
    private final String pluginVersion;
    private final Set<UUID> touched = ConcurrentHashMap.newKeySet();
    private volatile boolean everything = true;
    private volatile @Nullable Transport transport;
    private volatile int publishMinutes = WebsiteConfig.DEFAULT_PUBLISH_MINUTES;

    // ---- global thread
    /** What the website has: document key to hash. */
    private Map<String, String> published = new HashMap<>();
    private @Nullable String sync;
    private int fullDay = Integer.MIN_VALUE;
    private volatile boolean running;
    private volatile int documents;
    private boolean soon;
    private long nextRound;
    private long lastRound;
    private int generation;
    private int failures;
    private volatile long lastSuccess;
    private volatile String lastError = "";
    private long lastLogged;
    private String lastLoggedError = "";

    public WebPublisher(final TrackingService tracking, final Leaderboards boards, final MilestoneService milestones, final Executor mainThread,
                        final Executor io, final LongSupplier clock, final Logger logger, final String pluginVersion) {
        this.tracking = tracking;
        this.boards = boards;
        this.milestones = milestones;
        this.mainThread = mainThread;
        this.io = io;
        this.clock = clock;
        this.logger = logger;
        this.pluginVersion = pluginVersion;
    }

    // ================================================================== watcher (any thread)

    @Override
    public void player(final UUID player) {
        this.touched.add(player);
    }

    @Override
    public void everything() {
        this.everything = true;
    }

    // ================================================================== control (global thread)

    /**
     * Starts talking to a website (null: stop). A different website starts over: nothing is known
     * to be published there yet.
     */
    public void connect(final @Nullable Transport newTransport, final int minutes) {
        final Transport old = this.transport;
        if (old != null && old != newTransport) {
            old.close();
        }
        this.transport = newTransport;
        this.publishMinutes = minutes;
        this.generation++;
        this.running = false;
        this.published = new HashMap<>();
        this.sync = null;
        this.everything = true;
        this.failures = 0;
        this.lastError = "";
        this.lastLoggedError = "";
        this.documents = 0;
        this.nextRound = 0;
    }

    /** How often rounds run (minutes); the next one keeps its time. */
    public void interval(final int minutes) {
        this.publishMinutes = minutes;
    }

    /** A round as soon as possible (a settings change or a link should show on the website quickly). */
    public void soon() {
        this.soon = true;
    }

    /** Players waiting to be sent. */
    public int waiting() {
        return this.touched.size();
    }

    public Status status() {
        return new Status(this.lastSuccess, this.lastError, this.documents, this.running);
    }

    /** Called every second: starts a round when one is due. */
    public void tick() {
        if (this.transport == null || this.running) {
            return;
        }
        final long now = this.clock.getAsLong();
        final boolean early = this.soon && now - this.lastRound >= SOON_GAP && this.failures == 0;
        if (now >= this.nextRound || early) {
            this.round(now);
        }
    }

    // ================================================================== a round

    private void round(final long now) {
        final Transport via = this.transport;
        final StorageManager storage = this.tracking.storage();
        this.soon = false;
        this.lastRound = now;
        if (via == null) {
            return;
        }
        if (storage.locked()) {
            this.nextRound = now + FIRST_RETRY;
            return;
        }
        final int today = this.tracking.days().dayOf(now);
        final boolean full = this.everything || this.sync == null || today != this.fullDay;
        final Set<UUID> asked = new LinkedHashSet<>();
        if (full) {
            this.everything = false;
            this.touched.clear(); // a write queued after this is read again in the next round
        } else {
            final Iterator<UUID> it = this.touched.iterator();
            while (it.hasNext() && asked.size() < MAX_PLAYERS) {
                asked.add(it.next());
                it.remove();
            }
        }
        this.running = true;
        this.nextRound = now + this.publishMinutes * 60_000L;
        final int gen = this.generation;
        final Map<String, String> before = Map.copyOf(this.published);
        final String newSync = full ? Signer.nonce() : this.sync;
        final CompletableFuture<Snapshot> read;
        try {
            read = this.read(storage, full, asked, today, now);
        } catch (final RuntimeException e) {
            this.finished(gen, full, asked, today, null, null, e);
            return;
        }
        read.thenApplyAsync(snapshot -> plan(snapshot, before, newSync, this.pluginVersion), this.io)
            .thenCompose(plan -> send(via, plan.requests(), 0).thenApply(v -> plan))
            .whenComplete((plan, error) -> this.mainThread.execute(() -> this.finished(gen, full, asked, today, newSync, plan, error)));
    }

    private void finished(final int gen, final boolean full, final Set<UUID> asked, final int today, final @Nullable String newSync,
                          final @Nullable Plan plan, final @Nullable Throwable error) {
        if (gen != this.generation) {
            return; // connected to another website in the meantime
        }
        this.running = false;
        final long now = this.clock.getAsLong();
        if (error == null && plan != null) {
            this.published = new HashMap<>(plan.next());
            this.documents = this.published.size();
            if (full) {
                this.sync = newSync;
                this.fullDay = today;
            }
            this.lastSuccess = now;
            if (!this.lastLoggedError.isEmpty()) {
                this.logger.info("The website can be reached again; everything is up to date.");
            }
            this.failures = 0;
            this.lastError = "";
            this.lastLoggedError = "";
            if (!this.touched.isEmpty() && asked.size() >= MAX_PLAYERS) {
                this.soon = true; // more players are waiting
            }
            return;
        }
        this.touched.addAll(asked);
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof final ResyncException resync) {
            this.sync = null;
            if (resync.forget) {
                this.published = new HashMap<>();
            }
        }
        if (full) {
            this.everything = true;
        }
        this.failures++;
        final long pause = Math.min(this.publishMinutes * 60_000L, FIRST_RETRY << Math.min(this.failures - 1, 10));
        this.nextRound = now + pause;
        final String reason = cause instanceof StorageException ? "reading the stats failed: " + StorageException.reason(cause)
            : WebsiteException.reason(cause == null ? new IllegalStateException("unknown error") : cause);
        this.lastError = reason;
        if (cause instanceof ResyncException && this.failures == 1) {
            return; // normal after the website was reset: the next round sends everything
        }
        if (!reason.equals(this.lastLoggedError) || now - this.lastLogged >= LOG_EVERY) {
            this.lastLoggedError = reason;
            this.lastLogged = now;
            if (cause instanceof WebsiteException || cause instanceof ResyncException) {
                this.logger.warn("Could not update the website: " + reason + ". Trying again in " + pause / 1000 + " seconds.");
            } else {
                this.logger.error("Could not update the website: " + reason + ". Trying again in " + pause / 1000 + " seconds.", cause);
            }
        }
    }

    // ================================================================== reading (global thread, results from the storage)

    private CompletableFuture<Snapshot> read(final StorageManager storage, final boolean full, final Set<UUID> asked, final int today,
                                             final long now) {
        final PluginConfig config = this.tracking.config();
        final List<Milestone> personal = this.milestones.active();
        final List<Milestone> goals = this.milestones.activeGoals();
        final Map<String, Long> goalProgress = this.milestones.goalProgress();
        final Map<String, Long> goalsReached = this.milestones.goalsReached();

        final Map<String, Map<Period, CompletableFuture<Leaderboards.Board>>> boardFutures = new LinkedHashMap<>();
        for (final StatCatalog.Definition definition : this.boards.stats()) {
            final Map<Period, CompletableFuture<Leaderboards.Board>> periods = new LinkedHashMap<>();
            for (final Period period : Period.values()) {
                final Leaderboards.Key key = new Leaderboards.Key(definition.key(), period);
                if (this.boards.available(key)) {
                    periods.put(period, this.boards.board(key));
                }
            }
            boardFutures.put(definition.key(), periods);
        }
        final List<CompletableFuture<?>> all = new ArrayList<>();
        boardFutures.values().forEach(periods -> all.addAll(periods.values()));

        final CompletableFuture<Map<UUID, String>> hideWebsite = storage.playerSettings().valuesOf(Privacy.HIDE_WEBSITE.setting());
        all.add(hideWebsite);
        final CompletableFuture<List<PlayerData>> players = full ? this.readAll(storage, config, today) : this.readSome(storage, asked, today);
        all.add(players);

        return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApply(v -> {
            final Map<String, Map<Period, Leaderboards.Board>> boardValues = new LinkedHashMap<>();
            boardFutures.forEach((stat, periods) -> {
                final Map<Period, Leaderboards.Board> values = new LinkedHashMap<>();
                periods.forEach((period, board) -> values.put(period, board.join()));
                boardValues.put(stat, values);
            });
            return new Snapshot(full, config, today, now, personal, goals, goalProgress, goalsReached, boardValues, hideWebsite.join(),
                players.join(), Set.copyOf(asked));
        });
    }

    /** The settings read for every player in a full sync. */
    private static List<String> settingNames() {
        final List<String> out = new ArrayList<>();
        out.add(TrackingService.DISTANCE_UNIT);
        for (final Privacy privacy : Privacy.values()) {
            out.add(privacy.setting());
        }
        out.add(PlayerSettings.WEB_LINKED);
        return out;
    }

    private CompletableFuture<List<PlayerData>> readAll(final StorageManager storage, final PluginConfig config, final int today) {
        final CompletableFuture<List<PlayerRecord>> records = storage.players().findAll();
        final CompletableFuture<List<StatRecord>> stats = storage.backend().read(RecordType.STATS, 0, Integer.MAX_VALUE);
        final CompletableFuture<List<MilestoneRecord>> reached = storage.backend().read(RecordType.MILESTONES, 0, Integer.MAX_VALUE);
        final Map<String, CompletableFuture<Map<UUID, String>>> settings = new LinkedHashMap<>();
        for (final String name : settingNames()) {
            settings.put(name, storage.playerSettings().valuesOf(name));
        }
        final Map<String, CompletableFuture<Map<UUID, Long>>> week = new LinkedHashMap<>();
        final Map<String, CompletableFuture<Map<UUID, Long>>> month = new LinkedHashMap<>();
        for (final StatCatalog.Definition definition : StatCatalog.all()) {
            if (definition.daily() && config.enabled(definition.setting())) {
                week.put(definition.key(), storage.stats().sumsOf(definition.key(), Period.WEEK.firstDay(today)));
                month.put(definition.key(), storage.stats().sumsOf(definition.key(), Period.MONTH.firstDay(today)));
            }
        }
        final List<CompletableFuture<?>> all = new ArrayList<>(List.of(records, stats, reached));
        all.addAll(settings.values());
        all.addAll(week.values());
        all.addAll(month.values());
        return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApplyAsync(v -> {
            final Map<UUID, Map<String, Long>> totals = new HashMap<>();
            for (final StatRecord record : stats.join()) {
                totals.computeIfAbsent(record.player(), k -> new HashMap<>()).put(record.stat(), record.value());
            }
            final Map<UUID, Map<String, Long>> milestones = new HashMap<>();
            for (final MilestoneRecord record : reached.join()) {
                milestones.computeIfAbsent(record.player(), k -> new HashMap<>()).put(record.milestone(), record.reached());
            }
            final Map<UUID, Map<String, String>> stored = new HashMap<>();
            settings.forEach((name, values) -> values.join().forEach((id, value) -> stored.computeIfAbsent(id, k -> new HashMap<>()).put(name, value)));
            final List<PlayerData> out = new ArrayList<>();
            for (final PlayerRecord record : records.join()) {
                final Map<String, Long> weekValues = new HashMap<>();
                final Map<String, Long> monthValues = new HashMap<>();
                week.forEach((stat, values) -> weekValues.put(stat, values.join().getOrDefault(record.id(), 0L)));
                month.forEach((stat, values) -> monthValues.put(stat, values.join().getOrDefault(record.id(), 0L)));
                out.add(new PlayerData(record.id(), record, totals.getOrDefault(record.id(), Map.of()), weekValues, monthValues,
                    milestones.getOrDefault(record.id(), Map.of()), stored.getOrDefault(record.id(), Map.of())));
            }
            return out;
        }, this.io);
    }

    private CompletableFuture<List<PlayerData>> readSome(final StorageManager storage, final Set<UUID> ids, final int today) {
        final List<CompletableFuture<PlayerData>> each = new ArrayList<>();
        for (final UUID id : ids) {
            final CompletableFuture<Optional<PlayerRecord>> record = storage.players().find(id);
            final CompletableFuture<Map<String, Long>> totals = storage.stats().totals(id);
            final CompletableFuture<Map<String, Long>> week = storage.stats().sumsSince(id, Period.WEEK.firstDay(today));
            final CompletableFuture<Map<String, Long>> month = storage.stats().sumsSince(id, Period.MONTH.firstDay(today));
            final CompletableFuture<List<MilestoneRecord>> reached = storage.milestones().of(id);
            final CompletableFuture<Map<String, String>> settings = storage.playerSettings().of(id);
            each.add(CompletableFuture.allOf(record, totals, week, month, reached, settings).thenApply(v -> {
                final Map<String, Long> milestones = new HashMap<>();
                reached.join().forEach(r -> milestones.put(r.milestone(), r.reached()));
                return new PlayerData(id, record.join().orElse(null), totals.join(), week.join(), month.join(), milestones, settings.join());
            }));
        }
        return CompletableFuture.allOf(each.toArray(CompletableFuture[]::new)).thenApply(v -> each.stream().map(CompletableFuture::join).toList());
    }

    // ================================================================== building (off the game threads)

    /** The documents of a round and the requests that bring the website up to date. */
    static Plan plan(final Snapshot snapshot, final Map<String, String> before, final String sync, final String pluginVersion) {
        final PluginConfig config = snapshot.config();
        final List<Documents.Doc> docs = new ArrayList<>();
        docs.add(Documents.catalog(config, snapshot.now(), snapshot.personal(), snapshot.goals()));
        docs.add(Documents.community(snapshot.now(), snapshot.goals(), snapshot.goalProgress(), snapshot.goalsReached()));
        // Off the website: also everyone on a board whose player record wasn't read in this round.
        final Predicate<UUID> offWebsite = id -> Privacy.HIDE_WEBSITE.on(config.rule(Privacy.HIDE_WEBSITE), snapshot.hideWebsite().get(id));
        snapshot.boards().forEach((stat, periods) -> docs.add(Documents.board(stat, periods, offWebsite, snapshot.now())));
        for (final PlayerData player : snapshot.players()) {
            final PlayerRecord record = player.record();
            if (record == null) {
                continue;
            }
            if (Documents.shown(config, player.settings())) {
                final boolean shops = !config.privacy(Privacy.HIDE_SHOPS, player.settings());
                docs.add(Documents.player(record, player.totals(), player.week(), player.month(), player.reached(), config, snapshot.today(),
                    shops, snapshot.personal()));
            }
            if (PlayerSettings.linked(player.settings())) {
                docs.add(Documents.account(record, player.settings(), config));
            }
        }
        return snapshot.full() ? fullPlan(docs, before, sync, pluginVersion) : updatePlan(docs, before, snapshot, sync, pluginVersion);
    }

    private static Plan fullPlan(final List<Documents.Doc> docs, final Map<String, String> before, final String sync, final String pluginVersion) {
        final Map<String, String> next = new LinkedHashMap<>();
        final List<Documents.Doc> puts = new ArrayList<>();
        final List<String> keeps = new ArrayList<>();
        for (final Documents.Doc doc : docs) {
            next.put(doc.key(), doc.hash());
            if (doc.hash().equals(before.get(doc.key()))) {
                keeps.add(doc.key());
            } else {
                puts.add(doc);
            }
        }
        final List<byte[]> requests = Requests.build(sync, true, pluginVersion, puts, keeps, List.of());
        return new Plan(requests, next);
    }

    private static Plan updatePlan(final List<Documents.Doc> docs, final Map<String, String> before, final Snapshot snapshot, final String sync,
                                   final String pluginVersion) {
        final Map<String, String> next = new HashMap<>(before);
        final List<Documents.Doc> puts = new ArrayList<>();
        final List<String> removes = new ArrayList<>();
        final Set<String> present = new HashSet<>();
        for (final Documents.Doc doc : docs) {
            present.add(doc.key());
            if (!doc.hash().equals(before.get(doc.key()))) {
                puts.add(doc);
                next.put(doc.key(), doc.hash());
            }
        }
        // Gone: boards switched off, players now hidden, removed or unlinked.
        for (final String key : before.keySet()) {
            final boolean board = key.startsWith(Documents.BOARD + ":");
            final boolean asked = (key.startsWith(Documents.PLAYER + ":") || key.startsWith(Documents.ACCOUNT + ":"))
                && snapshot.asked().contains(UUID.fromString(key.substring(key.indexOf(':') + 1)));
            if ((board || asked) && !present.contains(key)) {
                removes.add(key);
                next.remove(key);
            }
        }
        if (puts.isEmpty() && removes.isEmpty()) {
            return new Plan(List.of(), next);
        }
        return new Plan(Requests.build(sync, false, pluginVersion, puts, List.of(), removes), next);
    }

    // ================================================================== sending

    /** Sends the requests one after another; any failure stops the rest. */
    private static CompletableFuture<Void> send(final Transport via, final List<byte[]> requests, final int index) {
        if (index >= requests.size()) {
            return CompletableFuture.completedFuture(null);
        }
        return via.post("publish", requests.get(index)).thenCompose(reply -> {
            check(reply);
            return send(via, requests, index + 1);
        });
    }

    /** Throws unless the website accepted the request. */
    static void check(final Transport.Reply reply) {
        final JsonObject body = parse(reply.body());
        if (reply.status() == 200 && body != null && body.has("ok")) {
            return;
        }
        if (reply.status() == 409 && body != null && "resync".equals(text(body, "error"))) {
            throw new ResyncException(body.has("forget") && body.get("forget").getAsBoolean());
        }
        final String error = body == null ? null : text(body, "error");
        throw new WebsiteException("the website answered HTTP " + reply.status() + (error == null ? "" : " (" + error + ")"));
    }

    static @Nullable JsonObject parse(final byte[] body) {
        try {
            final var element = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (final JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    static @Nullable String text(final JsonObject body, final String key) {
        try {
            return body.has(key) && body.get(key).isJsonPrimitive() ? body.get(key).getAsString() : null;
        } catch (final UnsupportedOperationException e) {
            return null;
        }
    }
}
