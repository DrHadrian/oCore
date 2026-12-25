package de.drhadrian.oPACServerBridge.health;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Holds the registered checks and runs them. An exception inside a check counts as a failure and
 * is logged with its stack trace. Shared class: keep it identical in all plugins.
 */
public final class HealthCheckRunner {

    private final String namespace;
    private final Logger logger;
    private final Executor async;
    private final LongSupplier nanoClock;
    private final List<HealthCheck> checks = new ArrayList<>();

    /** @param async runs blocking checks off the game threads (e.g. the server's async scheduler) */
    public HealthCheckRunner(final String namespace, final Logger logger, final Executor async) {
        this(namespace, logger, async, System::nanoTime);
    }

    HealthCheckRunner(final String namespace, final Logger logger, final Executor async, final LongSupplier nanoClock) {
        this.namespace = namespace;
        this.logger = logger;
        this.async = async;
        this.nanoClock = nanoClock;
    }

    public void register(final HealthCheck check) {
        this.checks.add(check);
    }

    public List<HealthCheck> checks() {
        return List.copyOf(this.checks);
    }

    /**
     * Runs the fast checks (or all of them). Non-blocking checks run right away on the calling
     * thread, blocking ones on the async executor. The future may complete on an async thread, so
     * hop back to the global thread before touching the server.
     */
    public CompletableFuture<HealthReport> run(final boolean includeSlow) {
        final long start = this.nanoClock.getAsLong();
        final List<String> ids = new ArrayList<>();
        final List<CompletableFuture<HealthCheck.Result>> results = new ArrayList<>();
        for (final HealthCheck check : this.checks) {
            if (!includeSlow && !check.fast()) {
                continue;
            }
            ids.add(check.id());
            if (check.blocking()) {
                results.add(CompletableFuture.supplyAsync(() -> this.runOne(check), this.async)
                    .exceptionally(e -> this.failed(check, e)));
            } else {
                results.add(CompletableFuture.completedFuture(this.runOne(check)));
            }
        }
        return CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            final List<HealthReport.Entry> entries = new ArrayList<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                entries.add(new HealthReport.Entry(ids.get(i), results.get(i).join()));
            }
            return new HealthReport(entries, Duration.ofNanos(this.nanoClock.getAsLong() - start));
        });
    }

    private HealthCheck.Result runOne(final HealthCheck check) {
        try {
            final HealthCheck.Result result = check.run();
            if (result == null) {
                throw new IllegalStateException("returned no result");
            }
            return result;
        } catch (final Exception | LinkageError e) {
            return this.failed(check, e);
        }
    }

    private HealthCheck.Result failed(final HealthCheck check, final Throwable error) {
        this.logger.error("Health check '" + check.id() + "' failed with an exception", error);
        final String message = error.getMessage();
        return HealthCheck.Result.fail(Component.text(error.getClass().getSimpleName()),
            message == null ? Component.translatable(this.namespace + ".status.see-log") : Component.text(message));
    }

    /**
     * Writes the console summary: one line with the counts, then one line per warning or failure,
     * in plain English.
     */
    public void log(final String label, final HealthReport report) {
        final long warnings = report.count(HealthCheck.State.WARN);
        final long failed = report.count(HealthCheck.State.FAIL);
        final String summary = label + ": " + report.count(HealthCheck.State.OK) + " OK, " + warnings
            + (warnings == 1 ? " warning, " : " warnings, ") + failed + " failed (" + report.duration().toMillis() + " ms)";
        if (warnings == 0 && failed == 0) {
            this.logger.info(summary);
            return;
        }
        this.logger.warn(summary);
        for (final HealthReport.Entry entry : report.problems()) {
            final HealthCheck.Result result = entry.result();
            final String line = "  " + result.state() + " " + plain(Component.translatable(this.namespace + ".status.check." + entry.id()))
                + ": " + plain(result.value()) + (result.reason() == null ? "" : " - " + plain(result.reason()));
            if (result.state() == HealthCheck.State.FAIL) {
                this.logger.error(line);
            } else {
                this.logger.warn(line);
            }
        }
    }

    /** Renders a component as English plain text for the console. */
    public static String plain(final Component component) {
        return PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(component, Locale.ENGLISH));
    }
}
