package de.drhadrian.oPACServerBridge.health;

import de.drhadrian.oPACServerBridge.text.Msg;
import de.drhadrian.oPACServerBridge.text.Palette;
import de.drhadrian.oPACServerBridge.text.Texts;
import de.drhadrian.oPACServerBridge.ui.Sounds;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * Runs the health checks: the fast ones on enable and after a reload (console summary, and the
 * reload reply), all of them for {@code /claims status}. Results are applied on the global thread.
 */
public final class Diagnostics {

    private final Plugin plugin;
    private final String namespace;
    private final String statusCommand;
    private final HealthCheckRunner runner;

    /** @param statusCommand the full status command, e.g. {@code /claims status} (clickable in the reload reply) */
    public Diagnostics(final Plugin plugin, final String namespace, final String statusCommand, final HealthCheckRunner runner) {
        this.plugin = plugin;
        this.namespace = namespace;
        this.statusCommand = statusCommand;
        this.runner = runner;
    }

    public HealthCheckRunner runner() {
        return this.runner;
    }

    /** On enable: fast checks, summary in the console. */
    public CompletableFuture<HealthReport> startup() {
        return this.guard(this.onMain(this.runner.run(false)).thenApply(report -> {
            this.runner.log("Startup checks", report);
            return report;
        }), null);
    }

    /** After a reload: fast checks, summary in the console, and the reply to whoever reloaded. */
    public CompletableFuture<HealthReport> afterReload(final CommandSender sender) {
        return this.guard(this.onMain(this.runner.run(false)).thenApply(report -> {
            this.runner.log("Reload checks", report);
            final int problems = report.problems().size();
            if (problems == 0) {
                Texts.send(sender, Msg.of(this.namespace + ".common.reloaded"), Sounds.SUCCESS);
            } else {
                final Component command = Component.text(this.statusCommand, Palette.PRIMARY)
                    .clickEvent(ClickEvent.runCommand(this.statusCommand))
                    .hoverEvent(HoverEvent.showText(Msg.of(this.namespace + ".common.click-to-run")));
                Texts.send(sender, Msg.of(this.namespace + ".common.reloaded-with-problems",
                    Argument.string("count", String.valueOf(problems)), Argument.component("command", command)), Sounds.WARN);
            }
            return report;
        }), sender);
    }

    /** {@code /claims status}: every check, shown to the sender (plain English lines for the console). */
    public CompletableFuture<HealthReport> status(final CommandSender sender) {
        return this.guard(this.onMain(this.runner.run(true)).thenApply(report -> {
            final boolean console = sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
            for (final Component line : StatusView.lines(this.namespace, report)) {
                if (console) {
                    sender.sendPlainMessage(HealthCheckRunner.plain(line));
                } else {
                    sender.sendMessage(line);
                }
            }
            return report;
        }), sender);
    }

    /** Logs an unexpected error and tells the sender (if any); a cancelled run (plugin disabled) is ignored. */
    private CompletableFuture<HealthReport> guard(final CompletableFuture<HealthReport> future, final @Nullable CommandSender sender) {
        return future.whenComplete((report, error) -> {
            if (error == null || error instanceof CancellationException || error.getCause() instanceof CancellationException) {
                return;
            }
            this.plugin.getSLF4JLogger().error("Running the health checks failed"
                + (sender == null ? "" : " for " + sender.getName()), error);
            if (sender != null) {
                Texts.send(sender, Msg.of(this.namespace + ".common.internal-error"), Sounds.ERROR);
            }
        });
    }

    /** Completes on the global thread (directly if the run already finished there). */
    private CompletableFuture<HealthReport> onMain(final CompletableFuture<HealthReport> run) {
        if (run.isDone()) {
            return run;
        }
        final CompletableFuture<HealthReport> result = new CompletableFuture<>();
        run.whenComplete((report, error) -> {
            if (!this.plugin.isEnabled()) {
                result.cancel(false);
                return;
            }
            // The global thread (Paper: main thread; Folia: global region); the classic scheduler doesn't exist on Folia.
            this.plugin.getServer().getGlobalRegionScheduler().execute(this.plugin, () -> {
                if (error != null) {
                    result.completeExceptionally(error);
                } else {
                    result.complete(report);
                }
            });
        });
        return result;
    }
}
