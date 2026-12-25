package de.drhadrian.oStats.health;

import de.drhadrian.oStats.web.Website;
import de.drhadrian.oStats.web.WebsiteConfig;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.net.URI;
import java.util.function.Supplier;

/**
 * The website connection: off, not set up (what is missing), connecting, up to date (and how many
 * players wait to be sent), or the reason the last update or settings check failed.
 */
public final class WebsiteCheck implements HealthCheck {

    private final String namespace;
    private final Supplier<Website> website;

    public WebsiteCheck(final String namespace, final Supplier<Website> website) {
        this.namespace = namespace;
        this.website = website;
    }

    @Override
    public String id() {
        return "website";
    }

    private Component key(final String key, final net.kyori.adventure.text.ComponentLike... args) {
        return Component.translatable(this.namespace + ".status." + key, args);
    }

    @Override
    public Result run() {
        final Website site = this.website.get();
        final WebsiteConfig config = site.config();
        if (!config.enabled()) {
            return Result.ok(this.key("website-off"));
        }
        if (!site.active()) {
            final URI url = config.url();
            return Result.warn(this.key("website-not-set-up"),
                this.key(url == null ? "website-no-url" : "website-no-secret"));
        }
        final URI url = config.url();
        final String host = url == null ? "?" : url.getHost();
        final var status = site.publisher().status();
        final String publishError = status.lastError();
        final String pollError = site.inbox().lastError();
        if (!publishError.isEmpty() || !pollError.isEmpty()) {
            return Result.warn(this.key("website-value", Argument.string("host", host)),
                this.key("website-failing", Argument.string("reason", publishError.isEmpty() ? pollError : publishError)));
        }
        if (status.lastSuccess() == 0) {
            return Result.ok(this.key("website-connecting", Argument.string("host", host)));
        }
        final int waiting = site.publisher().waiting();
        return Result.ok(waiting == 0 ? this.key("website-value", Argument.string("host", host))
            : this.key("website-waiting", Argument.string("host", host), Argument.string("count", String.valueOf(waiting))));
    }
}
