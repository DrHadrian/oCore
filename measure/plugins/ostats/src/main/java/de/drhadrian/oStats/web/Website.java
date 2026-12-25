package de.drhadrian.oStats.web;

import de.drhadrian.oStats.stats.PlayerSettings;
import de.drhadrian.oStats.stats.TrackingService;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The connection to the oStats website: the publisher, the settings inbox and the login links.
 * Global thread (the {@link #tick()} runs every second there).
 */
public final class Website {

    /** Pause between two login links for the same player. */
    static final long LINK_COOLDOWN = 10_000;

    /** What {@link #link} did. */
    public enum LinkResult { CREATED, OFF, WAIT, NOT_READY }

    private final TrackingService tracking;
    private final WebPublisher publisher;
    private final SettingsInbox inbox;
    private final LongSupplier clock;
    private final Logger logger;
    /** Builds the transport for a website (tests use a fake). */
    private final Function<WebsiteConfig, Transport> transports;
    private volatile WebsiteConfig config = WebsiteConfig.off();
    private volatile @Nullable Signer signer;
    private final Map<UUID, Long> lastLink = new HashMap<>();

    public Website(final TrackingService tracking, final WebPublisher publisher, final SettingsInbox inbox, final LongSupplier clock,
                   final Logger logger, final Function<WebsiteConfig, Transport> transports) {
        this.tracking = tracking;
        this.publisher = publisher;
        this.inbox = inbox;
        this.clock = clock;
        this.logger = logger;
        this.transports = transports;
    }

    public WebsiteConfig config() {
        return this.config;
    }

    public WebPublisher publisher() {
        return this.publisher;
    }

    public SettingsInbox inbox() {
        return this.inbox;
    }

    /** Whether the website is switched on and set up. */
    public boolean active() {
        return this.signer != null;
    }

    /**
     * Applies the {@code website} settings (startup and reload). The same website keeps its state
     * (the next round is a full sync, privacy defaults may have changed); another one starts over.
     */
    public void configure(final WebsiteConfig newConfig) {
        final WebsiteConfig old = this.config;
        this.config = newConfig;
        final boolean same = this.signer != null && newConfig.usable() && newConfig.url().equals(old.url()) && newConfig.secret().equals(old.secret());
        if (same) {
            this.publisher.everything();
            this.publisher.interval(newConfig.publishMinutes());
            this.inbox.interval(newConfig.pollSeconds());
            return;
        }
        this.signer = null;
        this.publisher.connect(null, newConfig.publishMinutes());
        this.inbox.connect(null, newConfig.pollSeconds());
        if (!newConfig.enabled()) {
            return;
        }
        final String missing = newConfig.missing();
        if (missing != null) {
            this.logger.warn("The website is switched on, but " + missing + " in config.yml. It stays off until that is fixed and the"
                + " plugin is reloaded.");
            return;
        }
        this.signer = new Signer(newConfig.secret());
        final Transport transport = this.transports.apply(newConfig);
        this.publisher.connect(transport, newConfig.publishMinutes());
        this.inbox.connect(transport, newConfig.pollSeconds());
        this.logger.info("Publishing the stats to the website at " + newConfig.url() + ".");
    }

    /** Stops talking to the website (disable). */
    public void stop() {
        this.signer = null;
        this.publisher.connect(null, this.config.publishMinutes());
        this.inbox.connect(null, this.config.pollSeconds());
    }

    /** Every second on the global thread. */
    public void tick() {
        if (this.signer == null) {
            return;
        }
        this.publisher.tick();
        this.inbox.tick();
    }

    /**
     * {@code /profile link}: marks the player's account as linked and returns the one-time login
     * address in {@code address[0]}. The account is published right away, so the website knows the
     * player's settings when they open the link.
     */
    public LinkResult link(final UUID player, final String name, final URI[] address) {
        final Signer current = this.signer;
        final URI base = this.config.playerUrl();
        if (current == null || base == null) {
            return LinkResult.OFF;
        }
        final long now = this.clock.getAsLong();
        final Long last = this.lastLink.get(player);
        if (last != null && now - last < LINK_COOLDOWN && now >= last) {
            return LinkResult.WAIT;
        }
        if (!this.tracking.loaded(player)) {
            return LinkResult.NOT_READY;
        }
        final boolean linked = PlayerSettings.linked(this.tracking.settings(player));
        if (!linked && !this.tracking.setSetting(player, PlayerSettings.WEB_LINKED, "true")) {
            return LinkResult.NOT_READY;
        }
        this.lastLink.values().removeIf(at -> now - at >= LINK_COOLDOWN || at > now);
        this.lastLink.put(player, now);
        final String token = current.linkToken(player, name, now, now + Signer.LINK_MINUTES * 60_000L);
        address[0] = URI.create(base + "/login#t=" + token);
        this.publisher.soon();
        return LinkResult.CREATED;
    }

    /** What {@link #unlink} did. */
    public enum UnlinkResult { DONE, NOT_LINKED, NOT_READY }

    /** {@code /profile unlink}: the website forgets the account and logs the player out everywhere. */
    public UnlinkResult unlink(final UUID player) {
        if (!this.tracking.loaded(player)) {
            return UnlinkResult.NOT_READY;
        }
        if (!PlayerSettings.linked(this.tracking.settings(player))) {
            return UnlinkResult.NOT_LINKED;
        }
        if (!this.tracking.setSetting(player, PlayerSettings.WEB_LINKED, "false")) {
            return UnlinkResult.NOT_READY;
        }
        this.publisher.soon();
        return UnlinkResult.DONE;
    }
}
