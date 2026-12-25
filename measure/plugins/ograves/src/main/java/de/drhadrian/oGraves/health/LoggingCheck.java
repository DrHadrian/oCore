package de.drhadrian.oGraves.health;

import de.drhadrian.oGraves.config.PluginConfig;
import de.drhadrian.oGraves.log.BlockLogs;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.jspecify.annotations.Nullable;

import java.util.function.Supplier;

/**
 * Where grave actions are logged: CoreProtect (when installed and usable), the log files, the grave
 * history, and how long they are kept. Not having CoreProtect is fine; an installed CoreProtect that
 * can't be used is a warning.
 */
public final class LoggingCheck implements HealthCheck {

    private final String namespace;
    private final Supplier<BlockLogs.@Nullable Resolved> current;
    private final Supplier<PluginConfig> config;

    public LoggingCheck(final String namespace, final Supplier<BlockLogs.@Nullable Resolved> current, final Supplier<PluginConfig> config) {
        this.namespace = namespace;
        this.current = current;
        this.config = config;
    }

    @Override
    public String id() {
        return "logging";
    }

    @Override
    public Result run() {
        final PluginConfig config = this.config.get();
        final BlockLogs.Resolved log = this.current.get();
        final BlockLogs.State state = log == null ? BlockLogs.State.MISSING : log.state();
        final String version = log == null || log.version() == null ? "?" : log.version();
        final Component coreProtect = switch (state) {
            case ACTIVE -> this.text("logging-coreprotect", Argument.string("version", version));
            case OFF -> this.text("logging-off");
            case MISSING -> this.text("logging-missing");
            case API_OFF, TOO_OLD, FAILED -> this.text("logging-not-used", Argument.string("version", version));
        };
        final Component value = Component.join(JoinConfiguration.separator(Component.text(" · ")),
            coreProtect,
            this.text(config.logFiles() ? "logging-files-on" : "logging-files-off"),
            this.text(config.logHistory() ? "logging-history-on" : "logging-history-off"),
            config.keepDays() <= 0 ? this.text("logging-kept-forever")
                : this.text("logging-kept-days", Argument.string("days", String.valueOf(config.keepDays()))));
        return switch (state) {
            case ACTIVE, OFF, MISSING -> Result.ok(value);
            case API_OFF -> Result.warn(value, this.text("logging-api-off"));
            case TOO_OLD -> Result.warn(value, this.text("logging-too-old", Argument.string("api", String.valueOf(log.apiVersion())),
                Argument.string("needed", String.valueOf(BlockLogs.minApi()))));
            case FAILED -> Result.warn(value, Component.translatable(this.namespace + ".status.see-log"));
        };
    }

    private Component text(final String key, final net.kyori.adventure.text.ComponentLike... arguments) {
        return Component.translatable(this.namespace + ".status." + key, arguments);
    }
}
