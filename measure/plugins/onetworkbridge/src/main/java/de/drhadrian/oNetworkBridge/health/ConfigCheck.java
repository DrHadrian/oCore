package de.drhadrian.oNetworkBridge.health;

import de.drhadrian.oNetworkBridge.config.ConfigProblem;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.List;
import java.util.function.Supplier;

/** Problems found in config.yml on the last load: invalid values, unknown settings, an unreadable file. */
public final class ConfigCheck implements HealthCheck {

    private final String namespace;
    private final Supplier<List<ConfigProblem>> problems;

    public ConfigCheck(final String namespace, final Supplier<List<ConfigProblem>> problems) {
        this.namespace = namespace;
        this.problems = problems;
    }

    @Override
    public String id() {
        return "config";
    }

    @Override
    public Result run() {
        final List<ConfigProblem> found = this.problems.get();
        if (found.isEmpty()) {
            return Result.ok(Component.translatable(this.namespace + ".status.no-problems"));
        }
        final ConfigProblem first = found.getFirst();
        final Component value = Component.translatable(this.namespace + (found.size() == 1 ? ".status.problems-one" : ".status.problems"),
            Argument.string("count", String.valueOf(found.size())));
        final Component reason = Reasons.withMore(this.namespace, first.describe(), found.size() - 1);
        final boolean unreadable = found.stream().anyMatch(p -> p.kind() == ConfigProblem.Kind.UNREADABLE);
        return unreadable ? Result.fail(value, reason) : Result.warn(value, reason);
    }
}
