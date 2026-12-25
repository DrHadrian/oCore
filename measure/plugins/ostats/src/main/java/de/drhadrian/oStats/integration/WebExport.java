package de.drhadrian.oStats.integration;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.ListType;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.StatCategory;
import de.drhadrian.oStats.stats.StatKeys;
import de.drhadrian.oStats.stats.StatUnit;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.RecordType;
import de.drhadrian.oStats.storage.StatRecord;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Writes the stats as JSON files for other tools (a static website, bots) to {@code web/v1/}:
 * {@code meta.json}, {@code catalog.json} (every stat with English and German names),
 * {@code players.json}, {@code leaderboards.json} and {@code community.json}. The layout of
 * version 1 never changes; a new layout gets a new folder.
 *
 * <p>Privacy: players who hide from the website are left out everywhere; players who hide their
 * profile are only on the leaderboards (the boards already leave out who left them, excluded and
 * banned players). Values are in the stored units the catalog names. Reading runs on the storage
 * thread, writing on {@code io}; every file is replaced atomically.
 */
public final class WebExport {

    public static final int FORMAT_VERSION = 1;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final List<Locale> LANGUAGES = List.of(Locale.ENGLISH, Locale.GERMAN);

    private final TrackingService tracking;
    private final Leaderboards boards;
    private final MilestoneService milestones;
    private final Executor io;
    private final File dataFolder;
    private final LongSupplier clock;
    private final String pluginVersion;
    private final Logger logger;
    private final AtomicBoolean running = new AtomicBoolean();

    public WebExport(final TrackingService tracking, final Leaderboards boards, final MilestoneService milestones, final Executor io,
                     final File dataFolder, final LongSupplier clock, final String pluginVersion, final Logger logger) {
        this.tracking = tracking;
        this.boards = boards;
        this.milestones = milestones;
        this.io = io;
        this.dataFolder = dataFolder;
        this.clock = clock;
        this.pluginVersion = pluginVersion;
        this.logger = logger;
    }

    /** The folder the files go to. */
    public Path folder() {
        return new File(this.dataFolder, "web/v" + FORMAT_VERSION).toPath();
    }

    /** What was read, for writing the files. */
    private record Data(List<PlayerRecord> players, List<StatRecord> stats, Map<String, Map<UUID, Long>> week,
                        Map<String, Map<UUID, Long>> month, List<MilestoneRecord> reached, Map<UUID, String> hideWebsite,
                        Map<UUID, String> hideProfile, Map<UUID, String> hideShops, Map<Leaderboards.Key, Leaderboards.Board> boards) {
    }

    /** Global thread: reads everything and writes the files. Completes with the folder; one export at a time. */
    public CompletableFuture<Path> export() {
        final StorageManager storage = this.tracking.storage();
        if (storage.locked()) {
            return CompletableFuture.failedFuture(new StorageException(storage.lockReason()));
        }
        if (!this.running.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new StorageException("an export is already running"));
        }
        try {
            return this.start(storage);
        } catch (final RuntimeException e) {
            this.running.set(false);
            throw e;
        }
    }

    private CompletableFuture<Path> start(final StorageManager storage) {
        if (storage.writable()) {
            this.tracking.flushAll(); // what was counted so far is in the files too
        }
        final PluginConfig config = this.tracking.config();
        final int today = this.tracking.days().dayOf(this.clock.getAsLong());
        final CompletableFuture<List<PlayerRecord>> players = storage.players().findAll();
        final CompletableFuture<List<StatRecord>> stats = storage.backend().read(RecordType.STATS, 0, Integer.MAX_VALUE);
        final CompletableFuture<List<MilestoneRecord>> reached = storage.backend().read(RecordType.MILESTONES, 0, Integer.MAX_VALUE);
        final CompletableFuture<Map<UUID, String>> hideWebsite = storage.playerSettings().valuesOf(Privacy.HIDE_WEBSITE.setting());
        final CompletableFuture<Map<UUID, String>> hideProfile = storage.playerSettings().valuesOf(Privacy.HIDE_PROFILE.setting());
        final CompletableFuture<Map<UUID, String>> hideShops = storage.playerSettings().valuesOf(Privacy.HIDE_SHOPS.setting());
        final Map<String, CompletableFuture<Map<UUID, Long>>> week = new LinkedHashMap<>();
        final Map<String, CompletableFuture<Map<UUID, Long>>> month = new LinkedHashMap<>();
        for (final StatCatalog.Definition definition : StatCatalog.all()) {
            if (definition.daily() && config.enabled(definition.setting())) {
                week.put(definition.key(), storage.stats().sumsOf(definition.key(), Period.WEEK.firstDay(today)));
                month.put(definition.key(), storage.stats().sumsOf(definition.key(), Period.MONTH.firstDay(today)));
            }
        }
        final Map<Leaderboards.Key, CompletableFuture<Leaderboards.Board>> boards = new LinkedHashMap<>();
        for (final StatCatalog.Definition definition : this.boards.stats()) {
            for (final Period period : Period.values()) {
                final Leaderboards.Key key = new Leaderboards.Key(definition.key(), period);
                if (this.boards.available(key)) {
                    boards.put(key, this.boards.board(key));
                }
            }
        }
        // Community progress and milestones are read now, on the global thread.
        final List<Milestone> goals = this.milestones.activeGoals();
        final Map<String, Long> goalProgress = this.milestones.goalProgress();
        final Map<String, Long> goalsReached = this.milestones.goalsReached();
        final List<Milestone> personal = this.milestones.active();
        final long now = this.clock.getAsLong();

        final List<CompletableFuture<?>> all = new ArrayList<>(List.of(players, stats, reached, hideWebsite, hideProfile, hideShops));
        all.addAll(week.values());
        all.addAll(month.values());
        all.addAll(boards.values());
        return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApplyAsync(v -> {
            final Map<String, Map<UUID, Long>> weekValues = new LinkedHashMap<>();
            week.forEach((stat, values) -> weekValues.put(stat, values.join()));
            final Map<String, Map<UUID, Long>> monthValues = new LinkedHashMap<>();
            month.forEach((stat, values) -> monthValues.put(stat, values.join()));
            final Map<Leaderboards.Key, Leaderboards.Board> boardValues = new LinkedHashMap<>();
            boards.forEach((key, board) -> boardValues.put(key, board.join()));
            final Data data = new Data(players.join(), stats.join(), weekValues, monthValues, reached.join(), hideWebsite.join(),
                hideProfile.join(), hideShops.join(), boardValues);
            try {
                this.write(data, config, today, now, personal, goals, goalProgress, goalsReached);
            } catch (final IOException e) {
                throw new CompletionException(new StorageException("could not write " + this.folder() + ": " + e.getMessage(), e));
            }
            return this.folder();
        }, this.io).whenComplete((path, error) -> {
            this.running.set(false);
            if (error != null) {
                this.logger.error("The JSON export failed: " + StorageException.reason(error), error);
            }
        });
    }

    // ================================================================== the files

    private void write(final Data data, final PluginConfig config, final int today, final long now, final List<Milestone> personal,
                       final List<Milestone> goals, final Map<String, Long> goalProgress, final Map<String, Long> goalsReached) throws IOException {
        final Privacy.Rule websiteRule = config.rule(Privacy.HIDE_WEBSITE);
        final Privacy.Rule profileRule = config.rule(Privacy.HIDE_PROFILE);
        // Asked for every id, also those on a board without a player record read here (the admin's default counts for them too).
        final Predicate<UUID> offWebsite = id -> Privacy.HIDE_WEBSITE.on(websiteRule, data.hideWebsite().get(id));
        final Predicate<UUID> hiddenProfiles = id -> Privacy.HIDE_PROFILE.on(profileRule, data.hideProfile().get(id));
        final Privacy.Rule shopsRule = config.rule(Privacy.HIDE_SHOPS);
        final Predicate<UUID> hiddenShops = id -> Privacy.HIDE_SHOPS.on(shopsRule, data.hideShops().get(id));
        final Path folder = this.folder();
        Files.createDirectories(folder);

        final JsonObject meta = header(now);
        meta.addProperty("plugin", this.pluginVersion);
        int profiles = 0;
        for (final PlayerRecord player : data.players()) {
            if (!offWebsite.test(player.id()) && !hiddenProfiles.test(player.id())) {
                profiles++;
            }
        }
        meta.addProperty("players", profiles);
        writeAtomically(folder.resolve("catalog.json"), catalog(config, now, personal, goals));
        writeAtomically(folder.resolve("players.json"), players(data, config, today, now, offWebsite, hiddenProfiles, hiddenShops, personal));
        writeAtomically(folder.resolve("leaderboards.json"), leaderboards(data, now, offWebsite));
        writeAtomically(folder.resolve("community.json"), community(now, goals, goalProgress, goalsReached));
        writeAtomically(folder.resolve("meta.json"), meta); // last: tools can watch it
    }

    /** {@code version} and {@code generated}, the start of every file. */
    public static JsonObject header(final long now) {
        final JsonObject out = new JsonObject();
        out.addProperty("version", FORMAT_VERSION);
        out.addProperty("generated", now);
        return out;
    }

    private static String plain(final Component component, final Locale locale) {
        return PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(component, locale));
    }

    /** {"en": "...", "de": "..."} of a lang key. */
    private static JsonObject names(final String key) {
        final JsonObject out = new JsonObject();
        for (final Locale locale : LANGUAGES) {
            out.addProperty(locale.getLanguage(), plain(Msg.of(key), locale));
        }
        return out;
    }

    /** The unit a value is stored in, as named in the catalog. */
    static String unit(final StatUnit unit) {
        return switch (unit) {
            case COUNT -> "count";
            case DURATION -> "milliseconds";
            case DISTANCE -> "centimetres";
            case DAMAGE -> "tenths-of-half-hearts";
        };
    }

    /** {@code catalog.json} (also the web API's catalog): every stat switched on, with names in every language. */
    public static JsonObject catalog(final PluginConfig config, final long now, final List<Milestone> personal, final List<Milestone> goals) {
        final JsonObject out = header(now);
        final JsonArray stats = new JsonArray();
        for (final StatCatalog.Definition definition : StatCatalog.all()) {
            if (!config.enabled(definition.setting())) {
                continue;
            }
            final JsonObject stat = new JsonObject();
            stat.addProperty("key", definition.key());
            stat.addProperty("category", definition.category().id());
            stat.addProperty("unit", unit(definition.unit()));
            stat.addProperty("history", definition.daily());
            stat.addProperty("better", StatCatalog.better(definition.key()).name().toLowerCase(Locale.ROOT));
            stat.addProperty("leaderboard", StatCatalog.hasBoard(definition.key()));
            stat.add("names", definition.key().startsWith(StatCatalog.DEATHS_BY)
                ? names("ostats.cause." + definition.key().substring(StatCatalog.DEATHS_BY.length()))
                : names("ostats.stat." + definition.key()));
            stats.add(stat);
        }
        out.add("stats", stats);
        final JsonArray categories = new JsonArray();
        for (final StatCategory category : StatCategory.values()) {
            if (StatCatalog.of(category).stream().noneMatch(d -> config.enabled(d.setting()))) {
                continue; // e.g. Shops without oShops
            }
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", category.id());
            entry.add("names", names("ostats.category." + category.id()));
            categories.add(entry);
        }
        out.add("categories", categories);
        final JsonArray lists = new JsonArray();
        for (final ListType type : ListType.values()) {
            if (!config.enabled(type.setting())) {
                continue;
            }
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", type.id());
            entry.addProperty("of", type.entities() ? "entities" : "items");
            entry.add("names", names("ostats.list." + type.id()));
            lists.add(entry);
        }
        out.add("lists", lists);
        final JsonArray periods = new JsonArray();
        for (final Period period : Period.values()) {
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", period.id());
            entry.add("names", names("ostats.menu." + period.id()));
            periods.add(entry);
        }
        out.add("periods", periods);
        out.add("milestones", milestoneList(personal));
        out.add("goals", milestoneList(goals));
        return out;
    }

    private static JsonArray milestoneList(final List<Milestone> milestones) {
        final JsonArray out = new JsonArray();
        for (final Milestone milestone : milestones) {
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", milestone.id());
            entry.addProperty("type", milestone.type().id());
            entry.addProperty("stat", milestone.stat());
            entry.addProperty("value", milestone.threshold());
            if (milestone.type() != Milestone.Type.COMMUNITY) {
                entry.addProperty("announce", milestone.everyone() ? "everyone" : "player");
            }
            out.add(entry);
        }
        return out;
    }

    private static JsonObject players(final Data data, final PluginConfig config, final int today, final long now,
                                      final Predicate<UUID> offWebsite, final Predicate<UUID> hiddenProfiles, final Predicate<UUID> hiddenShops,
                                      final List<Milestone> personal) {
        final Map<UUID, Map<String, Long>> totals = new HashMap<>();
        for (final StatRecord record : data.stats()) {
            totals.computeIfAbsent(record.player(), k -> new TreeMap<>()).put(record.stat(), record.value());
        }
        final Map<UUID, Map<String, Long>> reached = new HashMap<>();
        for (final MilestoneRecord record : data.reached()) {
            reached.computeIfAbsent(record.player(), k -> new TreeMap<>()).put(record.milestone(), record.reached());
        }
        final List<PlayerRecord> shown = new ArrayList<>();
        for (final PlayerRecord player : data.players()) {
            if (!offWebsite.test(player.id()) && !hiddenProfiles.test(player.id())) {
                shown.add(player);
            }
        }
        shown.sort(Comparator.comparing((PlayerRecord r) -> r.name().toLowerCase(Locale.ROOT)).thenComparing(PlayerRecord::id));
        final JsonArray list = new JsonArray();
        for (final PlayerRecord player : shown) {
            final Map<String, Long> mine = totals.getOrDefault(player.id(), Map.of());
            final Map<String, Long> weekValues = new HashMap<>();
            final Map<String, Long> monthValues = new HashMap<>();
            data.week().forEach((stat, values) -> weekValues.put(stat, values.getOrDefault(player.id(), 0L)));
            data.month().forEach((stat, values) -> monthValues.put(stat, values.getOrDefault(player.id(), 0L)));
            list.add(player(player, mine, weekValues, monthValues, reached.getOrDefault(player.id(), Map.of()), config, today,
                !hiddenShops.test(player.id()), personal));
        }
        final JsonObject out = header(now);
        out.add("players", list);
        return out;
    }

    /**
     * One player's entry of {@code players.json} (also the web API's profile).
     *
     * @param totals  the stored all-time values
     * @param week    this week's values of the stats with history (missing: 0)
     * @param month   this month's values of the stats with history (missing: 0)
     * @param reached reached milestones (id to epoch millis, 0 = earlier)
     * @param shops   whether the shop stats are included (false: hidden, also the milestones of shop stats)
     */
    public static JsonObject player(final PlayerRecord player, final Map<String, Long> totals, final Map<String, Long> week,
                                    final Map<String, Long> month, final Map<String, Long> reached, final PluginConfig config, final int today,
                                    final boolean shops, final List<Milestone> personal) {
        final Map<String, Long> mine = new TreeMap<>(totals);
        final Set<String> activeMilestones = new HashSet<>();
        personal.forEach(m -> activeMilestones.add(m.id()));
        final Set<String> shopMilestones = new HashSet<>();
        personal.stream().filter(m -> Leaderboards.shopBoard(m.stat())).forEach(m -> shopMilestones.add(m.id()));
        final JsonObject entry = new JsonObject();
        entry.addProperty("uuid", player.id().toString());
        entry.addProperty("name", player.name());
        entry.addProperty("firstSeen", player.firstSeen());
        entry.addProperty("lastSeen", player.lastSeen());
        final JsonObject stats = new JsonObject();
        final JsonObject weekJson = new JsonObject();
        final JsonObject monthJson = new JsonObject();
        for (final StatCatalog.Definition definition : StatCatalog.all()) {
            if (!config.enabled(definition.setting()) || !shops && definition.category() == StatCategory.SHOPS) {
                continue;
            }
            long value = mine.getOrDefault(definition.key(), 0L);
            if (definition.key().equals(StatKeys.STREAK) && player.lastDay() < today - 1) {
                value = 0; // the stored streak ended when a whole day was missed
            }
            stats.addProperty(definition.key(), value);
            if (definition.daily()) {
                weekJson.addProperty(definition.key(), week.getOrDefault(definition.key(), 0L));
                monthJson.addProperty(definition.key(), month.getOrDefault(definition.key(), 0L));
            }
        }
        entry.add("stats", stats);
        entry.add("week", weekJson);
        entry.add("month", monthJson);
        final JsonObject lists = new JsonObject();
        for (final ListType type : ListType.values()) {
            if (!config.enabled(type.setting()) || !shops && type.shop()) {
                continue;
            }
            final JsonObject values = new JsonObject();
            for (final Map.Entry<String, Long> stat : mine.entrySet()) {
                if (stat.getKey().startsWith(type.prefix()) && stat.getValue() > 0) {
                    values.addProperty(stat.getKey().substring(type.prefix().length()), stat.getValue());
                }
            }
            lists.add(type.id(), values);
        }
        entry.add("lists", lists);
        final JsonObject visited = new JsonObject();
        if (config.enabled("explore.biomes")) {
            visited.add("biomes", visitedOf(mine, StatCatalog.BIOME));
        }
        if (config.enabled("explore.dimensions")) {
            visited.add("dimensions", visitedOf(mine, StatCatalog.DIMENSION));
        }
        entry.add("visited", visited);
        final JsonObject milestones = new JsonObject();
        for (final Map.Entry<String, Long> milestone : new TreeMap<>(reached).entrySet()) {
            if (activeMilestones.contains(milestone.getKey()) && (shops || !shopMilestones.contains(milestone.getKey()))) {
                // 0: reached earlier, before it could be seen
                milestones.addProperty(milestone.getKey(), milestone.getValue());
            }
        }
        entry.add("milestones", milestones);
        return entry;
    }

    /** The ids (sorted) of the stored stats {@code <prefix><id>} above zero: the biomes or dimensions visited. */
    private static JsonArray visitedOf(final Map<String, Long> stats, final String prefix) {
        final JsonArray out = new JsonArray();
        for (final Map.Entry<String, Long> stat : stats.entrySet()) { // a TreeMap: sorted
            if (stat.getKey().startsWith(prefix) && stat.getValue() > 0) {
                out.add(stat.getKey().substring(prefix.length()));
            }
        }
        return out;
    }

    private static JsonObject leaderboards(final Data data, final long now, final Predicate<UUID> offWebsite) {
        final JsonObject boards = new JsonObject();
        for (final Map.Entry<Leaderboards.Key, Leaderboards.Board> board : data.boards().entrySet()) {
            final String stat = board.getKey().stat();
            if (!boards.has(stat)) {
                boards.add(stat, new JsonObject());
            }
            boards.getAsJsonObject(stat).add(board.getKey().period().id(), places(board.getValue(), offWebsite));
        }
        final JsonObject out = header(now);
        out.add("boards", boards);
        return out;
    }

    /**
     * A board's places for the website: players off the website are left out and everyone below
     * moves up (equal values keep sharing a rank).
     */
    public static JsonArray places(final Leaderboards.Board board, final Predicate<UUID> offWebsite) {
        final JsonArray places = new JsonArray();
        int index = 0;
        long lastValue = 0;
        int lastRank = 0;
        for (final Leaderboards.Entry entry : board.top()) {
            if (offWebsite.test(entry.id())) {
                continue;
            }
            index++;
            final int rank = index > 1 && entry.value() == lastValue ? lastRank : index;
            lastValue = entry.value();
            lastRank = rank;
            final JsonObject place = new JsonObject();
            place.addProperty("rank", rank);
            place.addProperty("uuid", entry.id().toString());
            place.addProperty("name", entry.name());
            place.addProperty("value", entry.value());
            places.add(place);
        }
        return places;
    }

    /** {@code community.json} (also the web API's community goals). */
    public static JsonObject community(final long now, final List<Milestone> goals, final Map<String, Long> progress,
                                        final Map<String, Long> reached) {
        final JsonArray list = new JsonArray();
        for (final Milestone goal : goals) {
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", goal.id());
            entry.addProperty("stat", goal.stat());
            entry.addProperty("value", goal.threshold());
            if (progress.containsKey(goal.id())) {
                entry.addProperty("total", progress.get(goal.id()));
            }
            if (reached.containsKey(goal.id())) {
                entry.addProperty("reached", reached.get(goal.id())); // 0: reached earlier
            }
            list.add(entry);
        }
        final JsonObject out = header(now);
        out.add("goals", list);
        return out;
    }

    private static void writeAtomically(final Path file, final JsonElement json) throws IOException {
        final Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, GSON.toJson(json), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
