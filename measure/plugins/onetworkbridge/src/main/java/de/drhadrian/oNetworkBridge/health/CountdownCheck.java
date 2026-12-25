package de.drhadrian.oNetworkBridge.health;

import de.drhadrian.oNetworkBridge.config.BridgeConfig;
import de.drhadrian.oNetworkBridge.countdown.CountdownService;
import de.drhadrian.oNetworkBridge.countdown.EndAction;
import de.drhadrian.oNetworkBridge.text.Format;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The restart countdown: none, running (time left, reason, who started it) or finished. A countdown
 * that finished with {@code at-end: none} long ago and the server still runs means the restart step
 * of the Pelican schedule didn't happen: a warning.
 */
public final class CountdownCheck implements HealthCheck {

    /** How long after the end of a countdown (at-end: none) the missing restart becomes a warning. */
    static final long STUCK_AFTER_MILLIS = Duration.ofMinutes(5).toMillis();

    private final String namespace;
    private final CountdownService countdowns;
    private final Supplier<BridgeConfig> config;
    private final Supplier<Format> format;
    private final LongSupplier millisClock;

    public CountdownCheck(final String namespace, final CountdownService countdowns, final Supplier<BridgeConfig> config,
                          final Supplier<Format> format, final LongSupplier millisClock) {
        this.namespace = namespace;
        this.countdowns = countdowns;
        this.config = config;
        this.format = format;
        this.millisClock = millisClock;
    }

    @Override
    public String id() {
        return "countdown";
    }

    @Override
    public Result run() {
        final CountdownService.Snapshot snapshot = this.countdowns.snapshot();
        final EndAction action = this.config.get().endAction();
        final Component end = Component.translatable(this.namespace + ".status.end-" + action.configName());
        return switch (snapshot.phase()) {
            case IDLE -> Result.ok(Component.translatable(this.namespace + ".status.countdown-idle", Argument.component("end", end)));
            case RUNNING -> Result.ok(Component.translatable(
                this.namespace + (snapshot.reason() == null ? ".status.countdown-running" : ".status.countdown-running-reason"),
                Argument.component("time", this.time(this.countdowns.remaining())),
                Argument.string("actor", snapshot.startedBy()),
                Argument.component("reason", reason(snapshot.reason())),
                Argument.component("end", end)));
            case FINISHED -> {
                final long ago = Math.max(0, this.millisClock.getAsLong() - snapshot.finishedAtMillis());
                final Component value = Component.translatable(this.namespace + ".status.countdown-finished",
                    Argument.component("time", this.time((int) (ago / 1000))), Argument.component("end", end));
                yield action == EndAction.NONE && ago > STUCK_AFTER_MILLIS
                    ? Result.warn(value, Component.translatable(this.namespace + ".status.countdown-stuck"))
                    : Result.ok(value);
            }
        };
    }

    private Component time(final int seconds) {
        return this.format.get().duration(Duration.ofSeconds(seconds), Locale.ENGLISH);
    }

    private static Component reason(final @Nullable String reason) {
        return reason == null ? Component.empty() : Component.text(reason);
    }
}
