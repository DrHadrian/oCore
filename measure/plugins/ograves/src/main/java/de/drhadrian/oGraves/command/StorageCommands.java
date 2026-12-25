package de.drhadrian.oGraves.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oGraves.Main;
import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.storage.StorageBackend;
import de.drhadrian.oGraves.storage.StorageBackends;
import de.drhadrian.oGraves.storage.StorageException;
import de.drhadrian.oGraves.storage.StorageManager;
import de.drhadrian.oGraves.storage.StorageMigrator;
import de.drhadrian.oGraves.storage.StorageSettings;
import de.drhadrian.oGraves.storage.StorageType;
import de.drhadrian.oGraves.text.Format;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Palette;
import de.drhadrian.oGraves.text.Texts;
import de.drhadrian.oGraves.ui.GraveDialogs;
import de.drhadrian.oGraves.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * {@code storage migrate <from> <to> [confirm]}: copies all data between two backends, verifies it,
 * and offers to switch (guideline §10.2). Validation, confirmation and messages run on the main
 * thread; opening, copying and verifying run on a migration thread.
 */
public final class StorageCommands {

    private static final long PROGRESS_INTERVAL_MILLIS = 3_000;
    private static final ClickCallback.Options SWITCH_CLICK = ClickCallback.Options.builder()
        .uses(1).lifetime(Duration.ofMinutes(10)).build();

    private final Main plugin;
    private final StorageManager storage;
    private final GraveService service;
    /** Runs tasks on the global thread (Paper: main thread), which owns the migration state. */
    private final Threads threads;
    private final GraveDialogs dialogs;
    private final Format format;
    private final StorageMigrator migrator;
    /** Global thread only: a migration is being prepared or running. */
    private boolean busy;
    private volatile boolean cancelled;
    private @Nullable CompletableFuture<?> running;

    public StorageCommands(final Main plugin, final StorageManager storage, final GraveService service, final GraveDialogs dialogs,
                           final Format format) {
        this.plugin = plugin;
        this.storage = storage;
        this.service = service;
        this.threads = service.threads();
        this.dialogs = dialogs;
        this.format = format;
        this.migrator = new StorageMigrator(plugin.getSLF4JLogger());
    }

    /** The {@code storage} branch of the command tree. */
    public LiteralArgumentBuilder<CommandSourceStack> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return Commands.literal("storage")
            .requires(source -> Permissions.has(source.getSender(), Permissions.STORAGE))
            .then(Commands.literal("migrate")
                .then(Commands.argument("from", new StorageTypeArgument())
                    .then(Commands.argument("to", new StorageTypeArgument())
                        .executes(safe.apply(ctx -> this.migrate(ctx.getSource().getSender(),
                            ctx.getArgument("from", StorageType.class), ctx.getArgument("to", StorageType.class), false)))
                        .then(Commands.literal("confirm")
                            .executes(safe.apply(ctx -> this.migrate(ctx.getSource().getSender(),
                                ctx.getArgument("from", StorageType.class), ctx.getArgument("to", StorageType.class), true)))))));
    }

    private static Locale localeOf(final CommandSender sender) {
        return sender instanceof final Player player ? player.locale() : Locale.ENGLISH;
    }

    private static void send(final CommandSender sender, final Component message, final @Nullable Sound sound) {
        Texts.send(sender, message, sound);
    }

    private static Component typeName(final StorageType type) {
        return Component.text(type.displayName());
    }

    /**
     * Validates, then opens both sides off the game threads; asks for confirmation if the target has
     * data. Runs on the global thread (a player's command arrives on their region's thread on Folia).
     */
    public int migrate(final CommandSender sender, final StorageType from, final StorageType to, final boolean confirmed) {
        if (!Bukkit.isGlobalTickThread()) {
            this.threads.onGlobal(() -> this.migrate(sender, from, to, confirmed));
            return Command.SINGLE_SUCCESS;
        }
        if (!Permissions.has(sender, Permissions.STORAGE)) {
            send(sender, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (from == to) {
            send(sender, Msg.of("ograves.storage.same-type"), Sounds.ERROR);
            return 0;
        }
        final StorageSettings settings = this.storage.settings();
        if (settings == null) {
            send(sender, Msg.of("ograves.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        for (final StorageType type : new StorageType[]{from, to}) {
            if (!settings.configured(type)) {
                send(sender, Msg.of("ograves.storage.not-configured", Argument.component("type", typeName(type))), Sounds.ERROR);
                return 0;
            }
        }
        if (this.busy || this.storage.state() == StorageManager.State.MIGRATING) {
            send(sender, Msg.of("ograves.storage.already-running"), Sounds.ERROR);
            return 0;
        }
        if (this.storage.reopening()) {
            send(sender, Msg.of("ograves.storage.reconnecting"), Sounds.WARN);
            return 0;
        }
        this.busy = true;
        this.cancelled = false;
        final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "oGraves-Migration");
            t.setDaemon(true);
            return t;
        });
        final StorageBackend source = StorageBackends.create(from, settings.withType(from), this.plugin.getSLF4JLogger(), true);
        final StorageBackend target = StorageBackends.create(to, settings.withType(to), this.plugin.getSLF4JLogger(), false);
        this.running = CompletableFuture.supplyAsync(() -> {
            source.open().join();
            target.open().join();
            return target.countAll().join();
        }, thread).whenComplete((existing, error) -> {
            if (!this.plugin.isEnabled()) {
                closeAll(source, target, thread);
                return;
            }
            this.threads.global().execute(() -> this.opened(sender, from, to, confirmed, source, target, thread, existing, error));
        });
        return Command.SINGLE_SUCCESS;
    }

    private void opened(final CommandSender sender, final StorageType from, final StorageType to, final boolean confirmed,
                        final StorageBackend source, final StorageBackend target, final ExecutorService thread,
                        final @Nullable Long existing, final @Nullable Throwable error) {
        if (error != null || existing == null) {
            closeAll(source, target, thread);
            this.busy = false;
            this.failed(sender, to, error == null ? new StorageException("could not count the target data") : error);
        } else if (this.storage.reopening()) {
            // A reload started reconnecting while the backends were opened: the copy must not start under it.
            closeAll(source, target, thread);
            this.busy = false;
            send(sender, Msg.of("ograves.storage.reconnecting"), Sounds.WARN);
        } else if (existing > 0 && !confirmed) {
            closeAll(source, target, thread);
            this.busy = false;
            this.askToConfirm(sender, from, to, existing);
        } else {
            this.start(sender, from, to, source, target, thread);
        }
    }

    private void askToConfirm(final CommandSender sender, final StorageType from, final StorageType to, final long existing) {
        final Component body = Msg.of("ograves.storage.confirm-body",
            Argument.component("to", typeName(to)),
            Argument.component("count", this.format.integer(existing, localeOf(sender))),
            Argument.component("from", typeName(from)));
        if (sender instanceof final Player player) {
            this.dialogs.confirmDestructive(player, Msg.of("ograves.storage.confirm-title"), body,
                () -> this.migrate(player, from, to, true));
        } else {
            sender.sendMessage(body);
            sender.sendMessage(Msg.of("ograves.storage.confirm-console"));
        }
    }

    private void start(final CommandSender sender, final StorageType from, final StorageType to,
                       final StorageBackend source, final StorageBackend target, final ExecutorService thread) {
        // Freeze writes: nothing may change while the data is copied (reads keep working).
        final boolean froze = this.storage.freeze();
        this.dialogs.open().closeAll();
        this.service.menus().closeEverything();
        final @Nullable StorageBackend active = this.storage.locked() ? null : this.storage.backend();
        final StorageType activeType = active == null ? null : active.type();
        send(sender, Msg.of("ograves.storage.started", Argument.component("from", typeName(from)), Argument.component("to", typeName(to))), null);
        this.plugin.getSLF4JLogger().info(sender.getName() + " started a storage migration from " + from.displayName() + " to " + to.displayName() + ".");

        final long[] lastProgress = {System.currentTimeMillis()};
        this.running = CompletableFuture.supplyAsync(() -> {
            try {
                if (active != null) {
                    active.flush().join(); // everything queued before the freeze is written
                }
                return this.migrator.migrate(source, target, (done, total) -> {
                    final long now = System.currentTimeMillis();
                    if (now - lastProgress[0] >= PROGRESS_INTERVAL_MILLIS) {
                        lastProgress[0] = now;
                        this.threads.global().execute(() -> send(sender, Msg.of("ograves.storage.progress",
                            Argument.component("done", this.format.integer(done, localeOf(sender))),
                            Argument.component("total", this.format.integer(total, localeOf(sender)))), null));
                    }
                }, () -> this.cancelled);
            } catch (final StorageException e) {
                throw new java.util.concurrent.CompletionException(e);
            } finally {
                source.close();
                target.close();
            }
        }, thread).whenComplete((result, error) -> {
            thread.shutdown();
            if (!this.plugin.isEnabled()) {
                return; // server stopping: the target was rolled back, nothing else to do
            }
            this.threads.global().execute(() -> {
                this.busy = false;
                if (froze) {
                    this.storage.unfreeze();
                }
                if (error != null) {
                    this.failed(sender, to, error);
                    return;
                }
                this.plugin.getSLF4JLogger().info("Storage migration " + from.displayName() + " -> " + to.displayName() + " finished: "
                    + result.total() + " records copied and verified ("
                    + result.counts().entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining(", "))
                    + ") in " + result.duration().toMillis() + " ms. Old target data: " + result.backup() + ".");
                Component switchButton = Component.empty();
                if (to == activeType) {
                    // The active backend's data was replaced underneath it: load it fresh.
                    this.plugin.reloadStorage(true);
                } else {
                    switchButton = Msg.of("ograves.storage.switch-now", Argument.component("to", typeName(to)))
                        .color(Palette.PRIMARY)
                        .hoverEvent(HoverEvent.showText(Msg.of("ograves.storage.click-to-switch")))
                        // Callbacks come on the clicker's thread (Folia): switching and reloading run on the global thread.
                        .clickEvent(ClickEvent.callback(audience -> this.threads.onGlobal(() -> this.switchTo(audience, to)), SWITCH_CLICK));
                }
                send(sender, Msg.of("ograves.storage.finished",
                    Argument.component("count", this.format.integer(result.total(), localeOf(sender))),
                    Argument.component("switch", switchButton)), Sounds.SUCCESS);
            });
        });
    }

    private void failed(final CommandSender sender, final StorageType to, final Throwable error) {
        final String reason = StorageException.reason(error);
        final StorageSettings settings = this.storage.settings();
        final StorageType stillUsing = settings == null ? to : settings.type();
        this.plugin.getSLF4JLogger().error("Storage migration to " + to.displayName() + " failed: " + reason
            + ". The target was rolled back; the source was not changed.", error);
        send(sender, Msg.of("ograves.storage.failed", Argument.string("reason", reason), Argument.component("from", typeName(stillUsing))),
            Sounds.ERROR);
    }

    /** The "switch now" button: sets storage.type in config.yml (comments are kept) and reloads. */
    private void switchTo(final Audience clicker, final StorageType to) {
        if (!(clicker instanceof final CommandSender sender) || !Permissions.has(sender, Permissions.STORAGE)) {
            if (clicker instanceof final CommandSender who) {
                Texts.send(who, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            } else {
                clicker.sendMessage(Msg.of("ograves.common.no-permission"));
            }
            return;
        }
        if (this.busy || this.storage.state() == StorageManager.State.MIGRATING) {
            send(sender, Msg.of("ograves.storage.already-running"), Sounds.ERROR);
            return;
        }
        if (this.storage.reopening()) {
            send(sender, Msg.of("ograves.storage.reconnecting"), Sounds.WARN);
            return;
        }
        try {
            this.plugin.configFile().set("storage.type", to.configName());
        } catch (final IOException | InvalidConfigurationException e) {
            // Never overwrite a config.yml that can't be read: the admin switches by hand after fixing it.
            this.plugin.getSLF4JLogger().error("Could not set storage.type to " + to.configName() + " in config.yml", e);
            send(sender, Msg.of("ograves.common.internal-error"), Sounds.ERROR);
            return;
        }
        // The answer waits until the new storage is connected (or failed); the game threads don't.
        this.plugin.reload().thenRun(() -> {
            if (this.storage.locked()) {
                this.service.checkWritable(sender); // explains that the storage is unavailable
                return;
            }
            this.plugin.getSLF4JLogger().info(sender.getName() + " switched the storage to " + to.displayName() + ".");
            send(sender, Msg.of("ograves.storage.switched", Argument.component("type", typeName(to))), Sounds.SUCCESS);
        });
    }

    /** On disable: stops a running migration (the target is rolled back) and waits for it briefly. */
    public void cancelRunning() {
        this.cancelled = true;
        final CompletableFuture<?> current = this.running;
        if (current != null && !current.isDone()) {
            try {
                current.get(20, TimeUnit.SECONDS);
            } catch (final Exception ignored) {
                // it failed or is cancelled; either way the target was rolled back
            }
        }
    }

    private static void closeAll(final StorageBackend source, final StorageBackend target, final ExecutorService thread) {
        source.close();
        target.close();
        thread.shutdown();
    }
}
