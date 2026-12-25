package de.drhadrian.oNetworkBridge.health;

import de.drhadrian.oNetworkBridge.proxy.Codec;
import de.drhadrian.oNetworkBridge.proxy.ProxyLink;
import de.drhadrian.oNetworkBridge.proxy.RequestAuth;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The link to oNetwork: whether the proxy listens (players carrying the channel), what was sent last,
 * whether signed requests are accepted (never the secret). Warns when requests were refused (and why),
 * and when messages were dropped (malformed, too big, another protocol version, too many).
 */
public final class ProxyCheck implements HealthCheck {

    private final String namespace;
    private final ProxyLink link;
    private final Supplier<RequestAuth> auth;
    private final Supplier<String> secretSource;
    private final IntSupplier online;

    public ProxyCheck(final String namespace, final ProxyLink link, final Supplier<RequestAuth> auth, final Supplier<String> secretSource,
                      final IntSupplier online) {
        this.namespace = namespace;
        this.link = link;
        this.auth = auth;
        this.secretSource = secretSource;
        this.online = online;
    }

    @Override
    public String id() {
        return "proxy";
    }

    @Override
    public Result run() {
        final ProxyLink.Stats stats = this.link.stats();
        final int carriers = this.link.carriers();
        final int online = this.online.getAsInt();
        final String key = online == 0 ? ".status.proxy-nobody" : carriers > 0 ? ".status.proxy-listening" : ".status.proxy-not-listening";
        final Component value = Component.translatable(this.namespace + key,
            Argument.string("players", String.valueOf(carriers)),
            Argument.string("sent", String.valueOf(stats.sent())),
            Argument.string("last", stats.lastSent() == null ? "-" : stats.lastSent()),
            Argument.component("requests", this.requests()));
        final List<Component> problems = new ArrayList<>();
        if (stats.rejected() > 0) {
            final String why = stats.lastRejected() == null ? "invalid" : stats.lastRejected();
            problems.add(Component.translatable(this.namespace + ".status.proxy-refused", Argument.string("count", String.valueOf(stats.rejected())),
                Argument.component("why", Component.translatable(this.namespace + ".status.rejected-" + why))));
        }
        long dropped = stats.rateLimited();
        for (final Map.Entry<Codec.Error, Long> entry : stats.dropped().entrySet()) {
            dropped += entry.getValue();
        }
        if (dropped > 0) {
            problems.add(Component.translatable(this.namespace + ".status.proxy-dropped", Argument.string("count", String.valueOf(dropped)),
                Argument.string("details", details(stats))));
        }
        if (online > 0 && carriers == 0) {
            problems.add(Component.translatable(this.namespace + ".status.proxy-no-carrier"));
        }
        if (problems.isEmpty()) {
            return Result.ok(value);
        }
        return Result.warn(value, Reasons.join(problems, " · "));
    }

    /** "signed (secret from environment)" or "off: no secret": never the secret. */
    private Component requests() {
        final RequestAuth.Off off = this.auth.get().off();
        if (off == null) {
            return Component.translatable(this.namespace + ".status.requests-on", Argument.string("source", this.secretSource.get()));
        }
        return Component.translatable(this.namespace + ".status.requests-off", Argument.component("why",
            Component.translatable(this.namespace + ".status.off-" + off.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'))));
    }

    private static String details(final ProxyLink.Stats stats) {
        final List<String> parts = new ArrayList<>();
        stats.dropped().forEach((error, count) -> {
            if (count > 0) {
                parts.add(error.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + " " + count);
            }
        });
        if (stats.rateLimited() > 0) {
            parts.add("too many " + stats.rateLimited());
        }
        return String.join(", ", parts);
    }
}
