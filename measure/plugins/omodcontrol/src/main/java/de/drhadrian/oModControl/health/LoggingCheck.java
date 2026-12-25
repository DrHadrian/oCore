package de.drhadrian.oModControl.health;

import de.drhadrian.oModControl.log.LogSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Which logs are written and how long they are kept. */
public final class LoggingCheck implements HealthCheck {

    private final String namespace;
    private final Supplier<LogSettings> settings;

    public LoggingCheck(final String namespace, final Supplier<LogSettings> settings) {
        this.namespace = namespace;
        this.settings = settings;
    }

    @Override
    public String id() {
        return "logging";
    }

    @Override
    public Result run() {
        final LogSettings now = this.settings.get();
        final List<Component> parts = new ArrayList<>();
        if (now.files()) {
            parts.add(Component.translatable(this.namespace + ".status.logging-files"));
        }
        if (now.history()) {
            parts.add(Component.translatable(this.namespace + ".status.logging-history"));
        }
        if (parts.isEmpty()) {
            return Result.warn(Component.translatable(this.namespace + ".status.logging-off"),
                Component.translatable(this.namespace + ".status.logging-off-reason"));
        }
        parts.add(now.keepDays() == 0 ? Component.translatable(this.namespace + ".status.logging-forever")
            : Component.translatable(this.namespace + ".status.logging-days", Argument.string("days", String.valueOf(now.keepDays()))));
        return Result.ok(Component.join(net.kyori.adventure.text.JoinConfiguration.separator(Component.text(" · ")), parts));
    }
}
