package de.drhadrian.oStats.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oStats.Main;
import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.PlayerView;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.StatKeys;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.SessionRecord;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Palette;
import de.drhadrian.oStats.text.Texts;
import de.drhadrian.oStats.ui.ProfileMenus;
import de.drhadrian.oStats.ui.Sounds;
import de.drhadrian.oStats.web.Website;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * {@code /profile}: one Brigadier tree. Every node checks its permission ({@link Permissions}), so
 * players only see what they may use; the executor checks again before acting. Nodes that act as a
 * player read the player from the executor, so {@code /execute as} works.
 *
 * <p>Stats are read from the storage off the game threads; the reply is sent on the global thread once
 * they are there.
 */
@SuppressWarnings("UnstableApiUsage")
public final class ProfileCommand {

    public static final String ROOT = "profile";
    static final int PAGE_SIZE = 10;
    /** Places of a leaderboard shown in chat. */
    static final int CHAT_TOP = 10;

    private final Main plugin;
    private final TrackingService tracking;
    private final Leaderboards boards;
    private final Texts texts;
    private final StorageCommands storage;
    private final AdminCommands admin;
    private final ProfileMenus menus;
    private final Executor mainThread;
    private final Threads threads;
    private final Website website;

    public ProfileCommand(final Main plugin, final TrackingService tracking, final Leaderboards boards, final Texts texts,
                          final StorageCommands storage, final AdminCommands admin, final ProfileMenus menus, final Executor mainThread,
                          final Threads threads, final Website website) {
        this.threads = threads;
        this.website = website;
        this.plugin = plugin;
        this.tracking = tracking;
        this.boards = boards;
        this.texts = texts;
        this.storage = storage;
        this.admin = admin;
        this.menus = menus;
        this.mainThread = mainThread;
    }

    // ================================================================== tree

    public LiteralCommandNode<CommandSourceStack> build() {
        final LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(ROOT)
            .requires(src -> Permissions.any(src.getSender()))
            .executes(this.safe(this::root))
            .then(this.player().requires(src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.OTHERS))
                .executes(this.safe(ctx -> this.openOther(ctx, playerOf(ctx)))))
            .then(Commands.literal("help").requires(has(Permissions.HELP))
                .executes(this.safe(ctx -> this.help(ctx.getSource().getSender()))))
            .then(Commands.literal("info").requires(has(Permissions.INFO))
                .executes(this.safe(ctx -> this.about(ctx.getSource().getSender()))))
            .then(Commands.literal("playtime")
                .requires(src -> (src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.PLAYTIME))
                    || Permissions.has(src.getSender(), Permissions.OTHERS))
                .executes(this.safe(this::ownPlaytime))
                .then(this.player().requires(has(Permissions.OTHERS))
                    .executes(this.safe(ctx -> this.playtime(ctx.getSource(), playerOf(ctx))))))
            .then(Commands.literal("top").requires(has(Permissions.TOP))
                .then(Commands.argument("stat", StatArgument.boards(this.boards))
                    .executes(this.safe(ctx -> this.top(ctx, Period.ALL_TIME)))
                    .then(Commands.literal("week").executes(this.safe(ctx -> this.top(ctx, Period.WEEK))))
                    .then(Commands.literal("month").executes(this.safe(ctx -> this.top(ctx, Period.MONTH))))))
            .then(Commands.literal("compare")
                .requires(src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.COMPARE))
                .then(this.player().executes(this.safe(ctx -> this.compare(ctx, playerOf(ctx))))))
            .then(Commands.literal("link")
                .requires(src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.LINK))
                .executes(this.safe(this::link)))
            .then(Commands.literal("unlink")
                .requires(src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.LINK))
                .executes(this.safe(this::unlink)))
            .then(Commands.literal("inspect").requires(has(Permissions.INSPECT))
                .then(this.player()
                    .executes(this.safe(ctx -> this.inspect(ctx.getSource().getSender(), playerOf(ctx), 1)))
                    .then(Commands.argument("page", IntegerArgumentType.integer(1, 10_000))
                        .executes(this.safe(ctx -> this.inspect(ctx.getSource().getSender(), playerOf(ctx),
                            IntegerArgumentType.getInteger(ctx, "page")))))))
            .then(Commands.literal("exclude").requires(has(Permissions.EXCLUDE))
                .then(this.player().executes(this.safe(ctx -> this.exclude(ctx.getSource().getSender(), playerOf(ctx), true)))))
            .then(Commands.literal("include").requires(has(Permissions.EXCLUDE))
                .then(this.player().executes(this.safe(ctx -> this.exclude(ctx.getSource().getSender(), playerOf(ctx), false)))))
            .then(Commands.literal("version").requires(has(Permissions.VERSION))
                .executes(this.safe(ctx -> this.version(ctx.getSource().getSender()))))
            .then(Commands.literal("reload").requires(has(Permissions.RELOAD))
                .executes(this.safe(ctx -> this.plugin.reload(ctx.getSource().getSender()) ? Command.SINGLE_SUCCESS : 0)))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .then(this.storage.tree(this::safe));
        for (final LiteralArgumentBuilder<CommandSourceStack> branch : this.admin.tree(this::safe)) {
            root.then(branch);
        }
        return root.build();
    }

    /**
     * Every executor goes through this: it runs on the global thread, which owns oStats' state (Paper:
     * the global thread, so right away; Folia runs a player's command on their region's thread, so it
     * is handed over to the next tick). Unexpected errors are logged with context, the sender gets a
     * short message.
     */
    private Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        final SafeCommand.ErrorHandler<CommandSourceStack> onError = (source, input, error) -> {
            final CommandSender sender = source.getSender();
            this.plugin.getSLF4JLogger().error("Error while running '/" + input + "' for " + who(sender), error);
            Texts.send(sender, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
        };
        final Command<CommandSourceStack> wrapped = SafeCommand.wrap(command, onError);
        return ctx -> {
            if (Bukkit.isGlobalTickThread()) {
                return wrapped.run(ctx);
            }
            this.threads.global().execute(() -> {
                try {
                    wrapped.run(ctx);
                } catch (final com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                    onError.handle(ctx.getSource(), ctx.getInput(), new IllegalStateException(e.getMessage(), e));
                }
            });
            return Command.SINGLE_SUCCESS;
        };
    }

    private static String who(final CommandSender sender) {
        return sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
    }

    // ================================================================== argument helpers

    private static Predicate<CommandSourceStack> has(final String permission) {
        return src -> Permissions.has(src.getSender(), permission);
    }

    private RequiredArgumentBuilder<CommandSourceStack, KnownPlayer> player() {
        return Commands.argument("player", new PlayerArgument(this.tracking.known()));
    }

    private static KnownPlayer playerOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("player", KnownPlayer.class);
    }

    /** Clickable text in primary with a hover saying what the click does (guideline §6). */
    private static Component clickable(final String text, final ClickEvent<?> click, final String hoverKey) {
        return Component.text(text, Palette.PRIMARY).clickEvent(click).hoverEvent(HoverEvent.showText(Msg.of(hoverKey)));
    }

    /**
     * Runs {@code reply} on the global thread once {@code future} is done. A storage error is logged
     * with context and the sender gets {@code internal-error}.
     */
    private <T> void whenReady(final CommandSender sender, final String what, final CompletableFuture<T> future,
                               final BiConsumer<CommandSender, T> reply) {
        future.whenComplete((value, error) -> this.mainThread.execute(() -> {
            if (sender instanceof final Player player && !player.isOnline()) {
                return;
            }
            if (error != null) {
                this.plugin.getSLF4JLogger().error("Could not " + what + " for " + who(sender) + ": " + StorageException.reason(error), error);
                Texts.send(sender, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
                return;
            }
            try {
                reply.accept(sender, value);
            } catch (final RuntimeException e) {
                this.plugin.getSLF4JLogger().error("Error while showing the result of '" + what + "' to " + who(sender), e);
                Texts.send(sender, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
            }
        }));
    }

    /** False (and the sender is told) when stats can't be read right now. */
    private boolean readable(final CommandSender sender) {
        if (this.tracking.storage().state() == StorageManager.State.LOCKED) {
            Texts.send(sender, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return false;
        }
        return true;
    }

    // ================================================================== help, info, version, status

    private record HelpEntry(String usage, String description, String permission) {
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("", "profile", Permissions.PROFILE),
        new HelpEntry("<player>", "profile-others", Permissions.OTHERS),
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("playtime", "playtime", Permissions.PLAYTIME),
        new HelpEntry("playtime <player>", "playtime-others", Permissions.OTHERS),
        new HelpEntry("top <stat> [week|month]", "top", Permissions.TOP),
        new HelpEntry("compare <player>", "compare", Permissions.COMPARE),
        new HelpEntry("link", "link", Permissions.LINK),
        new HelpEntry("unlink", "unlink", Permissions.LINK),
        new HelpEntry("inspect <player> [page]", "inspect", Permissions.INSPECT),
        new HelpEntry("exclude <player>", "exclude", Permissions.EXCLUDE),
        new HelpEntry("include <player>", "include", Permissions.EXCLUDE),
        new HelpEntry("set <player> <stat> <value>", "set", Permissions.SET),
        new HelpEntry("reset <player> [stat]", "reset", Permissions.RESET),
        new HelpEntry("remove <player>", "remove", Permissions.REMOVE),
        new HelpEntry("import", "import", Permissions.IMPORT),
        new HelpEntry("export [week|month]", "export", Permissions.EXPORT),
        new HelpEntry("export json", "export-json", Permissions.EXPORT),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS),
        new HelpEntry("storage migrate <from> <to>", "storage", Permissions.STORAGE));

    /**
     * {@code /profile} without arguments: a player with {@code ostats.command.profile} gets their
     * profile GUI (the team's exception to "root = help"); everyone else, the console included, gets
     * the help list, with the same permission check as {@code help}.
     */
    private int root(final CommandContext<CommandSourceStack> ctx) {
        final CommandSender sender = ctx.getSource().getSender();
        if (ctx.getSource().getExecutor() instanceof final Player player && Permissions.has(sender, Permissions.PROFILE)) {
            this.menus.open(player, new KnownPlayer(player.getUniqueId(), player.getName()));
            return Command.SINGLE_SUCCESS;
        }
        return this.helpOrDeny(sender);
    }

    /** {@code /profile <player>}: the player's profile GUI for the executing player. */
    private int openOther(final CommandContext<CommandSourceStack> ctx, final KnownPlayer target) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player viewer)) {
            Texts.send(sender, Msg.of("ostats.common.player-only"), Sounds.ERROR);
            return 0;
        }
        final boolean own = viewer.getUniqueId().equals(target.id());
        if (!Permissions.has(sender, own ? Permissions.PROFILE : Permissions.OTHERS)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        this.menus.open(viewer, target);
        return Command.SINGLE_SUCCESS;
    }

    /** The help list, with the same permission check as {@code help}. */
    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    private int help(final CommandSender sender) {
        sender.sendMessage(Msg.of("ostats.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (!Permissions.has(sender, entry.permission())) {
                continue;
            }
            final String usage = entry.usage();
            final int angle = usage.indexOf(" <");
            final int square = usage.indexOf(" [");
            final int argsAt = usage.startsWith("<") || usage.startsWith("[") ? 0
                : angle >= 0 && (square < 0 || angle < square) ? angle : square >= 0 ? square : usage.length();
            final String full = usage.isEmpty() ? "/" + ROOT : "/" + ROOT + " " + usage;
            final String insert = usage.isEmpty() ? "/" + ROOT
                : argsAt == 0 ? "/" + ROOT + " "
                : "/" + ROOT + " " + usage.substring(0, argsAt) + (argsAt < usage.length() ? " " : "");
            final Component command = clickable(full, ClickEvent.suggestCommand(insert), "ostats.common.click-to-insert");
            sender.sendMessage(Msg.of("ostats.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("ostats.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== website

    /** {@code /profile link}: a one-time login link for the website, only shown to the player. */
    private int link(final CommandContext<CommandSourceStack> ctx) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player)) {
            Texts.send(sender, Msg.of("ostats.common.player-only"), Sounds.ERROR);
            return 0;
        }
        if (!Permissions.has(sender, Permissions.LINK)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (!this.tracking.storage().writable()) {
            final boolean busy = this.tracking.storage().state() == StorageManager.State.MIGRATING;
            Texts.send(player, Msg.of(busy ? "ostats.storage.busy" : "ostats.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
            return 0;
        }
        final java.net.URI[] address = new java.net.URI[1];
        switch (this.website.link(player.getUniqueId(), player.getName(), address)) {
            case OFF -> {
                Texts.send(player, Msg.of("ostats.website.not-set-up"), Sounds.ERROR);
                return 0;
            }
            case WAIT -> {
                Texts.send(player, Msg.of("ostats.website.wait"), Sounds.WARN);
                return 0;
            }
            case NOT_READY -> {
                Texts.send(player, Msg.of("ostats.website.loading"), Sounds.WARN);
                return 0;
            }
            case CREATED -> {
                final Component button = Component.translatable("ostats.website.link-button", Palette.PRIMARY)
                    .clickEvent(ClickEvent.openUrl(address[0].toString()))
                    .hoverEvent(HoverEvent.showText(Msg.of("ostats.website.link-hover")));
                Texts.send(player, Msg.of("ostats.website.link", Argument.component("link", button),
                    Argument.string("minutes", String.valueOf(de.drhadrian.oStats.web.Signer.LINK_MINUTES))), Sounds.SUCCESS);
                return Command.SINGLE_SUCCESS;
            }
            default -> throw new IllegalStateException();
        }
    }

    /** {@code /profile unlink}: the website forgets the account and logs the player out everywhere. */
    private int unlink(final CommandContext<CommandSourceStack> ctx) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player)) {
            Texts.send(sender, Msg.of("ostats.common.player-only"), Sounds.ERROR);
            return 0;
        }
        if (!Permissions.has(sender, Permissions.LINK)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (!this.tracking.storage().writable()) {
            final boolean busy = this.tracking.storage().state() == StorageManager.State.MIGRATING;
            Texts.send(player, Msg.of(busy ? "ostats.storage.busy" : "ostats.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
            return 0;
        }
        return switch (this.website.unlink(player.getUniqueId())) {
            case DONE -> {
                Texts.send(player, Msg.of("ostats.website.unlinked"), Sounds.SUCCESS);
                yield Command.SINGLE_SUCCESS;
            }
            case NOT_LINKED -> {
                Texts.send(player, Msg.of("ostats.website.not-linked"), Sounds.WARN);
                yield 0;
            }
            case NOT_READY -> {
                Texts.send(player, Msg.of("ostats.website.loading"), Sounds.WARN);
                yield 0;
            }
        };
    }

    private String authors() {
        final List<String> authors = this.plugin.getPluginMeta().getAuthors();
        return authors == null ? "" : String.join(", ", authors);
    }

    /** What the plugin does, then version and authors (read from plugin.yml, never hardcoded). */
    private int about(final CommandSender sender) {
        sender.sendMessage(Msg.of("ostats.about.line-1"));
        sender.sendMessage(Msg.of("ostats.about.line-2"));
        sender.sendMessage(Msg.of("ostats.common.info-footer", Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        sender.sendMessage(Msg.of("ostats.common.version", Argument.string("plugin", this.plugin.getPluginMeta().getName()),
            Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    /** Runs every health check (storage ones off the game threads) and shows the result. */
    private int status(final CommandSender sender) {
        this.plugin.diagnostics().status(sender);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== playtime

    private int ownPlaytime(final CommandContext<CommandSourceStack> ctx) {
        final CommandSender sender = ctx.getSource().getSender();
        final Entity executor = ctx.getSource().getExecutor();
        if (!(executor instanceof final Player player)) {
            Texts.send(sender, Msg.of("ostats.common.player-only"), Sounds.ERROR);
            return 0;
        }
        if (!Permissions.has(sender, Permissions.PLAYTIME)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.show(sender, new KnownPlayer(player.getUniqueId(), player.getName()), true);
    }

    private int playtime(final CommandSourceStack source, final KnownPlayer target) {
        final CommandSender sender = source.getSender();
        final boolean self = source.getExecutor() instanceof final Player player && player.getUniqueId().equals(target.id());
        if (!Permissions.has(sender, self ? Permissions.PLAYTIME : Permissions.OTHERS)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.show(sender, target, self);
    }

    private int show(final CommandSender sender, final KnownPlayer target, final boolean self) {
        if (!this.readable(sender)) {
            return 0;
        }
        this.whenReady(sender, "show the playtime of " + target.name(), this.tracking.view(target.id()), (to, view) -> {
            if (!self && view.record() != null) {
                final UUID viewerId = to instanceof final Player player ? player.getUniqueId() : null;
                final Access.Result access = Access.view(to, viewerId, target.id(), this.tracking.config(), view.settings(), Permissions.PLAYTIME);
                if (access != Access.Result.ALLOWED) {
                    Texts.send(to, access == Access.Result.PRIVATE
                        ? Msg.of("ostats.privacy.profile-hidden", Argument.string("player", view.record().name()))
                        : Msg.of("ostats.common.no-permission"), Sounds.ERROR);
                    return;
                }
            }
            this.sendPlaytime(to, target, self, view);
        });
        return Command.SINGLE_SUCCESS;
    }

    private void sendPlaytime(final CommandSender to, final KnownPlayer target, final boolean self, final PlayerView view) {
        final PlayerRecord record = view.record();
        if (record == null) {
            Texts.send(to, self ? Msg.of("ostats.playtime.no-data-own")
                : Msg.of("ostats.playtime.no-data", Argument.string("player", target.name())), null);
            return;
        }
        final Locale locale = Texts.localeOf(to);
        to.sendMessage(self ? Msg.of("ostats.playtime.header-own")
            : Msg.of("ostats.playtime.header", Argument.string("player", record.name())));
        to.sendMessage(Msg.of("ostats.playtime.active", Argument.component("time", this.texts.duration(view.total(StatKeys.PLAYTIME_ACTIVE), locale))));
        to.sendMessage(Msg.of("ostats.playtime.afk", Argument.component("time", this.texts.duration(view.total(StatKeys.PLAYTIME_AFK), locale))));
        to.sendMessage(Msg.of("ostats.playtime.week", Argument.component("time", this.texts.duration(view.week(StatKeys.PLAYTIME_ACTIVE), locale))));
        to.sendMessage(Msg.of("ostats.playtime.month", Argument.component("time", this.texts.duration(view.month(StatKeys.PLAYTIME_ACTIVE), locale))));
        to.sendMessage(Msg.of("ostats.playtime.days",
            Argument.component("days", this.texts.number(view.total(StatKeys.DAYS_PLAYED), locale)),
            Argument.component("streak", this.texts.number(view.currentStreak(), locale)),
            Argument.component("best", this.texts.number(view.total(StatKeys.BEST_STREAK), locale))));
        to.sendMessage(Msg.of("ostats.playtime.first-seen", Argument.component("date", this.texts.date(record.firstSeen(), locale))));
        to.sendMessage(view.online() ? Msg.of("ostats.playtime.online-now")
            : Msg.of("ostats.playtime.last-seen", Argument.component("date", this.texts.date(record.lastSeen(), locale))));
    }

    // ================================================================== leaderboards, compare, exclude

    /** {@code /profile top <stat> [week|month]}: players get the board in the GUI, the console a top 10 in chat. */
    private int top(final CommandContext<CommandSourceStack> ctx, final Period period) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!Permissions.has(sender, Permissions.TOP)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        final String stat = ctx.getArgument("stat", String.class);
        final Leaderboards.Key key = new Leaderboards.Key(stat, period);
        if (!this.boards.available(key)) {
            Texts.send(sender, Msg.of("ostats.top.all-time-only", Argument.component("stat", Msg.of("ostats.stat." + stat))), Sounds.ERROR);
            return 0;
        }
        if (ctx.getSource().getExecutor() instanceof final Player player) {
            this.menus.openBoard(player, key);
            return Command.SINGLE_SUCCESS;
        }
        if (!this.readable(sender)) {
            return 0;
        }
        this.whenReady(sender, "show the leaderboard of " + stat, this.boards.board(key), this::sendTop);
        return Command.SINGLE_SUCCESS;
    }

    /** The top 10 of a board in chat. */
    private void sendTop(final CommandSender to, final Leaderboards.Board board) {
        final Locale locale = Texts.localeOf(to);
        final StatCatalog.Definition definition = StatCatalog.get(board.key().stat());
        to.sendMessage(Msg.of("ostats.top.header", Argument.component("stat", Msg.of("ostats.stat." + board.key().stat())),
            Argument.component("period", Msg.of("ostats.menu." + board.key().period().id()))));
        final List<Leaderboards.Entry> top = board.top();
        if (top.isEmpty()) {
            to.sendMessage(Msg.of("ostats.top.empty"));
            return;
        }
        for (final Leaderboards.Entry entry : top.subList(0, Math.min(CHAT_TOP, top.size()))) {
            to.sendMessage(Msg.of("ostats.top.line", Argument.component("rank", this.texts.number(entry.rank(), locale)),
                Argument.string("player", entry.name()),
                Argument.component("value", definition == null ? this.texts.number(entry.value(), locale)
                    : this.texts.value(definition.unit(), entry.value(), locale, this.tracking.config().distanceUnit()))));
        }
    }

    private int compare(final CommandContext<CommandSourceStack> ctx, final KnownPlayer target) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player)) {
            Texts.send(sender, Msg.of("ostats.common.player-only"), Sounds.ERROR);
            return 0;
        }
        if (!Permissions.has(sender, Permissions.COMPARE)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        this.menus.compare(player, target);
        return Command.SINGLE_SUCCESS;
    }

    /** {@code /profile exclude|include <player>}: staff leave a player out of the leaderboards, or take them back. */
    private int exclude(final CommandSender sender, final KnownPlayer target, final boolean exclude) {
        if (!Permissions.has(sender, Permissions.EXCLUDE)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (!this.writable(sender)) {
            return 0;
        }
        this.whenReady(sender, (exclude ? "exclude " : "include ") + target.name(), this.tracking.storage().playerSettings().of(target.id()),
            (to, settings) -> {
                final boolean excluded = Boolean.parseBoolean(settings.get(TrackingService.EXCLUDE_STAFF));
                if (excluded == exclude) {
                    Texts.send(to, Msg.of(exclude ? "ostats.exclude.already-excluded" : "ostats.exclude.not-excluded",
                        Argument.string("player", target.name())), Sounds.WARN);
                    return;
                }
                if (!this.tracking.setSetting(target.id(), TrackingService.EXCLUDE_STAFF, Boolean.toString(exclude))) {
                    Texts.send(to, Msg.of("ostats.exclude.try-again"), Sounds.WARN);
                    return;
                }
                this.plugin.getSLF4JLogger().info(who(to) + (exclude ? " excluded " : " included ") + target.name() + " (" + target.id()
                    + ") " + (exclude ? "from" : "in") + " the leaderboards.");
                Texts.send(to, Msg.of(exclude ? "ostats.exclude.excluded" : "ostats.exclude.included",
                    Argument.string("player", target.name())), Sounds.SUCCESS);
            });
        return Command.SINGLE_SUCCESS;
    }

    /** False (and the sender is told) when nothing can be written right now. */
    private boolean writable(final CommandSender sender) {
        final StorageManager.State state = this.tracking.storage().state();
        if (state == StorageManager.State.MIGRATING) {
            Texts.send(sender, Msg.of("ostats.storage.busy"), Sounds.WARN);
            return false;
        }
        if (!this.tracking.storage().writable()) {
            Texts.send(sender, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return false;
        }
        return true;
    }

    // ================================================================== inspect

    private int inspect(final CommandSender sender, final KnownPlayer target, final int page) {
        if (!Permissions.has(sender, Permissions.INSPECT)) {
            Texts.send(sender, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (!this.readable(sender)) {
            return 0;
        }
        final CompletableFuture<PlayerView> view = this.tracking.view(target.id());
        final CompletableFuture<List<SessionRecord>> sessions = this.tracking.sessions(target.id(), page, PAGE_SIZE);
        this.whenReady(sender, "inspect " + target.name(), view.thenCombine(sessions, Inspection::new),
            (to, result) -> this.sendInspection(to, target, page, result));
        return Command.SINGLE_SUCCESS;
    }

    /** Whether the player is on the leaderboards, and if not, every reason why. */
    private Component leaderboardLine(final UUID id, final PlayerView view) {
        final List<Component> reasons = new java.util.ArrayList<>();
        final org.bukkit.OfflinePlayer offline = Bukkit.getOfflinePlayer(id);
        if (offline.isBanned()) {
            reasons.add(Msg.of("ostats.inspect.reason-banned"));
        }
        final Player online = Bukkit.getPlayer(id);
        final boolean byPermission = online != null ? online.hasPermission(Permissions.EXCLUDED)
            : Boolean.parseBoolean(view.settings().get(TrackingService.EXCLUDE_PERMISSION));
        if (byPermission) {
            reasons.add(Msg.of("ostats.inspect.reason-permission", Argument.string("permission", Permissions.EXCLUDED)));
        }
        if (Boolean.parseBoolean(view.settings().get(TrackingService.EXCLUDE_STAFF))) {
            reasons.add(Msg.of("ostats.inspect.reason-staff"));
        }
        if (this.tracking.config().privacy(de.drhadrian.oStats.stats.Privacy.HIDE_TOPS, view.settings())) {
            reasons.add(Msg.of("ostats.inspect.reason-privacy"));
        }
        if (reasons.isEmpty()) {
            return Msg.of("ostats.inspect.boards-on");
        }
        return Msg.of("ostats.inspect.boards-off", Argument.component("reasons",
            Component.join(net.kyori.adventure.text.JoinConfiguration.separator(Component.text(", ")), reasons)));
    }

    private record Inspection(PlayerView view, List<SessionRecord> sessions) {
    }

    private void sendInspection(final CommandSender to, final KnownPlayer target, final int page, final Inspection result) {
        final PlayerView view = result.view();
        final PlayerRecord record = view.record();
        if (record == null) {
            Texts.send(to, Msg.of("ostats.playtime.no-data", Argument.string("player", target.name())), null);
            return;
        }
        final Locale locale = Texts.localeOf(to);
        to.sendMessage(Msg.of("ostats.inspect.header", Argument.string("player", record.name()),
            Argument.string("uuid", record.id().toString())));
        to.sendMessage(Msg.of("ostats.inspect.playtime",
            Argument.component("active", this.texts.duration(view.total(StatKeys.PLAYTIME_ACTIVE), locale)),
            Argument.component("afk", this.texts.duration(view.total(StatKeys.PLAYTIME_AFK), locale)),
            Argument.component("share", this.texts.percent(view.afkShare(), locale))));
        to.sendMessage(Msg.of("ostats.inspect.seen",
            Argument.component("first", this.texts.dateTime(record.firstSeen(), locale)),
            Argument.component("last", view.online() ? Msg.of("ostats.inspect.online") : this.texts.dateTime(record.lastSeen(), locale))));
        to.sendMessage(this.leaderboardLine(record.id(), view));
        final long total = view.sessions();
        if (total == 0) {
            to.sendMessage(Msg.of("ostats.inspect.no-sessions"));
            return;
        }
        final long pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        to.sendMessage(Msg.of("ostats.inspect.sessions-header",
            Argument.component("page", this.texts.number(Math.min(page, pages), locale)),
            Argument.component("pages", this.texts.number(pages, locale)),
            Argument.component("count", this.texts.number(total, locale))));
        if (result.sessions().isEmpty()) {
            to.sendMessage(Msg.of("ostats.inspect.page-empty"));
            return;
        }
        for (final SessionRecord session : result.sessions()) {
            to.sendMessage(Msg.of("ostats.inspect.session",
                Argument.component("start", this.texts.dateTime(session.started(), locale)),
                Argument.component("length", this.texts.duration(session.ended() - session.started(), locale)),
                Argument.component("active", this.texts.duration(session.activeMillis(), locale)),
                Argument.component("afk", this.texts.duration(session.afkMillis(), locale))));
        }
    }
}
