package de.drhadrian.oStats.integration;

import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.PlayerView;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.StatKeys;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Texts;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * The placeholder values, without depending on PlaceholderAPI (see {@link OStatsExpansion}):
 * <ul>
 *   <li>{@code stat_<stat>[_week|_month][_raw]}: the player's value, formatted, or a plain number</li>
 *   <li>{@code rank_<stat>[_week|_month]}: the player's rank, empty when not ranked</li>
 *   <li>{@code top_<stat>[_week|_month]_<1-10>_name|value|value_raw}: a place of the leaderboard</li>
 *   <li>{@code playtime}, {@code afk}, {@code days}, {@code streak}, {@code milestones}</li>
 * </ul>
 * Formatted for the player's language and distance unit. Values come from caches only, so this may
 * be called from any thread, as often as a scoreboard likes: the player's stats are read in the
 * background about once per save interval (also for offline players, the first time they are
 * asked for; empty until then), ranks and top places come from the leaderboards.
 */
public final class Placeholders {

    /** Places of a leaderboard that can be asked for. */
    public static final int TOP_PLACES = 10;
    /** A player's cached stats are dropped when nobody asked for them this long. */
    static final long FORGET_AFTER = 10 * 60_000L;

    private record Cached(@Nullable PlayerView view, long loadedAt, long usedAt) {
    }

    private final TrackingService tracking;
    private final Leaderboards boards;
    private final MilestoneService milestones;
    private final Texts texts;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Map<UUID, Cached> views = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> loading = new ConcurrentHashMap<>();
    private volatile long lastSweep;

    public Placeholders(final TrackingService tracking, final Leaderboards boards, final MilestoneService milestones, final Texts texts,
                        final Executor mainThread, final LongSupplier clock) {
        this.tracking = tracking;
        this.boards = boards;
        this.milestones = milestones;
        this.texts = texts;
        this.mainThread = mainThread;
        this.clock = clock;
    }

    /** Forgets every cached player (reload, storage change). */
    public void clear() {
        this.views.clear();
    }

    /**
     * The value of {@code params} for the player, or null for a placeholder oStats doesn't have
     * (PlaceholderAPI then shows it as it is). Empty while the value isn't loaded yet.
     *
     * @param player the player it is for; null when there is none (only the top places work then)
     * @param locale the language to format in
     */
    public @Nullable String resolve(final @Nullable UUID player, final Locale locale, final String params) {
        final String p = params.toLowerCase(Locale.ROOT);
        if (p.startsWith("top_")) {
            return this.top(p.substring(4), locale, player);
        }
        if (player == null) {
            return null;
        }
        final PlayerView view = this.view(player);
        final String unit = view == null ? this.tracking.config().distanceUnit()
            : view.settings().getOrDefault(TrackingService.DISTANCE_UNIT, this.tracking.config().distanceUnit());
        return switch (p) {
            case "playtime" -> view == null ? "" : this.plain(this.texts.duration(view.total(StatKeys.PLAYTIME_ACTIVE), locale), locale);
            case "afk" -> view == null ? "" : this.plain(this.texts.duration(view.total(StatKeys.PLAYTIME_AFK), locale), locale);
            case "days" -> view == null ? "" : this.plain(this.texts.number(view.total(StatKeys.DAYS_PLAYED), locale), locale);
            case "streak" -> view == null ? "" : this.plain(this.texts.number(view.currentStreak(), locale), locale);
            case "milestones" -> view == null ? "" : this.milestones(view, locale);
            default -> {
                if (p.startsWith("stat_")) {
                    yield this.stat(p.substring(5), view, locale, unit);
                }
                if (p.startsWith("rank_")) {
                    yield this.rank(p.substring(5), player, locale);
                }
                yield null;
            }
        };
    }

    // ================================================================== the values

    /** {@code <stat>[_week|_month][_raw]}. */
    private @Nullable String stat(final String rest, final @Nullable PlayerView view, final Locale locale, final String unit) {
        String stat = rest;
        final boolean raw = stat.endsWith("_raw");
        if (raw) {
            stat = stat.substring(0, stat.length() - 4);
        }
        final Period period = periodOf(stat);
        stat = withoutPeriod(stat, period);
        final StatCatalog.Definition definition = StatCatalog.get(stat);
        if (definition == null || (period != Period.ALL_TIME && !definition.daily())) {
            return null;
        }
        if (!this.tracking.config().enabled(definition.setting()) || view == null) {
            return "";
        }
        final long value = view.value(stat, period);
        return raw ? Long.toString(value) : this.plain(this.texts.value(definition.unit(), value, locale, unit), locale);
    }

    /** {@code <stat>[_week|_month]}. */
    private @Nullable String rank(final String rest, final UUID player, final Locale locale) {
        final Period period = periodOf(rest);
        final String stat = withoutPeriod(rest, period);
        if (!StatCatalog.hasBoard(stat)) {
            return null;
        }
        final Leaderboards.Board board = this.boards.peek(new Leaderboards.Key(stat, period));
        if (board == null) {
            return "";
        }
        final Integer rank = board.standing(player).rank();
        return rank == null ? "" : this.plain(this.texts.number(rank, locale), locale);
    }

    /** {@code <stat>[_week|_month]_<n>_name|value|value_raw}. */
    private @Nullable String top(final String rest, final Locale locale, final @Nullable UUID player) {
        final String field;
        String body;
        if (rest.endsWith("_value_raw")) {
            field = "value_raw";
            body = rest.substring(0, rest.length() - "_value_raw".length());
        } else if (rest.endsWith("_value")) {
            field = "value";
            body = rest.substring(0, rest.length() - "_value".length());
        } else if (rest.endsWith("_name")) {
            field = "name";
            body = rest.substring(0, rest.length() - "_name".length());
        } else {
            return null;
        }
        final int underscore = body.lastIndexOf('_');
        if (underscore < 0) {
            return null;
        }
        final int place;
        try {
            place = Integer.parseInt(body.substring(underscore + 1));
        } catch (final NumberFormatException e) {
            return null;
        }
        body = body.substring(0, underscore);
        final Period period = periodOf(body);
        final String stat = withoutPeriod(body, period);
        final StatCatalog.Definition definition = StatCatalog.get(stat);
        if (definition == null || !StatCatalog.hasBoard(stat) || place < 1 || place > TOP_PLACES) {
            return null;
        }
        final Leaderboards.Board board = this.boards.peek(new Leaderboards.Key(stat, period));
        if (board == null || board.top().size() < place) {
            return "";
        }
        final Leaderboards.Entry entry = board.top().get(place - 1);
        return switch (field) {
            case "name" -> entry.name();
            case "value_raw" -> Long.toString(entry.value());
            default -> {
                final Cached cached = player == null ? null : this.views.get(player);
                final PlayerView view = cached == null ? null : cached.view();
                final String unit = view == null ? this.tracking.config().distanceUnit()
                    : view.settings().getOrDefault(TrackingService.DISTANCE_UNIT, this.tracking.config().distanceUnit());
                yield this.plain(this.texts.value(definition.unit(), entry.value(), locale, unit), locale);
            }
        };
    }

    /** "12/45": reached of the milestones that count now. */
    private String milestones(final PlayerView view, final Locale locale) {
        final List<Milestone> active = this.milestones.active();
        final long reached = active.stream().filter(m -> view.milestones().containsKey(m.id())).count();
        return this.plain(Msg.of("ostats.placeholder.milestones", Argument.component("count", this.texts.number(reached, locale)),
            Argument.component("total", this.texts.number(active.size(), locale))), locale);
    }

    private static Period periodOf(final String text) {
        if (text.endsWith("_week")) {
            return Period.WEEK;
        }
        return text.endsWith("_month") ? Period.MONTH : Period.ALL_TIME;
    }

    private static String withoutPeriod(final String text, final Period period) {
        return switch (period) {
            case ALL_TIME -> text;
            case WEEK -> text.substring(0, text.length() - "_week".length());
            case MONTH -> text.substring(0, text.length() - "_month".length());
        };
    }

    private String plain(final Component component, final Locale locale) {
        return PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(component, locale));
    }

    // ================================================================== the cache

    /** The player's cached stats (null until loaded); asks for a fresh read in the background when due. */
    private @Nullable PlayerView view(final UUID player) {
        final long now = this.clock.getAsLong();
        final Cached cached = this.views.get(player);
        final long maxAge = this.tracking.config().saveSeconds() * 1_000L;
        if (cached != null) {
            this.views.put(player, new Cached(cached.view(), cached.loadedAt(), now));
        }
        if ((cached == null || now - cached.loadedAt() >= maxAge) && this.loading.putIfAbsent(player, Boolean.TRUE) == null) {
            this.mainThread.execute(() -> this.load(player));
        }
        if (now - this.lastSweep > 60_000L) {
            this.lastSweep = now;
            this.views.entrySet().removeIf(e -> now - e.getValue().usedAt() > FORGET_AFTER);
        }
        return cached == null ? null : cached.view();
    }

    /** Global thread: reads the player's stats (without a vanilla snapshot) and caches them. */
    private void load(final UUID player) {
        if (this.tracking.storage().locked()) {
            this.loading.remove(player);
            return;
        }
        try {
            this.tracking.view(player, false).whenComplete((view, error) -> {
                if (error == null) {
                    final long now = this.clock.getAsLong();
                    final Cached old = this.views.get(player);
                    this.views.put(player, new Cached(view, now, old == null ? now : old.usedAt()));
                }
                this.loading.remove(player);
            });
        } catch (final RuntimeException e) {
            this.loading.remove(player);
        }
    }
}
