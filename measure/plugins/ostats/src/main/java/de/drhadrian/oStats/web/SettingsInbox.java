package de.drhadrian.oStats.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import de.drhadrian.oStats.stats.PlayerSettings;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Settings players changed on the website. The website only queues them; every
 * {@code website.poll-seconds} the plugin asks for the queue ({@code poll}), applies each change with
 * the same checks as the profile GUI ({@link PlayerSettings#allowed}, through
 * {@link TrackingService#setSetting}) and confirms it in the next poll:
 *
 * <pre>request:  {"protocol":1,"ack":[{"id":12,"result":"applied"}]}
 * answer:   {"changes":[{"id":13,"uuid":"…","type":"setting","setting":"distance-unit","value":"blocks"},
 *                       {"id":14,"uuid":"…","type":"unlink"}]}</pre>
 *
 * A change is only applied for a player whose account is linked. One that can't be applied right now
 * (storage busy, the player's data still loading) isn't confirmed, so the website hands it out again.
 * Global thread.
 */
public final class SettingsInbox {

    /** Changes applied per poll at most. */
    static final int MAX_CHANGES = 100;
    private static final long FIRST_RETRY = 15_000;
    private static final long LOG_EVERY = 15 * 60_000;

    private final TrackingService tracking;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Logger logger;
    private final Runnable changed;
    private @Nullable Transport transport;
    private long pollMillis = WebsiteConfig.DEFAULT_POLL_SECONDS * 1_000L;
    /** Results to confirm in the next poll, by change id. */
    private final Map<Long, String> results = new LinkedHashMap<>();
    /** Changes being applied (their settings are read). */
    private final Set<Long> applying = new HashSet<>();
    private boolean polling;
    private long nextPoll;
    private int failures;
    private int generation;
    private volatile long lastSuccess;
    private volatile String lastError = "";
    private long lastLogged;

    /**
     * @param changed called after a change was applied (the publisher sends the account soon)
     */
    public SettingsInbox(final TrackingService tracking, final Executor mainThread, final LongSupplier clock, final Logger logger,
                         final Runnable changed) {
        this.tracking = tracking;
        this.mainThread = mainThread;
        this.clock = clock;
        this.logger = logger;
        this.changed = changed;
    }

    /** Starts asking this website (null: stop). */
    public void connect(final @Nullable Transport newTransport, final int seconds) {
        this.transport = newTransport;
        this.pollMillis = seconds * 1_000L;
        this.generation++;
        this.polling = false;
        this.results.clear();
        this.applying.clear();
        this.failures = 0;
        this.lastError = "";
        this.nextPoll = 0;
    }

    /** How often the website is asked (seconds). */
    public void interval(final int seconds) {
        this.pollMillis = seconds * 1_000L;
    }

    public long lastSuccess() {
        return this.lastSuccess;
    }

    public String lastError() {
        return this.lastError;
    }

    /** Called every second: polls when it is time. */
    public void tick() {
        final Transport via = this.transport;
        final long now = this.clock.getAsLong();
        if (via == null || this.polling || now < this.nextPoll) {
            return;
        }
        this.polling = true;
        final int gen = this.generation;
        final Map<Long, String> acks = new LinkedHashMap<>(this.results);
        via.post("poll", body(acks)).whenComplete((reply, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                return;
            }
            this.polling = false;
            try {
                if (error != null) {
                    throw error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                }
                final JsonObject answer = WebPublisher.parse(reply.body());
                if (reply.status() != 200 || answer == null || !answer.has("changes") || !answer.get("changes").isJsonArray()) {
                    WebPublisher.check(reply); // throws with the website's message
                    throw new WebsiteException("the website's answer has no changes list");
                }
                acks.keySet().forEach(this.results::remove);
                this.failures = 0;
                this.lastError = "";
                this.lastSuccess = this.clock.getAsLong();
                this.nextPoll = this.lastSuccess + this.pollMillis;
                this.receive(answer.getAsJsonArray("changes"));
            } catch (final Throwable e) {
                this.failed(e);
            }
        }));
    }

    static byte[] body(final Map<Long, String> acks) {
        final JsonObject out = new JsonObject();
        out.addProperty("protocol", WebPublisher.PROTOCOL);
        final JsonArray list = new JsonArray();
        acks.forEach((id, result) -> {
            final JsonObject ack = new JsonObject();
            ack.addProperty("id", id);
            ack.addProperty("result", result);
            list.add(ack);
        });
        out.add("ack", list);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void failed(final Throwable error) {
        this.failures++;
        final long now = this.clock.getAsLong();
        this.nextPoll = now + Math.min(Math.max(this.pollMillis, 5 * 60_000L), FIRST_RETRY << Math.min(this.failures - 1, 10));
        final String reason = WebsiteException.reason(error);
        final boolean newReason = !reason.equals(this.lastError);
        this.lastError = reason;
        if (newReason || now - this.lastLogged >= LOG_EVERY) {
            this.lastLogged = now;
            this.logger.warn("Could not ask the website for settings changes: " + reason + ".");
        }
    }

    // ================================================================== applying

    private void receive(final JsonArray changes) {
        int count = 0;
        for (final JsonElement element : changes) {
            if (count++ >= MAX_CHANGES) {
                break;
            }
            if (!element.isJsonObject()) {
                continue;
            }
            final JsonObject change = element.getAsJsonObject();
            final long id;
            try {
                id = change.get("id").getAsLong();
            } catch (final RuntimeException e) {
                continue; // without an id it can't be confirmed either
            }
            if (id <= 0 || this.results.containsKey(id) || !this.applying.add(id)) {
                continue; // done (confirmed with the next poll) or still being applied
            }
            this.apply(id, change);
        }
    }

    private void apply(final long id, final JsonObject change) {
        final UUID player;
        try {
            player = UUID.fromString(WebPublisher.text(change, "uuid"));
        } catch (final RuntimeException e) {
            this.done(id, "rejected");
            return;
        }
        final String type = WebPublisher.text(change, "type");
        final String setting = WebPublisher.text(change, "setting");
        final String value = WebPublisher.text(change, "value");
        final boolean unlink = "unlink".equals(type);
        if (!unlink && !("setting".equals(type) && setting != null && value != null)) {
            this.done(id, "rejected");
            return;
        }
        final StorageManager storage = this.tracking.storage();
        if (!storage.writable()) {
            this.applying.remove(id); // handed out again later
            return;
        }
        final int gen = this.generation;
        // The stored settings: writes are queued in order, so this includes every change made in-game.
        storage.playerSettings().of(player).whenComplete((stored, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                return;
            }
            if (error != null) {
                this.applying.remove(id);
                this.logger.warn("Could not read the settings of " + player + " for a change from the website: " + StorageException.reason(error));
                return;
            }
            if (!PlayerSettings.linked(stored)) {
                this.done(id, "rejected"); // unlinked in the meantime: the website can't change anything any more
                return;
            }
            if (unlink) {
                this.set(id, player, PlayerSettings.WEB_LINKED, "false");
                return;
            }
            if (!PlayerSettings.allowed(this.tracking.config(), setting, value)) {
                this.done(id, "rejected");
                return;
            }
            this.set(id, player, setting, value);
        }));
    }

    private void set(final long id, final UUID player, final String setting, final String value) {
        if (this.tracking.setSetting(player, setting, value)) {
            this.done(id, "applied");
            this.changed.run();
        } else {
            this.applying.remove(id); // storage busy or their data still loading: next time
        }
    }

    private void done(final long id, final String result) {
        this.applying.remove(id);
        this.results.put(id, result);
    }
}
