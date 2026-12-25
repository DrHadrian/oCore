package de.drhadrian.oStats.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import de.drhadrian.oStats.integration.WebExport;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.StaffActions;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Texts;
import de.drhadrian.oStats.ui.Dialogs;
import de.drhadrian.oStats.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

/**
 * The staff tools: {@code set}, {@code reset}, {@code remove}, {@code import}, {@code export}.
 * {@code set}, {@code reset} and {@code remove} overwrite or delete data, so players confirm in a
 * dialog and the console repeats the command with {@code confirm} (guideline §6). Every executor
 * checks its permission again; the work is done by {@link StaffActions}.
 */
public final class AdminCommands {

    /** Largest value {@code set} takes (in the unit players see). */
    static final double MAX_VALUE = 1_000_000_000_000d;

    private final StaffActions actions;
    private final WebExport web;
    private final TrackingService tracking;
    private final Texts texts;
    private final Dialogs dialogs;
    private final Executor mainThread;
    private final Executor async;
    private final Logger logger;

    /**
     * @param mainThread runs a task on the global thread (Paper: main thread), which owns oStats' state
     * @param async      runs slow work off every game thread
     */
    public AdminCommands(final StaffActions actions, final WebExport web, final TrackingService tracking, final Texts texts, final Dialogs dialogs,
                         final Executor mainThread, final Executor async, final Logger logger) {
        this.async = async;
        this.actions = actions;
        this.web = web;
        this.tracking = tracking;
        this.texts = texts;
        this.dialogs = dialogs;
        this.mainThread = mainThread;
        this.logger = logger;
    }

    private static StatArgument settableStats() {
        return new StatArgument(() -> StatCatalog.all().stream().map(StatCatalog.Definition::key).filter(StaffActions::settable).toList(),
            "ostats.admin.unknown-stat");
    }

    private PlayerArgument player() {
        return new PlayerArgument(this.tracking.known());
    }

    private static KnownPlayer playerOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("player", KnownPlayer.class);
    }

    // ================================================================== tree

    /** The branches of the staff tools. */
    public List<LiteralArgumentBuilder<CommandSourceStack>> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        final List<LiteralArgumentBuilder<CommandSourceStack>> out = new ArrayList<>();
        out.add(Commands.literal("set").requires(src -> Permissions.has(src.getSender(), Permissions.SET))
            .then(Commands.argument("player", this.player())
                .then(Commands.argument("stat", settableStats())
                    .then(Commands.argument("value", DoubleArgumentType.doubleArg(0, MAX_VALUE))
                        .executes(safe.apply(ctx -> this.set(ctx, false)))
                        .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.set(ctx, true))))))));
        out.add(Commands.literal("reset").requires(src -> Permissions.has(src.getSender(), Permissions.RESET))
            .then(Commands.argument("player", this.player())
                .executes(safe.apply(ctx -> this.reset(ctx.getSource().getSender(), playerOf(ctx), false)))
                .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.reset(ctx.getSource().getSender(), playerOf(ctx), true))))
                .then(Commands.argument("stat", settableStats())
                    .executes(safe.apply(ctx -> this.resetStat(ctx, false)))
                    .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.resetStat(ctx, true)))))));
        out.add(Commands.literal("remove").requires(src -> Permissions.has(src.getSender(), Permissions.REMOVE))
            .then(Commands.argument("player", this.player())
                .executes(safe.apply(ctx -> this.remove(ctx.getSource().getSender(), playerOf(ctx), false)))
                .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.remove(ctx.getSource().getSender(), playerOf(ctx), true))))));
        out.add(Commands.literal("import").requires(src -> Permissions.has(src.getSender(), Permissions.IMPORT))
            .executes(safe.apply(ctx -> this.importPlayers(ctx.getSource().getSender()))));
        out.add(Commands.literal("export").requires(src -> Permissions.has(src.getSender(), Permissions.EXPORT))
            .executes(safe.apply(ctx -> this.export(ctx.getSource().getSender(), Period.ALL_TIME)))
            .then(Commands.literal("week").executes(safe.apply(ctx -> this.export(ctx.getSource().getSender(), Period.WEEK))))
            .then(Commands.literal("month").executes(safe.apply(ctx -> this.export(ctx.getSource().getSender(), Period.MONTH))))
            .then(Commands.literal("json").executes(safe.apply(ctx -> this.exportJson(ctx.getSource().getSender())))));
        return out;
    }

    // ================================================================== helpers

    private static String who(final CommandSender sender) {
        return sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
    }

    private boolean allowed(final CommandSender sender, final String permission) {
        if (!Permissions.has(sender, permission)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return true;
    }

    /** False (and the sender is told) when nothing can be written right now. */
    private boolean writable(final CommandSender sender) {
        final StorageManager storage = this.tracking.storage();
        if (storage.state() == StorageManager.State.MIGRATING) {
            Texts.send(sender, Msg.of("ostats.storage.busy"), Sounds.WARN);
            return false;
        }
        if (!storage.writable()) {
            Texts.send(sender, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return false;
        }
        return true;
    }

    /** Asks the sender to confirm: a dialog for players, a repeated command with {@code confirm} for the console. */
    private void confirm(final CommandSender sender, final Component title, final Component body, final Runnable onConfirm) {
        if (sender instanceof final Player player) {
            this.dialogs.confirmDestructive(player, title, body, onConfirm);
        } else {
            sender.sendMessage(body);
            Texts.send(sender, Msg.of("ostats.admin.confirm-console"), null);
        }
    }

    /** Runs {@code reply} on the global thread once {@code future} is done; errors are logged and reported. */
    private <T> void whenDone(final CommandSender sender, final String what, final CompletableFuture<T> future, final BiConsumer<CommandSender, T> reply) {
        future.whenComplete((value, error) -> this.mainThread.execute(() -> {
            if (error != null) {
                this.logger.error("Could not " + what + " for " + who(sender) + ": " + StorageException.reason(error), error);
                Texts.send(sender, Msg.of("ostats.admin.failed", Argument.string("reason", StorageException.reason(error))), Sounds.ERROR);
                return;
            }
            reply.accept(sender, value);
        }));
    }

    private static Component statName(final String stat) {
        return Msg.of("ostats.stat." + stat);
    }

    /** A stored value in the unit players see. */
    private Component value(final CommandSender sender, final String stat, final long stored) {
        final StatCatalog.Definition definition = StatCatalog.get(stat);
        final Locale locale = Texts.localeOf(sender);
        return definition == null ? this.texts.number(stored, locale)
            : this.texts.value(definition.unit(), stored, locale, this.tracking.config().distanceUnit());
    }

    // ================================================================== set

    private int set(final CommandContext<CommandSourceStack> ctx, final boolean confirmed) {
        final CommandSender sender = ctx.getSource().getSender();
        final KnownPlayer target = playerOf(ctx);
        final String stat = ctx.getArgument("stat", String.class);
        final double input = DoubleArgumentType.getDouble(ctx, "value");
        final StatCatalog.Definition definition = StatCatalog.get(stat);
        final long value = definition == null ? Math.round(input) : Math.round(input * Milestone.factor(definition.unit()));
        return this.set(sender, target, stat, value, confirmed);
    }

    private int resetStat(final CommandContext<CommandSourceStack> ctx, final boolean confirmed) {
        return this.set(ctx.getSource().getSender(), playerOf(ctx), ctx.getArgument("stat", String.class), 0, confirmed);
    }

    private int set(final CommandSender sender, final KnownPlayer target, final String stat, final long value, final boolean confirmed) {
        if (!this.allowed(sender, value == 0 ? Permissions.RESET : Permissions.SET) || !this.writable(sender)) {
            return 0;
        }
        if (!confirmed) {
            this.confirm(sender, Msg.of("ostats.admin.set-title", Argument.component("stat", statName(stat))),
                Msg.of("ostats.admin.set-body", Argument.string("player", target.name()), Argument.component("stat", statName(stat)),
                    Argument.component("value", this.value(sender, stat, value))),
                () -> this.set(sender, target, stat, value, true));
            return Command.SINGLE_SUCCESS;
        }
        this.whenDone(sender, "set " + stat + " of " + target.name(), this.actions.set(target.id(), target.name(), stat, value, who(sender)),
            (to, changed) -> Texts.send(to, Msg.of(changed.milestonesTaken().isEmpty() ? "ostats.admin.set" : "ostats.admin.set-milestones",
                Argument.component("stat", statName(stat)), Argument.string("player", target.name()),
                Argument.component("value", this.value(to, stat, value)), Argument.component("old", this.value(to, stat, changed.before())),
                Argument.component("count", this.texts.number(changed.milestonesTaken().size(), Texts.localeOf(to)))), Sounds.SUCCESS));
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== reset and remove

    private int reset(final CommandSender sender, final KnownPlayer target, final boolean confirmed) {
        if (!this.allowed(sender, Permissions.RESET) || !this.writable(sender)) {
            return 0;
        }
        if (!confirmed) {
            this.confirm(sender, Msg.of("ostats.admin.reset-title", Argument.string("player", target.name())),
                Msg.of("ostats.admin.reset-body", Argument.string("player", target.name())),
                () -> this.reset(sender, target, true));
            return Command.SINGLE_SUCCESS;
        }
        this.whenDone(sender, "reset " + target.name(), this.actions.reset(target.id(), target.name(), who(sender)),
            (to, file) -> Texts.send(to, Msg.of("ostats.admin.reset", Argument.string("player", target.name()),
                Argument.string("file", relative(file))), Sounds.SUCCESS));
        return Command.SINGLE_SUCCESS;
    }

    private int remove(final CommandSender sender, final KnownPlayer target, final boolean confirmed) {
        if (!this.allowed(sender, Permissions.REMOVE) || !this.writable(sender)) {
            return 0;
        }
        if (!confirmed) {
            this.confirm(sender, Msg.of("ostats.admin.remove-title", Argument.string("player", target.name())),
                Msg.of("ostats.admin.remove-body", Argument.string("player", target.name())),
                () -> this.remove(sender, target, true));
            return Command.SINGLE_SUCCESS;
        }
        this.whenDone(sender, "remove " + target.name(), this.actions.remove(target.id(), target.name(), who(sender)),
            (to, file) -> Texts.send(to, Msg.of("ostats.admin.removed", Argument.string("player", target.name()),
                Argument.string("file", relative(file))), Sounds.SUCCESS));
        return Command.SINGLE_SUCCESS;
    }

    /** {@code removed/Steve-....yml}: the path inside the plugin folder. */
    private static String relative(final Path file) {
        final Path parent = file.getParent();
        return (parent == null ? "" : parent.getFileName() + "/") + file.getFileName();
    }

    // ================================================================== import and export

    private int importPlayers(final CommandSender sender) {
        if (!this.allowed(sender, Permissions.IMPORT) || !this.writable(sender)) {
            return 0;
        }
        // Reading every player's data file is slow: done in the background, then imported from the global thread.
        CompletableFuture.supplyAsync(this::serverPlayers, this.async).whenComplete((players, error) -> this.mainThread.execute(() -> {
            if (error != null) {
                this.logger.error("Could not read the server's players for " + who(sender) + ": " + StorageException.reason(error), error);
                Texts.send(sender, Msg.of("ostats.admin.failed", Argument.string("reason", StorageException.reason(error))), Sounds.ERROR);
                return;
            }
            this.whenDone(sender, "import players", this.actions.importMissing(players, who(sender)), (to, count) -> {
                if (count == 0) {
                    Texts.send(to, Msg.of("ostats.admin.import-none"), null);
                } else {
                    Texts.send(to, Msg.of("ostats.admin.imported", Argument.component("count", this.texts.number(count, Texts.localeOf(to)))),
                        Sounds.SUCCESS);
                }
            });
        }));
        return Command.SINGLE_SUCCESS;
    }

    /** The players the server knows (from its player data) and oStats doesn't; reads their files, so not on a game thread. */
    private List<StaffActions.ServerPlayer> serverPlayers() {
        final long now = System.currentTimeMillis();
        final List<StaffActions.ServerPlayer> players = new ArrayList<>();
        for (final OfflinePlayer player : Bukkit.getOfflinePlayers()) {
            // Only the players oStats doesn't know are read (reading a stats file costs a little).
            if (this.tracking.known().name(player.getUniqueId()).isPresent() || player.isOnline() || !player.hasPlayedBefore()) {
                continue;
            }
            try {
                final String name = player.getName() == null ? player.getUniqueId().toString().substring(0, 8) : player.getName();
                long lastSeen = player.getLastSeen();
                long firstSeen = player.getFirstPlayed();
                if (firstSeen <= 0 || firstSeen > now) {
                    firstSeen = lastSeen > 0 && lastSeen <= now ? lastSeen : now;
                }
                if (lastSeen <= 0 || lastSeen > now) {
                    lastSeen = firstSeen;
                }
                long ticks;
                try {
                    ticks = Math.max(0, player.getStatistic(Statistic.PLAY_ONE_MINUTE));
                } catch (final RuntimeException e) {
                    this.logger.warn("Could not read the vanilla playtime of " + name + " (" + player.getUniqueId() + "): " + e.getMessage());
                    ticks = 0;
                }
                players.add(new StaffActions.ServerPlayer(player.getUniqueId(), name, firstSeen, lastSeen, ticks * 50));
            } catch (final RuntimeException e) {
                this.logger.warn("Skipping " + player.getUniqueId() + " in the import: " + e.getMessage());
            }
        }
        return players;
    }

    private int export(final CommandSender sender, final Period period) {
        if (!this.allowed(sender, Permissions.EXPORT)) {
            return 0;
        }
        if (this.tracking.storage().locked()) {
            Texts.send(sender, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        Texts.send(sender, Msg.of("ostats.admin.exporting"), null);
        this.whenDone(sender, "export the stats", this.actions.export(period, who(sender)), (to, result) ->
            Texts.send(to, Msg.of("ostats.admin.exported", Argument.component("count", this.texts.number(result.getValue(), Texts.localeOf(to))),
                Argument.string("file", relative(result.getKey()))), Sounds.SUCCESS));
        return Command.SINGLE_SUCCESS;
    }

    private int exportJson(final CommandSender sender) {
        if (!this.allowed(sender, Permissions.EXPORT)) {
            return 0;
        }
        if (this.tracking.storage().locked()) {
            Texts.send(sender, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        Texts.send(sender, Msg.of("ostats.admin.exporting-json"), null);
        this.logger.info(who(sender) + " wrote the JSON files for the website.");
        this.whenDone(sender, "write the JSON files", this.web.export(), (to, folder) ->
            Texts.send(to, Msg.of("ostats.admin.exported-json", Argument.string("folder", "web/v" + WebExport.FORMAT_VERSION + "/")),
                Sounds.SUCCESS));
        return Command.SINGLE_SUCCESS;
    }
}
