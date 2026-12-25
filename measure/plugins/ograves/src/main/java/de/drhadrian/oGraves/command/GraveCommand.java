package de.drhadrian.oGraves.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oGraves.Main;
import de.drhadrian.oGraves.grave.BlockPos;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveItems;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.storage.GraveRecord;
import de.drhadrian.oGraves.storage.LootRecord;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Palette;
import de.drhadrian.oGraves.text.Texts;
import de.drhadrian.oGraves.ui.GraveDialogs;
import de.drhadrian.oGraves.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * {@code /grave}: one Brigadier tree. Every node checks its permission ({@link Permissions}), so
 * players only see what they may use; the service checks again before acting. Nodes that act as a
 * player read the player from the executor, so {@code /execute as} works.
 */
@SuppressWarnings("UnstableApiUsage")
public final class GraveCommand {

    public static final String ROOT = "grave";
    private static final int PAGE_SIZE = 10;
    /** Most items listed in a hover (the rest is summarised). */
    private static final int HOVER_ITEMS = 20;
    /** Loot log kinds with their own message ({@code ograves.log.entry-<kind>}). */
    private static final List<String> LOG_KINDS = List.of("owner", "trusted", "staff", "restore");
    private static final List<String> HISTORY_STATES = List.of("active", "expired", "looted", "restored", "removed");

    private final Main plugin;
    private final GraveService service;
    private final GraveDialogs dialogs;
    private final StorageCommands storage;

    public GraveCommand(final Main plugin, final GraveService service, final GraveDialogs dialogs, final StorageCommands storage) {
        this.plugin = plugin;
        this.service = service;
        this.dialogs = dialogs;
        this.storage = storage;
    }

    // ================================================================== tree

    public LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal(ROOT)
            .requires(src -> Permissions.any(src.getSender()))
            .executes(this.safe(ctx -> this.helpOrDeny(ctx.getSource().getSender())))
            .then(Commands.literal("help").requires(has(Permissions.HELP))
                .executes(this.safe(ctx -> this.help(ctx.getSource().getSender()))))
            .then(Commands.literal("info").requires(has(Permissions.INFO))
                .executes(this.safe(ctx -> this.about(ctx.getSource().getSender()))))
            .then(this.list())
            .then(Commands.literal("trust").requires(playerWith(Permissions.TRUST))
                .executes(this.safe(ctx -> this.trust(executor(ctx), null, null)))
                .then(Commands.argument("player", new PlayerArgument(this.service, PlayerArgument.Suggest.ONLINE))
                    .executes(this.safe(ctx -> this.trust(executor(ctx), playerOf(ctx), null)))
                    .then(Commands.argument("grave", GraveArgument.own(this.service))
                        .executes(this.safe(ctx -> this.trust(executor(ctx), playerOf(ctx), graveOf(ctx)))))))
            .then(Commands.literal("untrust").requires(playerWith(Permissions.TRUST))
                .then(Commands.argument("player", new PlayerArgument(this.service, PlayerArgument.Suggest.TRUSTED))
                    .executes(this.safe(ctx -> this.untrust(executor(ctx), playerOf(ctx), null)))
                    .then(Commands.argument("grave", GraveArgument.own(this.service))
                        .executes(this.safe(ctx -> this.untrust(executor(ctx), playerOf(ctx), graveOf(ctx)))))))
            .then(Commands.literal("inspect").requires(has(Permissions.INSPECT))
                .executes(this.safe(ctx -> this.withTarget(ctx, grave -> this.inspect(ctx.getSource().getSender(), grave))))
                .then(this.grave().executes(this.safe(ctx -> this.inspect(ctx.getSource().getSender(), graveOf(ctx))))))
            .then(Commands.literal("tp").requires(playerWith(Permissions.TP))
                .then(this.grave().executes(this.safe(ctx -> this.teleportTo(executor(ctx), graveOf(ctx))))))
            .then(Commands.literal("open").requires(playerWith(Permissions.OPEN))
                .executes(this.safe(ctx -> this.withTarget(ctx, grave -> this.open(executor(ctx), grave))))
                .then(this.grave().executes(this.safe(ctx -> this.open(executor(ctx), graveOf(ctx))))))
            .then(Commands.literal("restore").requires(has(Permissions.RESTORE))
                .then(Commands.argument("grave", new GraveRefArgument(this.service))
                    .executes(this.safe(ctx -> this.restore(ctx.getSource().getSender(), refOf(ctx), null, false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.restore(ctx.getSource().getSender(), refOf(ctx), null, true))))
                    .then(Commands.argument("player", ArgumentTypes.player())
                        .executes(this.safe(ctx -> this.restoreToPlayer(ctx, false)))
                        .then(Commands.literal("confirm")
                            .executes(this.safe(ctx -> this.restoreToPlayer(ctx, true)))))))
            .then(Commands.literal("extend").requires(has(Permissions.EXTEND))
                .then(this.grave()
                    .then(Commands.argument("minutes", IntegerArgumentType.integer(1, 10_080))
                        .executes(this.safe(ctx -> this.extend(ctx.getSource().getSender(), graveOf(ctx),
                            IntegerArgumentType.getInteger(ctx, "minutes")))))))
            .then(Commands.literal("remove").requires(has(Permissions.REMOVE))
                .executes(this.safe(ctx -> this.withTarget(ctx, grave -> this.remove(ctx.getSource().getSender(), grave, false))))
                .then(this.grave()
                    .executes(this.safe(ctx -> this.remove(ctx.getSource().getSender(), graveOf(ctx), false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.remove(ctx.getSource().getSender(), graveOf(ctx), true))))))
            .then(Commands.literal("purge").requires(has(Permissions.PURGE))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.purge(ctx.getSource().getSender(), playerOf(ctx), false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.purge(ctx.getSource().getSender(), playerOf(ctx), true))))))
            .then(Commands.literal("cleanup").requires(has(Permissions.PURGE))
                .executes(this.safe(ctx -> this.cleanup(ctx.getSource().getSender(), false)))
                .then(Commands.literal("confirm").executes(this.safe(ctx -> this.cleanup(ctx.getSource().getSender(), true)))))
            .then(Commands.literal("log").requires(has(Permissions.LOG))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.log(ctx.getSource().getSender(), playerOf(ctx), 1)))
                    .then(page().executes(this.safe(ctx -> this.log(ctx.getSource().getSender(), playerOf(ctx), pageOf(ctx)))))))
            .then(Commands.literal("history").requires(has(Permissions.HISTORY))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.history(ctx.getSource().getSender(), playerOf(ctx), 1)))
                    .then(page().executes(this.safe(ctx -> this.history(ctx.getSource().getSender(), playerOf(ctx), pageOf(ctx)))))))
            .then(Commands.literal("version").requires(has(Permissions.VERSION))
                .executes(this.safe(ctx -> this.version(ctx.getSource().getSender()))))
            .then(Commands.literal("reload").requires(has(Permissions.RELOAD))
                .executes(this.safe(ctx -> this.plugin.reload(ctx.getSource().getSender()) ? Command.SINGLE_SUCCESS : 0)))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .then(this.storage.tree(this::safe))
            .build();
    }

    /** {@code list [page]}, {@code list player <player> [page]}, {@code list near [radius]}, {@code list expired [page]}. */
    private LiteralArgumentBuilder<CommandSourceStack> list() {
        return Commands.literal("list")
            .requires(src -> (src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.LIST))
                || Permissions.has(src.getSender(), Permissions.LIST_OTHERS))
            .executes(this.safe(ctx -> this.ownList(ctx, 1)))
            .then(page().requires(playerWith(Permissions.LIST)).executes(this.safe(ctx -> this.ownList(ctx, pageOf(ctx)))))
            .then(Commands.literal("player").requires(has(Permissions.LIST_OTHERS))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.listOf(ctx.getSource().getSender(), playerOf(ctx), 1)))
                    .then(page().executes(this.safe(ctx -> this.listOf(ctx.getSource().getSender(), playerOf(ctx), pageOf(ctx)))))))
            .then(Commands.literal("near").requires(playerWith(Permissions.LIST_OTHERS))
                .executes(this.safe(ctx -> this.near(executor(ctx), 32)))
                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 256))
                    .executes(this.safe(ctx -> this.near(executor(ctx), IntegerArgumentType.getInteger(ctx, "radius"))))))
            .then(Commands.literal("expired").requires(has(Permissions.LIST_OTHERS))
                .executes(this.safe(ctx -> this.expiredList(ctx.getSource().getSender(), 1)))
                .then(page().executes(this.safe(ctx -> this.expiredList(ctx.getSource().getSender(), pageOf(ctx))))));
    }

    /** Every executor goes through this: unexpected errors are logged with context, the sender gets a short message. */
    private Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        return SafeCommand.wrap(command, (source, input, error) -> {
            final CommandSender sender = source.getSender();
            final String who = sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
            this.plugin.getSLF4JLogger().error("Error while running '/" + input + "' for " + who, error);
            Texts.send(sender, Msg.of("ograves.common.internal-error"), Sounds.ERROR);
        });
    }

    // ================================================================== argument helpers

    private static Predicate<CommandSourceStack> has(final String permission) {
        return src -> Permissions.has(src.getSender(), permission);
    }

    /** Player-only nodes: the executor must be a player (so {@code /execute as <player>} works). */
    private static Predicate<CommandSourceStack> playerWith(final String permission) {
        return src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), permission);
    }

    private static Player executor(final CommandContext<CommandSourceStack> ctx) {
        final Entity executor = ctx.getSource().getExecutor();
        if (executor instanceof final Player player) {
            return player;
        }
        throw new IllegalStateException("player-only node reached without a player executor");
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> page() {
        return Commands.argument("page", IntegerArgumentType.integer(1, 10_000));
    }

    private static int pageOf(final CommandContext<CommandSourceStack> ctx) {
        return IntegerArgumentType.getInteger(ctx, "page");
    }

    private RequiredArgumentBuilder<CommandSourceStack, KnownPlayer> owner() {
        return Commands.argument("player", new PlayerArgument(this.service, PlayerArgument.Suggest.OWNERS));
    }

    private static KnownPlayer playerOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("player", KnownPlayer.class);
    }

    private RequiredArgumentBuilder<CommandSourceStack, Grave> grave() {
        return Commands.argument("grave", GraveArgument.any(this.service));
    }

    private static Grave graveOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("grave", Grave.class);
    }

    private static GraveRef refOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("grave", GraveRef.class);
    }

    /** {@code restore <grave> <player>}: the selector resolves to one player (the server reports a selector that finds none). */
    private int restoreToPlayer(final CommandContext<CommandSourceStack> ctx, final boolean confirmed) throws CommandSyntaxException {
        final List<Player> players = ctx.getArgument("player", PlayerSelectorArgumentResolver.class).resolve(ctx.getSource());
        if (players.isEmpty()) {
            return 0;
        }
        return this.restore(ctx.getSource().getSender(), refOf(ctx), players.getFirst(), confirmed);
    }

    /** Runs {@code action} on the grave the executing player looks at. */
    private int withTarget(final CommandContext<CommandSourceStack> ctx, final ToIntFunction<Grave> action) {
        if (!(ctx.getSource().getExecutor() instanceof final Player player)) {
            Texts.send(ctx.getSource().getSender(), Msg.of("ograves.common.player-only"), Sounds.ERROR);
            return 0;
        }
        final Grave grave = this.service.target(player);
        if (grave == null) {
            Texts.send(ctx.getSource().getSender(), Msg.of("ograves.staff.look-at-grave"), Sounds.ERROR);
            return 0;
        }
        return action.applyAsInt(grave);
    }

    // ================================================================== message helpers

    private Texts texts() {
        return this.service.texts();
    }

    private Component number(final long value, final CommandSender viewer) {
        return this.texts().number(value, Texts.localeOf(viewer));
    }

    /** Clickable text in primary with a hover saying what the click does (guideline §6). */
    private static Component clickable(final String text, final ClickEvent<?> click, final String hoverKey) {
        return Component.text(text, Palette.PRIMARY).clickEvent(click).hoverEvent(HoverEvent.showText(Msg.of(hoverKey)));
    }

    /** "23" with a hover listing the items ("16x Oak Log", ...). */
    private Component itemCount(final List<ItemStack> stacks, final CommandSender viewer) {
        final Locale locale = Texts.localeOf(viewer);
        final List<Component> lines = new ArrayList<>();
        for (int i = 0; i < stacks.size() && i < HOVER_ITEMS; i++) {
            lines.add(this.texts().items(stacks.get(i), locale));
        }
        if (stacks.size() > HOVER_ITEMS) {
            lines.add(Msg.of("ograves.inspect.more-items", Argument.component("count", this.number(stacks.size() - HOVER_ITEMS, viewer))));
        }
        final Component count = this.number(GraveItems.countStacks(stacks), viewer);
        return lines.isEmpty() ? count : count.hoverEvent(HoverEvent.showText(Component.join(JoinConfiguration.newlines(), lines)));
    }

    /**
     * Destructive actions ask first (guideline §6): players get a confirmation dialog, the console
     * repeats the command with "confirm". The action re-checks everything when it finally runs.
     */
    private int confirmFirst(final CommandSender sender, final boolean confirmed, final Component title, final Component body,
                             final Runnable action) {
        if (confirmed) {
            action.run();
        } else if (sender instanceof final Player player) {
            this.dialogs.confirmDestructive(player, title, body, action);
        } else {
            sender.sendMessage(body);
            sender.sendMessage(Msg.of("ograves.staff.confirm-console"));
        }
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== help, info, version, status

    private record HelpEntry(String usage, String description, String permission) {
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("list [page]", "list", Permissions.LIST),
        new HelpEntry("trust [player] [grave]", "trust", Permissions.TRUST),
        new HelpEntry("untrust <player> [grave]", "untrust", Permissions.TRUST),
        new HelpEntry("list player <player> [page]", "list-player", Permissions.LIST_OTHERS),
        new HelpEntry("list near [radius]", "list-near", Permissions.LIST_OTHERS),
        new HelpEntry("list expired [page]", "list-expired", Permissions.LIST_OTHERS),
        new HelpEntry("inspect [grave]", "inspect", Permissions.INSPECT),
        new HelpEntry("tp <grave>", "tp", Permissions.TP),
        new HelpEntry("open [grave]", "open", Permissions.OPEN),
        new HelpEntry("restore <grave> [player]", "restore", Permissions.RESTORE),
        new HelpEntry("extend <grave> <minutes>", "extend", Permissions.EXTEND),
        new HelpEntry("remove [grave]", "remove", Permissions.REMOVE),
        new HelpEntry("purge <player>", "purge", Permissions.PURGE),
        new HelpEntry("cleanup", "cleanup", Permissions.PURGE),
        new HelpEntry("log <player> [page]", "log", Permissions.LOG),
        new HelpEntry("history <player> [page]", "history", Permissions.HISTORY),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS),
        new HelpEntry("storage migrate <from> <to>", "storage", Permissions.STORAGE));

    /** {@code /grave} without arguments: the help list, with the same permission check as {@code help}. */
    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    private int help(final CommandSender sender) {
        sender.sendMessage(Msg.of("ograves.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (!Permissions.has(sender, entry.permission())) {
                continue;
            }
            final String usage = entry.usage();
            final int angle = usage.indexOf(" <");
            final int square = usage.indexOf(" [");
            final int argsAt = angle >= 0 && (square < 0 || angle < square) ? angle : square >= 0 ? square : usage.length();
            final String insert = "/" + ROOT + " " + usage.substring(0, argsAt) + (argsAt < usage.length() ? " " : "");
            final Component command = clickable("/" + ROOT + " " + usage, ClickEvent.suggestCommand(insert), "ograves.common.click-to-insert");
            sender.sendMessage(Msg.of("ograves.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("ograves.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private String authors() {
        final List<String> authors = this.plugin.getPluginMeta().getAuthors();
        return authors == null ? "" : String.join(", ", authors);
    }

    /** What the plugin does, then version and authors (read from plugin.yml, never hardcoded). */
    private int about(final CommandSender sender) {
        sender.sendMessage(Msg.of("ograves.about.line-1"));
        sender.sendMessage(Msg.of("ograves.about.line-2"));
        sender.sendMessage(Msg.of("ograves.common.info-footer", Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        sender.sendMessage(Msg.of("ograves.common.version", Argument.string("plugin", this.plugin.getPluginMeta().getName()),
            Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    /** Runs every health check (storage ones off the main thread) and shows the result. */
    private int status(final CommandSender sender) {
        this.plugin.diagnostics().status(sender);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== lists

    private int ownList(final CommandContext<CommandSourceStack> ctx, final int page) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player) || !Permissions.has(sender, Permissions.LIST)) {
            Texts.send(sender, Msg.of(ctx.getSource().getExecutor() instanceof Player ? "ograves.common.no-permission" : "ograves.common.player-only"),
                Sounds.ERROR);
            return 0;
        }
        final List<Grave> graves = this.service.gravesOf(player.getUniqueId()).stream().filter(Grave::isActive).toList();
        if (graves.isEmpty()) {
            Texts.send(sender, Msg.of("ograves.list.empty-own"), null);
            return Command.SINGLE_SUCCESS;
        }
        final int pages = pages(graves.size());
        final int p = Math.min(page, pages);
        sender.sendMessage(Msg.of("ograves.list.header-own", Argument.component("page", this.number(p, sender)),
            Argument.component("pages", this.number(pages, sender)), Argument.component("count", this.number(graves.size(), sender))));
        for (final Grave grave : slice(graves, p)) {
            sender.sendMessage(Msg.of("ograves.list.entry-own",
                Argument.component("location", this.service.clickableLocation(sender, grave)),
                Argument.component("items", this.itemCount(GraveItems.stacks(grave.items()), sender)),
                Argument.component("time", this.texts().timeLeft(grave, Texts.localeOf(sender))),
                Argument.component("trusted", trustedNames(grave))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int listOf(final CommandSender sender, final KnownPlayer owner, final int page) {
        this.printGraves(sender, Component.translatable("ograves.list.header-of", Argument.string("owner", owner.name())),
            this.service.gravesOf(owner.id()), page, null);
        return Command.SINGLE_SUCCESS;
    }

    private int expiredList(final CommandSender sender, final int page) {
        final List<Grave> expired = this.service.registry().all().stream().filter(g -> !g.isActive())
            .sorted(Comparator.comparingLong((Grave g) -> g.expiresAt()).reversed()).toList();
        this.printGraves(sender, Component.translatable("ograves.list.header-expired"), expired, page, null);
        return Command.SINGLE_SUCCESS;
    }

    private int near(final Player player, final int radius) {
        final Location here = player.getLocation();
        final List<Grave> found = new ArrayList<>();
        for (final Grave grave : this.service.registry().all()) {
            final Location at = grave.base().center();
            if (grave.placed() && at != null && at.getWorld().equals(here.getWorld()) && at.distanceSquared(here) <= (double) radius * radius) {
                found.add(grave);
            }
        }
        found.sort(Comparator.comparingDouble(g -> {
            final Location at = g.base().center();
            return at == null ? Double.MAX_VALUE : at.distanceSquared(here);
        }));
        this.printGraves(player, Component.translatable("ograves.list.header-near", Argument.component("radius", this.number(radius, player))), found, 1, here);
        return Command.SINGLE_SUCCESS;
    }

    private static int pages(final int count) {
        return Math.max(1, (count + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    private static <T> List<T> slice(final List<T> all, final int page) {
        return all.subList((page - 1) * PAGE_SIZE, Math.min(all.size(), page * PAGE_SIZE));
    }

    /** Staff lists: id (clickable: teleport or details), owner, location, items, status. */
    private void printGraves(final CommandSender sender, final Component header, final List<Grave> graves, final int page,
                             final @Nullable Location from) {
        if (graves.isEmpty()) {
            Texts.send(sender, Msg.of("ograves.list.empty"), null);
            return;
        }
        final int pages = pages(graves.size());
        final int p = Math.min(page, pages);
        sender.sendMessage(Msg.of("ograves.list.header", Argument.component("title", header),
            Argument.component("page", this.number(p, sender)), Argument.component("pages", this.number(pages, sender)),
            Argument.component("count", this.number(graves.size(), sender))));
        final boolean canInspect = Permissions.has(sender, Permissions.INSPECT);
        final boolean canTp = sender instanceof Player && Permissions.has(sender, Permissions.TP);
        for (final Grave grave : slice(graves, p)) {
            final String id = GraveArgument.shortId(grave.id());
            final Component idText = canTp && grave.placed()
                ? clickable("#" + id, ClickEvent.runCommand("/" + ROOT + " tp " + grave.id()), "ograves.list.click-tp")
                : canInspect ? clickable("#" + id, ClickEvent.runCommand("/" + ROOT + " inspect " + grave.id()), "ograves.list.click-info")
                : Component.text("#" + id, Palette.MUTED);
            Component status = grave.isActive()
                ? Msg.of("ograves.list.status-active", Argument.component("time", this.texts().timeLeft(grave, Texts.localeOf(sender))))
                : Msg.of("ograves.list.status-expired");
            if (from != null) {
                final Location at = grave.base().center();
                if (at != null) {
                    status = status.append(Msg.of("ograves.list.distance",
                        Argument.component("distance", this.number(Math.round(at.distance(from)), sender))));
                }
            }
            sender.sendMessage(Msg.of("ograves.list.entry",
                Argument.component("id", idText),
                Argument.string("owner", grave.ownerName()),
                Argument.component("location", this.texts().location(grave)),
                Argument.component("items", this.itemCount(GraveItems.stacks(grave.items()), sender)),
                Argument.component("status", status)));
        }
    }

    private static Component trustedNames(final Grave grave) {
        if (grave.trusted().isEmpty()) {
            return Msg.of("ograves.inspect.nobody");
        }
        return Component.text(String.join(", ", grave.trusted().values()));
    }

    // ================================================================== single grave

    private int inspect(final CommandSender sender, final Grave grave) {
        final Locale locale = Texts.localeOf(sender);
        sender.sendMessage(Msg.of("ograves.inspect.header", Argument.string("id", grave.id().toString())));
        sender.sendMessage(Msg.of("ograves.inspect.owner", Argument.string("owner", grave.ownerName()),
            Argument.string("uuid", grave.owner().toString())));
        sender.sendMessage(Msg.of(grave.placed() ? "ograves.inspect.location" : "ograves.inspect.location-gone",
            Argument.component("location", this.service.clickableLocation(sender, grave))));
        sender.sendMessage(Msg.of("ograves.inspect.created", Argument.component("time", this.texts().time(grave.createdAt(), locale))));
        sender.sendMessage(grave.isActive()
            ? Msg.of("ograves.inspect.expires", Argument.component("time", this.texts().timeLeft(grave, locale)))
            : Msg.of("ograves.inspect.expired", Argument.component("time", this.texts().time(grave.expiresAt(), locale))));
        sender.sendMessage(grave.unreadable() ? Msg.of("ograves.inspect.unreadable")
            : Msg.of("ograves.inspect.contents",
            Argument.component("items", this.itemCount(GraveItems.stacks(grave.items()), sender)),
            Argument.component("xp", this.number(grave.xp(), sender))));
        sender.sendMessage(Msg.of("ograves.inspect.trusted", Argument.component("players", trustedNames(grave))));
        return Command.SINGLE_SUCCESS;
    }

    private int teleportTo(final Player player, final Grave grave) {
        if (!grave.placed()) {
            Texts.send(player, Msg.of("ograves.staff.no-tombstone"), Sounds.ERROR);
            return 0;
        }
        final Location spot = this.service.teleportSpot(grave);
        if (spot == null) {
            Texts.send(player, Msg.of("ograves.staff.world-missing"), Sounds.ERROR);
            return 0;
        }
        // The reply comes on the player's thread once they are there (Folia: maybe another region by then).
        player.teleportAsync(spot).thenAccept(ok -> this.service.threads().onPlayer(player, () -> {
            if (ok) {
                Texts.send(player, Msg.of("ograves.staff.teleported", Argument.string("owner", grave.ownerName())), Sounds.SUCCESS);
            }
        }));
        return Command.SINGLE_SUCCESS;
    }

    private int open(final Player player, final Grave grave) {
        this.service.openMenu(player, grave);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * {@code restore}: a loaded grave right away; a finished one (from {@code /grave history}) is read
     * from the storage and given again from its snapshot after a confirmation, since its items were
     * already taken once.
     */
    private int restore(final CommandSender sender, final GraveRef ref, final @Nullable Player receiver, final boolean confirmed) {
        if (ref.live() != null) {
            return this.restore(sender, ref.live(), receiver);
        }
        if (!this.service.checkReadable(sender)) {
            return 0;
        }
        this.service.storage().graves().find(ref.id()).thenAccept(record ->
            this.service.threads().global().execute(() -> this.restoreFinished(sender, ref.id(), record, receiver, confirmed))
        ).exceptionally(error -> {
            this.service.threads().global().execute(() -> Texts.send(sender, Msg.of("ograves.staff.storage-error"), Sounds.ERROR));
            return null;
        });
        return Command.SINGLE_SUCCESS;
    }

    private void restoreFinished(final CommandSender sender, final UUID id, final @Nullable GraveRecord record, final @Nullable Player receiver,
                                 final boolean confirmed) {
        final Grave loaded = this.service.registry().byId(id);
        if (loaded != null) {
            this.restore(sender, loaded, receiver); // it was loaded in the meantime (e.g. a reload)
            return;
        }
        if (record == null) {
            Texts.send(sender, Msg.of("ograves.staff.unknown-grave", Argument.string("id", id.toString())), Sounds.ERROR);
            return;
        }
        if (!record.finished()) {
            // In the storage but not loaded: skipped on load (unknown style, a newer version) or its world is gone.
            Texts.send(sender, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return;
        }
        final Player target = receiver != null && receiver.isOnline() ? receiver : Bukkit.getPlayer(record.owner());
        if (target == null) {
            Texts.send(sender, Msg.of("ograves.staff.owner-offline", Argument.string("owner", record.ownerName()),
                Argument.string("id", id.toString())), Sounds.ERROR);
            return;
        }
        List<ItemStack> stacks;
        try {
            stacks = GraveItems.stacks(GraveItems.decode(record.snapshot()));
        } catch (final IllegalArgumentException e) {
            stacks = List.of();
        }
        final Locale locale = Texts.localeOf(sender);
        this.confirmFirst(sender, confirmed, Msg.of("ograves.history.restore-title"),
            Msg.of("ograves.history.restore-body",
                Argument.component("state", Msg.of("ograves.history.state-" + record.state())),
                Argument.string("player", record.finishedBy()),
                Argument.component("time", this.texts().time(record.finishedAt(), locale)),
                Argument.component("count", this.itemCount(stacks, sender)),
                Argument.string("receiver", target.getName())),
            () -> this.service.restoreFinished(sender, record, target));
    }

    private int restore(final CommandSender sender, final Grave grave, final @Nullable Player receiver) {
        final Player target = receiver != null ? receiver : Bukkit.getPlayer(grave.owner());
        if (target == null) {
            Texts.send(sender, Msg.of("ograves.staff.owner-offline", Argument.string("owner", grave.ownerName()),
                Argument.string("id", GraveArgument.shortId(grave.id()))), Sounds.ERROR);
            return 0;
        }
        return this.service.restore(sender, grave, target) ? Command.SINGLE_SUCCESS : 0;
    }

    private int extend(final CommandSender sender, final Grave grave, final int minutes) {
        return this.service.extend(sender, grave, minutes) ? Command.SINGLE_SUCCESS : 0;
    }

    private int remove(final CommandSender sender, final Grave grave, final boolean confirmed) {
        final Component location = this.texts().location(grave);
        return this.confirmFirst(sender, confirmed, Msg.of("ograves.staff.remove-title"),
            Msg.of("ograves.staff.remove-body", Argument.string("owner", grave.ownerName()), Argument.component("location", location),
                Argument.component("count", this.number(grave.itemCount(), sender))), () -> {
                if (this.service.remove(sender, grave)) {
                    Texts.send(sender, Msg.of("ograves.staff.removed", Argument.string("owner", grave.ownerName())), Sounds.SUCCESS);
                }
            });
    }

    // ================================================================== trust

    private int trust(final Player owner, final @Nullable KnownPlayer target, final @Nullable Grave chosen) {
        final Grave grave = chosen != null ? chosen : this.service.trustTarget(owner);
        if (grave == null) {
            Texts.send(owner, Msg.of("ograves.trust.no-grave"), Sounds.ERROR);
            return 0;
        }
        if (target == null) {
            if (!grave.isOwner(owner)) {
                Texts.send(owner, Msg.of("ograves.grave.not-yours", Argument.string("owner", grave.ownerName())), Sounds.ERROR);
                return 0;
            }
            this.dialogs.sharePicker(owner, grave);
            return Command.SINGLE_SUCCESS;
        }
        return this.service.trust(owner, grave, target.id(), target.name()) ? Command.SINGLE_SUCCESS : 0;
    }

    /** Without a grave: removes the player from every active grave of the owner that trusts them. */
    private int untrust(final Player owner, final KnownPlayer target, final @Nullable Grave chosen) {
        if (chosen != null) {
            return this.service.untrust(owner, chosen, target.id(), target.name()) ? Command.SINGLE_SUCCESS : 0;
        }
        final List<Grave> trusting = this.service.gravesOf(owner.getUniqueId()).stream()
            .filter(g -> g.isActive() && g.isTrusted(target.id())).toList();
        if (trusting.isEmpty()) {
            Texts.send(owner, Msg.of("ograves.trust.not-trusted", Argument.string("player", target.name())), Sounds.ERROR);
            return 0;
        }
        int done = 0;
        for (final Grave grave : trusting) {
            if (this.service.untrust(owner, grave, target.id(), target.name())) {
                done++;
            }
        }
        return done;
    }

    // ================================================================== bulk moderation (confirmed first)

    private int purge(final CommandSender sender, final KnownPlayer owner, final boolean confirmed) {
        final List<Grave> graves = this.service.gravesOf(owner.id());
        if (graves.isEmpty()) {
            Texts.send(sender, Msg.of("ograves.list.empty"), null);
            return 0;
        }
        final int items = graves.stream().mapToInt(Grave::itemCount).sum();
        return this.confirmFirst(sender, confirmed, Msg.of("ograves.staff.purge-title", Argument.string("owner", owner.name())),
            Msg.of("ograves.staff.purge-body", Argument.component("count", this.number(graves.size(), sender)),
                Argument.string("owner", owner.name()), Argument.component("items", this.number(items, sender))),
            () -> {
                final int removed = this.service.removeAll(sender, this.service.gravesOf(owner.id()), Permissions.PURGE, "purge");
                if (removed >= 0) {
                    Texts.send(sender, Msg.of("ograves.staff.purged", Argument.component("count", this.number(removed, sender)),
                        Argument.string("owner", owner.name())), Sounds.SUCCESS);
                }
            });
    }

    private List<Grave> orphaned() {
        return this.service.registry().all().stream().filter(g -> g.base().bukkitWorld() == null).toList();
    }

    private int cleanup(final CommandSender sender, final boolean confirmed) {
        final List<Grave> orphaned = this.orphaned();
        if (orphaned.isEmpty()) {
            Texts.send(sender, Msg.of("ograves.staff.cleanup-nothing"), null);
            return 0;
        }
        return this.confirmFirst(sender, confirmed, Msg.of("ograves.staff.cleanup-title"),
            Msg.of("ograves.staff.cleanup-body", Argument.component("count", this.number(orphaned.size(), sender))), () -> {
                final int removed = this.service.removeAll(sender, this.orphaned(), Permissions.PURGE, "cleanup");
                if (removed >= 0) {
                    Texts.send(sender, Msg.of("ograves.staff.cleaned", Argument.component("count", this.number(removed, sender))), Sounds.SUCCESS);
                }
            });
    }

    // ================================================================== loot log

    private int log(final CommandSender sender, final KnownPlayer player, final int page) {
        if (!this.service.checkReadable(sender)) {
            return 0;
        }
        this.service.storage().loots().ofPlayer(player.id(), page, PAGE_SIZE).thenAccept(rows ->
            this.service.threads().global().execute(() -> this.showLog(sender, player, page, rows))
        ).exceptionally(error -> {
            this.service.threads().global().execute(() -> Texts.send(sender, Msg.of("ograves.staff.storage-error"), Sounds.ERROR));
            return null;
        });
        return Command.SINGLE_SUCCESS;
    }

    private void showLog(final CommandSender sender, final KnownPlayer player, final int page, final List<LootRecord> rows) {
        if (rows.isEmpty()) {
            Texts.send(sender, Msg.of("ograves.log.empty"), null);
            return;
        }
        final Locale locale = Texts.localeOf(sender);
        sender.sendMessage(Msg.of("ograves.log.header", Argument.string("player", player.name()),
            Argument.component("page", this.number(page, sender))));
        for (final LootRecord row : rows) {
            List<ItemStack> stacks;
            try {
                stacks = GraveItems.stacks(GraveItems.decode(row.items()));
            } catch (final IllegalArgumentException e) {
                stacks = List.of();
            }
            final Component items = stacks.isEmpty() && row.itemCount() > 0
                ? this.number(row.itemCount(), sender) : this.itemCount(stacks, sender);
            final String kind = LOG_KINDS.contains(row.kind()) ? row.kind() : "staff";
            sender.sendMessage(Msg.of("ograves.log.entry-" + kind,
                Argument.component("time", this.texts().time(row.time(), locale)),
                Argument.string("looter", row.looterName()),
                Argument.string("owner", row.ownerName()),
                Argument.component("items", items),
                Argument.component("xp", this.number(row.xp(), sender))));
        }
    }

    // ================================================================== grave history

    /** {@code history <player> [page]}: every grave of the player, newest first, finished ones included. */
    private int history(final CommandSender sender, final KnownPlayer player, final int page) {
        if (!this.service.checkReadable(sender)) {
            return 0;
        }
        this.service.storage().graves().countOfOwner(player.id())
            .thenCombine(this.service.storage().graves().ofOwner(player.id(), page, PAGE_SIZE), (total, rows) -> {
                this.service.threads().global().execute(() -> this.showHistory(sender, player, page, total, rows));
                return null;
            }).exceptionally(error -> {
                this.service.threads().global().execute(() -> Texts.send(sender, Msg.of("ograves.staff.storage-error"), Sounds.ERROR));
                return null;
            });
        return Command.SINGLE_SUCCESS;
    }

    private void showHistory(final CommandSender sender, final KnownPlayer player, final int page, final long total,
                             final List<GraveRecord> rows) {
        if (rows.isEmpty()) {
            Texts.send(sender, Msg.of(page <= 1 ? "ograves.history.empty" : "ograves.list.empty", Argument.string("player", player.name())),
                null);
            return;
        }
        final Locale locale = Texts.localeOf(sender);
        final long pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        sender.sendMessage(Msg.of("ograves.history.header", Argument.string("player", player.name()),
            Argument.component("page", this.number(page, sender)), Argument.component("pages", this.number(pages, sender)),
            Argument.component("count", this.number(total, sender))));
        final boolean mayRestore = Permissions.has(sender, Permissions.RESTORE);
        for (final GraveRecord row : rows) {
            // What a live grave holds now (it is loaded, so that is up to date), and a finished one held at death.
            final Grave live = this.service.registry().byId(row.id());
            List<ItemStack> stacks;
            try {
                stacks = live != null ? GraveItems.stacks(live.items())
                    : GraveItems.stacks(GraveItems.decode(row.finished() ? row.snapshot() : row.contents()));
            } catch (final IllegalArgumentException e) {
                stacks = List.of();
            }
            final String state = HISTORY_STATES.contains(row.state()) ? row.state() : "removed";
            Component status = Msg.of("ograves.history.state-" + state);
            if (row.finished()) {
                status = Msg.of("ograves.history.finished", Argument.component("state", status), Argument.string("player", row.finishedBy()),
                    Argument.component("time", this.texts().time(row.finishedAt(), locale)));
            }
            Component actions = Component.empty();
            if (mayRestore) {
                actions = clickable("[" + plain(Msg.of("ograves.history.restore-button"), locale) + "]",
                    ClickEvent.runCommand("/" + ROOT + " restore " + row.id()), "ograves.history.click-restore");
            }
            sender.sendMessage(Msg.of("ograves.history.entry",
                Argument.component("id", Component.text(GraveArgument.shortId(row.id())).hoverEvent(HoverEvent.showText(Component.text(row.id().toString())))),
                Argument.component("location", this.texts().location(new BlockPos(row.world(), row.x(), row.y(), row.z()), row.worldName())),
                Argument.component("time", this.texts().time(row.createdAt(), locale)),
                Argument.component("items", this.itemCount(stacks, sender)),
                Argument.component("status", status),
                Argument.component("actions", actions)));
        }
        final List<Component> nav = new ArrayList<>();
        if (page > 1) {
            nav.add(clickable(plain(Msg.of("ograves.common.previous-page"), locale),
                ClickEvent.runCommand("/" + ROOT + " history " + player.name() + " " + (page - 1)), "ograves.common.click-to-run"));
        }
        if (page < pages) {
            nav.add(clickable(plain(Msg.of("ograves.common.next-page"), locale),
                ClickEvent.runCommand("/" + ROOT + " history " + player.name() + " " + (page + 1)), "ograves.common.click-to-run"));
        }
        if (!nav.isEmpty()) {
            sender.sendMessage(Component.text("  ").append(Component.join(JoinConfiguration.separator(Component.text(" · ", Palette.SEPARATOR)), nav)));
        }
    }

    /** The text of a translatable component in {@code locale}, for labels that become part of a clickable text. */
    private static String plain(final Component component, final Locale locale) {
        return PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(component, locale));
    }
}
