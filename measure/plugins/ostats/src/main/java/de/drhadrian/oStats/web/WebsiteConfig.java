package de.drhadrian.oStats.web;

import de.drhadrian.oStats.config.ConfigProblem;
import de.drhadrian.oStats.config.ConfigReader;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The {@code website} section of config.yml.
 *
 * @param enabled         whether the plugin talks to the website at all
 * @param url             where the plugin reaches the website (null when missing or invalid)
 * @param publicUrl       the address players open (login links); {@code url} when not set
 * @param secret          the shared secret (empty: not set yet)
 * @param publishMinutes  how often what changed is sent
 * @param pollSeconds     how often the website is asked for settings changes
 * @param problems        invalid values, for the config check
 */
public record WebsiteConfig(boolean enabled, @Nullable URI url, @Nullable URI publicUrl, String secret, int publishMinutes, int pollSeconds,
                            List<ConfigProblem> problems) {

    public static final int DEFAULT_PUBLISH_MINUTES = 5;
    public static final int DEFAULT_POLL_SECONDS = 10;
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    public WebsiteConfig {
        problems = List.copyOf(problems);
    }

    /** Switched off. */
    public static WebsiteConfig off() {
        return new WebsiteConfig(false, null, null, "", DEFAULT_PUBLISH_MINUTES, DEFAULT_POLL_SECONDS, List.of());
    }

    /** Switched on and complete (an address and a secret long enough). */
    public boolean usable() {
        return this.enabled && this.url != null && this.secret.length() >= Signer.MIN_SECRET;
    }

    /** What is missing before the website can be used (English, for the log and the status), or null. */
    public @Nullable String missing() {
        if (!this.enabled) {
            return null;
        }
        if (this.url == null) {
            return "website.url is not set to a valid address";
        }
        if (this.secret.length() < Signer.MIN_SECRET) {
            return "website.secret needs at least " + Signer.MIN_SECRET + " characters";
        }
        return null;
    }

    /** The address players open: {@code public-url}, else {@code url}. */
    public @Nullable URI playerUrl() {
        return this.publicUrl != null ? this.publicUrl : this.url;
    }

    public static WebsiteConfig load(final ConfigurationSection config, final Logger logger) {
        final ConfigReader r = new ConfigReader(config, logger, "config.yml");
        final boolean enabled = r.bool("website.enabled", false);
        final URI url = address(r, "website.url", true);
        final URI publicUrl = address(r, "website.public-url", false);
        final String secret = r.string("website.secret", "").trim();
        if (!secret.isEmpty() && secret.length() < Signer.MIN_SECRET) {
            r.problem("website.secret", "(" + secret.length() + " characters)", "at least " + Signer.MIN_SECRET + " characters", "(website off)");
        }
        return new WebsiteConfig(enabled, url, publicUrl, secret,
            r.integer("website.publish-minutes", DEFAULT_PUBLISH_MINUTES, 1, 60),
            r.integer("website.poll-seconds", DEFAULT_POLL_SECONDS, 5, 300),
            r.problems());
    }

    /**
     * An https address without query or fragment (http only for this machine, e.g. the website
     * running next to the server). Empty: null. Invalid: reported, null.
     */
    private static @Nullable URI address(final ConfigReader r, final String key, final boolean internal) {
        final String raw = r.string(key, "").trim();
        if (raw.isEmpty()) {
            return null;
        }
        final URI uri = parse(raw, internal);
        if (uri == null) {
            r.problem(key, raw, internal ? "an https:// address (http:// only for localhost)" : "an https:// address", "(not set)");
        }
        return uri;
    }

    /** The address, or null when it isn't one the plugin may use. */
    static @Nullable URI parse(final String raw, final boolean allowLocalHttp) {
        final URI uri;
        try {
            uri = new URI(raw);
        } catch (final URISyntaxException e) {
            return null;
        }
        final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        final String host = uri.getHost();
        if (host == null || host.isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            return null;
        }
        final boolean secure = scheme.equals("https");
        final boolean local = scheme.equals("http") && allowLocalHttp && LOOPBACK.contains(host.toLowerCase(Locale.ROOT));
        if (!secure && !local) {
            return null;
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        try {
            return new URI(scheme, null, host, uri.getPort(), path.isEmpty() ? null : uri.getPath().replaceAll("/+$", ""), null, null);
        } catch (final URISyntaxException e) {
            return null;
        }
    }
}
