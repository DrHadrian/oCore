package de.drhadrian.oPACServerBridge.health;

import de.drhadrian.oPACServerBridge.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns a {@link HealthReport} into the chat lines of the {@code status} command (header, one line
 * per check, summary). Shared class: keep it identical in all plugins.
 */
public final class StatusView {

    private StatusView() {
    }

    public static List<Component> lines(final String namespace, final HealthReport report) {
        final List<Component> lines = new ArrayList<>();
        lines.add(Msg.of(namespace + ".status.header"));
        for (final HealthReport.Entry entry : report.entries()) {
            final HealthCheck.Result result = entry.result();
            final String key = switch (result.state()) {
                case OK -> ".status.line-ok";
                case WARN -> ".status.line-warn";
                case FAIL -> ".status.line-fail";
            };
            lines.add(Msg.of(namespace + key,
                Argument.component("name", Component.translatable(namespace + ".status.check." + entry.id())),
                Argument.component("value", result.value()),
                Argument.component("reason", result.reason() == null ? Component.empty() : result.reason())));
        }
        lines.add(Msg.of(namespace + ".status.summary",
            Argument.string("ok", String.valueOf(report.count(HealthCheck.State.OK))),
            Argument.string("warnings", String.valueOf(report.count(HealthCheck.State.WARN))),
            Argument.string("failed", String.valueOf(report.count(HealthCheck.State.FAIL))),
            Argument.component("duration", Component.translatable(namespace + ".format.millisecond",
                Argument.string("value", String.valueOf(report.duration().toMillis()))))));
        return lines;
    }
}
