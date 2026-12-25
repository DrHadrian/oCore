package de.drhadrian.oStats.web;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.integration.WebExport;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.PlayerSettings;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.text.Msg;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The documents the website keeps, built from what the plugin read. Each has a kind and an id; the
 * website stores them as they are and serves the public ones. Privacy is applied here, before
 * anything leaves the server:
 * <ul>
 *   <li>{@code catalog/main}: every stat switched on (names in English and German), the categories,
 *       lists, periods, milestones, goals and the settings players can change on the website.</li>
 *   <li>{@code community/main}: the community goals and their progress.</li>
 *   <li>{@code board/<stat>}: one stat's leaderboards (all time, week, month); players who hide from the
 *       website are left out and everyone below moves up.</li>
 *   <li>{@code player/<uuid>}: a public profile, only for players who neither hide from the website nor
 *       hide their profile (shop stats left out for those who hide them).</li>
 *   <li>{@code account/<uuid>}: private, only for players who linked their account: their name and
 *       settings. The website only shows it to them, logged in.</li>
 * </ul>
 */
public final class Documents {

    public static final String CATALOG = "catalog";
    public static final String COMMUNITY = "community";
    public static final String BOARD = "board";
    public static final String PLAYER = "player";
    public static final String ACCOUNT = "account";
    public static final String MAIN = "main";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final List<Locale> LANGUAGES = List.of(Locale.ENGLISH, Locale.GERMAN);

    /** A built document: its JSON and a hash to see whether it changed. */
    public record Doc(String kind, String id, String json, String hash) {

        public String key() {
            return key(this.kind, this.id);
        }

        public static String key(final String kind, final String id) {
            return kind + ":" + id;
        }

        static Doc of(final String kind, final String id, final JsonObject body) {
            body.remove("generated"); // the website knows when it got each document; a timestamp would change every hash
            final String json = GSON.toJson(body);
            return new Doc(kind, id, json, Signer.sha256(json.getBytes(StandardCharsets.UTF_8)).substring(0, 32));
        }
    }

    private Documents() {
    }

    /** The catalog: the JSON export's catalog plus the settings players can change on the website. */
    public static Doc catalog(final PluginConfig config, final long now, final List<Milestone> personal, final List<Milestone> goals) {
        final JsonObject body = WebExport.catalog(config, now, personal, goals);
        final JsonArray settings = new JsonArray();
        for (final String setting : PlayerSettings.changeable(config)) {
            final JsonObject entry = new JsonObject();
            entry.addProperty("key", setting);
            final Privacy privacy = PlayerSettings.privacy(setting);
            entry.addProperty("type", privacy == null ? "choice" : "switch");
            final JsonArray choices = new JsonArray();
            PlayerSettings.choices(setting).forEach(choices::add);
            entry.add("choices", choices);
            entry.addProperty("default", PlayerSettings.defaultValue(config, setting));
            entry.addProperty("locked", PlayerSettings.locked(config, setting));
            if (privacy == null) {
                entry.add("names", names("ostats.settings.distance"));
                final JsonObject choiceNames = new JsonObject();
                for (final String unit : TrackingService.DISTANCE_UNITS) {
                    choiceNames.add(unit, names("ostats.settings.unit-" + unit));
                }
                entry.add("choiceNames", choiceNames);
            } else {
                entry.add("names", names("ostats.privacy." + privacy.id()));
                entry.add("descriptions", names("ostats.privacy." + privacy.id() + "-lore"));
            }
            settings.add(entry);
        }
        body.add("settings", settings);
        body.addProperty("timeZone", config.zone().getId()); // days, weeks and months start in this zone
        return Doc.of(CATALOG, MAIN, body);
    }

    public static Doc community(final long now, final List<Milestone> goals, final Map<String, Long> progress, final Map<String, Long> reached) {
        return Doc.of(COMMUNITY, MAIN, WebExport.community(now, goals, progress, reached));
    }

    /** One stat's boards by period id; players off the website are left out. */
    public static Doc board(final String stat, final Map<Period, Leaderboards.Board> boards, final Predicate<UUID> offWebsite, final long now) {
        final JsonObject body = WebExport.header(now);
        body.addProperty("stat", stat);
        final JsonObject periods = new JsonObject();
        for (final Period period : Period.values()) {
            final Leaderboards.Board board = boards.get(period);
            if (board != null) {
                periods.add(period.id(), WebExport.places(board, offWebsite));
            }
        }
        body.add("periods", periods);
        return Doc.of(BOARD, stat, body);
    }

    /** A public profile (call only for players shown on the website, see {@link #shown}). */
    public static Doc player(final PlayerRecord player, final Map<String, Long> totals, final Map<String, Long> week, final Map<String, Long> month,
                             final Map<String, Long> reached, final PluginConfig config, final int today, final boolean shops,
                             final List<Milestone> personal) {
        return Doc.of(PLAYER, player.id().toString(),
            WebExport.player(player, totals, week, month, reached, config, today, shops, personal));
    }

    /** A linked player's private account: name and the effective value of every setting they can change. */
    public static Doc account(final PlayerRecord player, final Map<String, String> stored, final PluginConfig config) {
        final JsonObject body = new JsonObject();
        body.addProperty("uuid", player.id().toString());
        body.addProperty("name", player.name());
        final JsonObject settings = new JsonObject();
        for (final String setting : PlayerSettings.changeable(config)) {
            settings.addProperty(setting, PlayerSettings.effective(config, setting, stored));
        }
        body.add("settings", settings);
        return Doc.of(ACCOUNT, player.id().toString(), body);
    }

    /** Whether the player has a public profile on the website (with these stored settings). */
    public static boolean shown(final PluginConfig config, final Map<String, String> stored) {
        return !config.privacy(Privacy.HIDE_WEBSITE, stored) && !config.privacy(Privacy.HIDE_PROFILE, stored);
    }

    /** {"en": "...", "de": "..."} of a lang key, as plain text. */
    static JsonObject names(final String key) {
        final JsonObject out = new JsonObject();
        for (final Locale locale : LANGUAGES) {
            out.addProperty(locale.getLanguage(), PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(Msg.of(key), locale)));
        }
        return out;
    }

    /** A JSON string literal. */
    static String quote(final String text) {
        return GSON.toJson(text);
    }
}
