package de.drhadrian.oModControl.health;

import de.drhadrian.oModControl.check.CheckService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.function.LongSupplier;

/**
 * The mod check: how many rules and known files there are, and anything that keeps it from working
 * as configured (storage locked, report-only mode on, Modrinth failing, downloads missing).
 */
public final class ModCheck implements HealthCheck {

    /** A Modrinth failure newer than this is shown. */
    static final long RECENT_MILLIS = 10 * 60_000L;

    private final String namespace;
    private final CheckService service;
    private final LongSupplier clock;

    public ModCheck(final String namespace, final CheckService service, final LongSupplier clock) {
        this.namespace = namespace;
        this.service = service;
        this.clock = clock;
    }

    @Override
    public String id() {
        return "mods";
    }

    @Override
    public Result run() {
        final Component value = Component.translatable(this.namespace + ".status.check-value",
            Argument.string("rules", String.valueOf(this.service.rules().size())),
            Argument.string("files", String.valueOf(this.service.files().knownFiles())));
        if (!this.service.active()) {
            return Result.fail(value, Component.translatable(this.namespace + ".status.check-off"));
        }
        final long failed = this.service.files().lastFailure();
        if (failed > 0 && this.clock.getAsLong() - failed < RECENT_MILLIS) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.check-modrinth",
                Argument.string("reason", this.service.files().lastFailureReason())));
        }
        if (!this.service.installs().lastProblem().isEmpty()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.check-downloads",
                Argument.string("problems", this.service.installs().lastProblem())));
        }
        if (this.service.settings().reportOnly()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.check-report-only"));
        }
        return Result.ok(value);
    }
}
