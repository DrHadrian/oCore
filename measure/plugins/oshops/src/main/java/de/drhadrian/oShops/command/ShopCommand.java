package de.drhadrian.oShops.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oShops.Main;
import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.listener.ShopListener;
import de.drhadrian.oShops.log.ActionLog;
import de.drhadrian.oShops.shop.PackedShop;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.shop.ShopType;
import de.drhadrian.oShops.storage.TransactionRecord;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Palette;
import de.drhadrian.oShops.text.Texts;
import de.drhadrian.oShops.ui.ShopDialogs;
import de.drhadrian.oShops.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * {@code /shop}: one Brigadier tree. Every node checks its permission ({@link Permissions}), so
 * players only see what they may use; the services check again before acting. Nodes that act as
 * a player read the player from the executor, so {@code /execute as} works.
 */
@SuppressWarnings("UnstableApiUsage")
public final class ShopCommand {

    public static final String ROOT = "shop";
    private static final int PAGE_SIZE = 10;

    private final Main plugin;
    private final ShopService service;
    private final ShopListener shopListener;
    private final ShopDialogs dialogs;
    private final StorageCommands storage;

    public ShopCommand(final Main plugin, final ShopService service, final ShopListener shopListener, final ShopDialogs dialogs,
                       final StorageCommands storage) {
        this.plugin = plugin;
        this.service = service;
        this.shopListener = shopListener;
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
            .then(Commands.literal("version").requires(has(Permissions.VERSION))
                .executes(this.safe(ctx -> this.version(ctx.getSource().getSender()))))
            .then(Commands.literal("reload").requires(has(Permissions.RELOAD))
                .executes(this.safe(ctx -> this.reload(ctx.getSource().getSender()))))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .then(this.storage.tree(this::safe))
            .then(this.list())
            .then(this.sales())
            .then(Commands.literal("purchases").requires(has(Permissions.SALES_OTHERS))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.otherLog(ctx, 1, true)))
                    .then(page().executes(this.safe(ctx -> this.otherLog(ctx, pageOf(ctx), true))))))
            .then(Commands.literal("inspect").requires(has(Permissions.INSPECT))
                .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> this.inspect(ctx.getSource().getSender(), shop))))
                .then(this.shop().executes(this.safe(ctx -> this.inspect(ctx.getSource().getSender(), shopOf(ctx))))))
            .then(Commands.literal("tp").requires(playerWith(Permissions.TP))
                .then(this.shop().executes(this.safe(ctx -> this.asPlayer(ctx, player -> this.teleportTo(player, shopOf(ctx)))))))
            .then(Commands.literal("open").requires(playerWith(Permissions.OPEN))
                .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> this.open(player, shop)))))
            .then(Commands.literal("edit").requires(playerWith(Permissions.EDIT))
                .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> {
                    this.shopListener.openOwnerDialog(player, shop, ItemStack.empty());
                    return Command.SINGLE_SUCCESS;
                }))))
            .then(Commands.literal("transfer").requires(playerWith(Permissions.TRANSFER))
                .then(this.owner().executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) ->
                    this.transfer(ctx.getSource().getSender(), shop, ctx.getArgument("player", ShopOwner.class)))))))
            .then(this.freezeNode("freeze", true))
            .then(this.freezeNode("unfreeze", false))
            .then(Commands.literal("remove").requires(has(Permissions.REMOVE))
                .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> this.remove(ctx.getSource().getSender(), shop, false))))
                .then(this.shop()
                    .executes(this.safe(ctx -> this.remove(ctx.getSource().getSender(), shopOf(ctx), false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.remove(ctx.getSource().getSender(), shopOf(ctx), true))))))
            .then(Commands.literal("pickup").requires(playerWith(Permissions.MOVE))
                .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> this.pickup(player, shop)))))
            .then(Commands.literal("packed").requires(has(Permissions.MOVE))
                .executes(this.safe(ctx -> this.packedList(ctx.getSource().getSender(), 1)))
                .then(page().executes(this.safe(ctx -> this.packedList(ctx.getSource().getSender(), pageOf(ctx)))))
                .then(Commands.literal("give").requires(playerWith(Permissions.MOVE))
                    .then(Commands.argument("shop", ShopArgument.packed(this.service))
                        .executes(this.safe(ctx -> this.asPlayer(ctx, player -> this.packedGive(player, ctx.getArgument("shop", PackedShop.class))))))))
            .then(Commands.literal("purge").requires(has(Permissions.PURGE))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.purge(ctx.getSource().getSender(), ctx.getArgument("player", ShopOwner.class), false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.purge(ctx.getSource().getSender(), ctx.getArgument("player", ShopOwner.class), true))))))
            .then(Commands.literal("prune").requires(has(Permissions.PURGE))
                .then(Commands.argument("days", IntegerArgumentType.integer(1, 3650))
                    .executes(this.safe(ctx -> this.prune(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "days"), false)))
                    .then(Commands.literal("confirm")
                        .executes(this.safe(ctx -> this.prune(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "days"), true))))))
            .then(Commands.literal("cleanup").requires(has(Permissions.PURGE))
                .executes(this.safe(ctx -> this.cleanup(ctx.getSource().getSender(), false)))
                .then(Commands.literal("confirm").executes(this.safe(ctx -> this.cleanup(ctx.getSource().getSender(), true)))))
            .then(Commands.literal("give").requires(has(Permissions.GIVE))
                .then(Commands.argument("player", ArgumentTypes.player())
                    .then(this.giveType("chest", ShopType.CHEST))
                    .then(this.giveType("barrel", ShopType.BARREL))))
            .build();
    }

    /** {@code list [page]}, {@code list player <player> [page]}, {@code list near [radius]}. */
    private LiteralArgumentBuilder<CommandSourceStack> list() {
        return Commands.literal("list")
            .requires(src -> (src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.LIST))
                || Permissions.has(src.getSender(), Permissions.LIST_OTHERS))
            .executes(this.safe(ctx -> this.ownList(ctx, 1)))
            .then(page().requires(playerWith(Permissions.LIST)).executes(this.safe(ctx -> this.ownList(ctx, pageOf(ctx)))))
            .then(Commands.literal("player").requires(has(Permissions.LIST_OTHERS))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.listOf(ctx, 1)))
                    .then(page().executes(this.safe(ctx -> this.listOf(ctx, pageOf(ctx)))))))
            .then(this.listAll())
            .then(Commands.literal("near").requires(playerWith(Permissions.LIST_OTHERS))
                .executes(this.safe(ctx -> this.asPlayer(ctx, player -> this.near(player, 32))))
                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 256))
                    .executes(this.safe(ctx -> this.asPlayer(ctx, player -> this.near(player, IntegerArgumentType.getInteger(ctx, "radius")))))));
    }

    /**
     * {@code list all [page]} and its filters {@code item <item>}, {@code world <world>}, {@code frozen}
     * and {@code unconfigured}, each with an optional page. Staff only.
     */
    private LiteralArgumentBuilder<CommandSourceStack> listAll() {
        return Commands.literal("all").requires(has(Permissions.LIST_OTHERS))
            .executes(this.safe(ctx -> this.listAll(ctx, ListFilter.ALL, 1)))
            .then(page().executes(this.safe(ctx -> this.listAll(ctx, ListFilter.ALL, pageOf(ctx)))))
            .then(Commands.literal("item")
                .then(Commands.argument("item", NameArgument.soldItem(this.service))
                    .executes(this.safe(ctx -> this.listAll(ctx, ListFilter.ITEM, 1)))
                    .then(page().executes(this.safe(ctx -> this.listAll(ctx, ListFilter.ITEM, pageOf(ctx)))))))
            .then(Commands.literal("world")
                .then(Commands.argument("world", NameArgument.world())
                    .executes(this.safe(ctx -> this.listAll(ctx, ListFilter.WORLD, 1)))
                    .then(page().executes(this.safe(ctx -> this.listAll(ctx, ListFilter.WORLD, pageOf(ctx)))))))
            .then(Commands.literal("frozen")
                .executes(this.safe(ctx -> this.listAll(ctx, ListFilter.FROZEN, 1)))
                .then(page().executes(this.safe(ctx -> this.listAll(ctx, ListFilter.FROZEN, pageOf(ctx))))))
            .then(Commands.literal("unconfigured")
                .executes(this.safe(ctx -> this.listAll(ctx, ListFilter.UNCONFIGURED, 1)))
                .then(page().executes(this.safe(ctx -> this.listAll(ctx, ListFilter.UNCONFIGURED, pageOf(ctx))))));
    }

    /** {@code sales [page]}, {@code sales player <player> [page]} and {@code sales shop <shop> [page]}. */
    private LiteralArgumentBuilder<CommandSourceStack> sales() {
        return Commands.literal("sales")
            .requires(src -> (src.getExecutor() instanceof Player && Permissions.has(src.getSender(), Permissions.SALES))
                || Permissions.has(src.getSender(), Permissions.SALES_OTHERS))
            .executes(this.safe(ctx -> this.ownLog(ctx, 1)))
            .then(page().requires(playerWith(Permissions.SALES)).executes(this.safe(ctx -> this.ownLog(ctx, pageOf(ctx)))))
            .then(Commands.literal("player").requires(has(Permissions.SALES_OTHERS))
                .then(this.owner()
                    .executes(this.safe(ctx -> this.otherLog(ctx, 1, false)))
                    .then(page().executes(this.safe(ctx -> this.otherLog(ctx, pageOf(ctx), false))))))
            .then(Commands.literal("shop")
                .then(Commands.argument("shop", ShopArgument.withSales(this.service))
                    .executes(this.safe(ctx -> this.shopLog(ctx, 1)))
                    .then(page().executes(this.safe(ctx -> this.shopLog(ctx, pageOf(ctx)))))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> freezeNode(final String name, final boolean frozen) {
        return Commands.literal(name).requires(has(Permissions.FREEZE))
            .executes(this.safe(ctx -> this.withTarget(ctx, (player, shop) -> this.freeze(ctx.getSource().getSender(), shop, frozen))))
            .then(this.shop().executes(this.safe(ctx -> this.freeze(ctx.getSource().getSender(), shopOf(ctx), frozen))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> giveType(final String name, final ShopType type) {
        return Commands.literal(name)
            .executes(this.safe(ctx -> this.give(ctx, type, 1)))
            .then(Commands.argument("amount", IntegerArgumentType.integer(1, 64))
                .executes(this.safe(ctx -> this.give(ctx, type, IntegerArgumentType.getInteger(ctx, "amount")))));
    }

    /** Every executor goes through this: unexpected errors are logged with context, the sender gets a short message. */
    private Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        return SafeCommand.wrap(command, (source, input, error) -> this.report(source.getSender(), input, error));
    }

    private void report(final CommandSender sender, final String input, final Throwable error) {
        final String who = sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
        this.plugin.getSLF4JLogger().error("Error while running '/" + input + "' for " + who, error);
        error(sender, "oshops.common.internal-error");
    }

    /** A part of a command that runs later on another thread, with the same error handling as {@link #safe}. */
    private Runnable guarded(final CommandSender sender, final String input, final Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (final RuntimeException e) {
                this.report(sender, input, e);
            }
        };
    }

    // ================================================================== argument helpers

    private static Predicate<CommandSourceStack> has(final String permission) {
        return src -> Permissions.has(src.getSender(), permission);
    }

    /** Player-only nodes: the executor must be a player (so {@code /execute as <player>} works). */
    private static Predicate<CommandSourceStack> playerWith(final String permission) {
        return src -> src.getExecutor() instanceof Player && Permissions.has(src.getSender(), permission);
    }

    /**
     * Player-only nodes: runs {@code action} with the executing player on that player's thread. With
     * {@code /execute as <player>} the executor can be another player than the sender, in another
     * region (Folia); usually it runs right here.
     */
    private int asPlayer(final CommandContext<CommandSourceStack> ctx, final java.util.function.Consumer<Player> action) {
        final Entity executor = ctx.getSource().getExecutor();
        if (!(executor instanceof final Player player)) {
            throw new IllegalStateException("player-only node reached without a player executor");
        }
        this.service.threads().onPlayer(player, this.guarded(ctx.getSource().getSender(), ctx.getInput(), () -> action.accept(player)));
        return Command.SINGLE_SUCCESS;
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> page() {
        return Commands.argument("page", IntegerArgumentType.integer(1, 10_000));
    }

    private static int pageOf(final CommandContext<CommandSourceStack> ctx) {
        return IntegerArgumentType.getInteger(ctx, "page");
    }

    private RequiredArgumentBuilder<CommandSourceStack, ShopOwner> owner() {
        return Commands.argument("player", new OwnerArgument(this.service));
    }

    private RequiredArgumentBuilder<CommandSourceStack, Shop> shop() {
        return Commands.argument("shop", ShopArgument.shops(this.service));
    }

    private static Shop shopOf(final CommandContext<CommandSourceStack> ctx) {
        return ctx.getArgument("shop", Shop.class);
    }

    /**
     * Runs {@code action} on the shop the executing player looks at, on that player's thread (which
     * also owns a shop at most 8 blocks away).
     */
    private int withTarget(final CommandContext<CommandSourceStack> ctx, final java.util.function.ToIntBiFunction<Player, Shop> action) {
        if (!(ctx.getSource().getExecutor() instanceof Player)) {
            error(ctx.getSource().getSender(), "oshops.common.player-only");
            return 0;
        }
        final CommandSender sender = ctx.getSource().getSender();
        return this.asPlayer(ctx, player -> {
            final Shop shop = this.service.target(player);
            if (shop == null) {
                error(sender, "oshops.staff.look-at-shop");
                return;
            }
            action.applyAsInt(player, shop);
        });
    }

    private static String nameOf(final UUID id) {
        final OfflinePlayer player = Bukkit.getOfflinePlayer(id);
        return player.getName() == null ? ShopArgument.shortId(id) : player.getName();
    }

    // ================================================================== messages

    private static void send(final CommandSender sender, final Component message, final @Nullable Sound sound) {
        Texts.send(sender, message, sound);
    }

    private static void error(final CommandSender sender, final String key, final ComponentLike... args) {
        Texts.send(sender, Msg.of(key, args), Sounds.ERROR);
    }

    private static void success(final CommandSender sender, final String key, final ComponentLike... args) {
        Texts.send(sender, Msg.of(key, args), Sounds.SUCCESS);
    }

    private Texts texts() {
        return this.service.texts();
    }

    private Component items(final int amount, final Component item, final CommandSender viewer) {
        return this.texts().items(amount, item, Texts.localeOf(viewer));
    }

    private Component number(final long value, final CommandSender viewer) {
        return this.texts().number(value, Texts.localeOf(viewer));
    }

    private Component time(final long epochMillis, final CommandSender viewer) {
        return this.texts().time(epochMillis, Texts.localeOf(viewer));
    }

    /** Clickable text in primary with a hover saying what the click does (guideline §6). */
    private static Component clickable(final String text, final ClickEvent click, final String hoverKey) {
        return Component.text(text, Palette.PRIMARY).clickEvent(click).hoverEvent(HoverEvent.showText(Msg.of(hoverKey)));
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
            sender.sendMessage(Msg.of("oshops.staff.confirm-console"));
        }
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== help, info, version, reload

    /** One help line, shown to senders with any of {@code permissions}. */
    /** Where the arguments of a help usage start: the first " <" or " [", whichever comes first. */
    static int argumentsStart(final String usage) {
        int at = usage.length();
        for (final String marker : List.of(" <", " [")) {
            final int found = usage.indexOf(marker);
            if (found >= 0 && found < at) {
                at = found;
            }
        }
        return at;
    }

    private record HelpEntry(String usage, String description, List<String> permissions) {

        HelpEntry(final String usage, final String description, final String permission) {
            this(usage, description, List.of(permission));
        }
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("list [page]", "list", Permissions.LIST),
        new HelpEntry("sales [page]", "sales", Permissions.SALES),
        new HelpEntry("list player <player> [page]", "list-player", Permissions.LIST_OTHERS),
        new HelpEntry("list near [radius]", "list-near", Permissions.LIST_OTHERS),
        new HelpEntry("list all [item <item> | world <world> | frozen | unconfigured] [page]", "list-all", Permissions.LIST_OTHERS),
        new HelpEntry("sales player <player> [page]", "sales-player", Permissions.SALES_OTHERS),
        new HelpEntry("sales shop <shop> [page]", "sales-shop", List.of(Permissions.SALES, Permissions.SALES_OTHERS)),
        new HelpEntry("purchases <player> [page]", "purchases", Permissions.SALES_OTHERS),
        new HelpEntry("inspect [shop]", "inspect", Permissions.INSPECT),
        new HelpEntry("tp <shop>", "tp", Permissions.TP),
        new HelpEntry("open", "open", Permissions.OPEN),
        new HelpEntry("edit", "edit", Permissions.EDIT),
        new HelpEntry("transfer <player>", "transfer", Permissions.TRANSFER),
        new HelpEntry("freeze [shop]", "freeze", Permissions.FREEZE),
        new HelpEntry("unfreeze [shop]", "unfreeze", Permissions.FREEZE),
        new HelpEntry("remove [shop]", "remove", Permissions.REMOVE),
        new HelpEntry("pickup", "pickup", Permissions.MOVE),
        new HelpEntry("packed [page]", "packed", Permissions.MOVE),
        new HelpEntry("purge <player>", "purge", Permissions.PURGE),
        new HelpEntry("prune <days>", "prune", Permissions.PURGE),
        new HelpEntry("cleanup", "cleanup", Permissions.PURGE),
        new HelpEntry("give <player> <chest|barrel> [amount]", "give", Permissions.GIVE),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS),
        new HelpEntry("storage migrate <from> <to>", "storage", Permissions.STORAGE));

    /** {@code /shop} without arguments: the help list, with the same permission check as {@code help}. */
    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            error(sender, "oshops.common.no-permission");
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    private int help(final CommandSender sender) {
        sender.sendMessage(Msg.of("oshops.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (entry.permissions().stream().noneMatch(permission -> Permissions.has(sender, permission))) {
                continue;
            }
            final int argsAt = argumentsStart(entry.usage());
            final String insert = "/" + ROOT + " " + entry.usage().substring(0, argsAt) + (argsAt < entry.usage().length() ? " " : "");
            final Component command = clickable("/" + ROOT + " " + entry.usage(), ClickEvent.suggestCommand(insert), "oshops.common.click-to-insert");
            sender.sendMessage(Msg.of("oshops.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("oshops.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private String authors() {
        final List<String> authors = this.plugin.getPluginMeta().getAuthors();
        return authors == null ? "" : String.join(", ", authors);
    }

    /** What the plugin does, then version and authors (read from plugin.yml, never hardcoded). */
    private int about(final CommandSender sender) {
        sender.sendMessage(Msg.of("oshops.about.line-1"));
        sender.sendMessage(Msg.of("oshops.about.line-2"));
        sender.sendMessage(Msg.of("oshops.common.info-footer", Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        sender.sendMessage(Msg.of("oshops.common.version", Argument.string("plugin", this.plugin.getPluginMeta().getName()),
            Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    /** The reply ({@code reloaded} or {@code reloaded-with-problems}) comes once the checks ran again. */
    private int reload(final CommandSender sender) {
        return this.plugin.reload(sender) ? Command.SINGLE_SUCCESS : 0;
    }

    /** Runs every health check (storage ones off the game threads) and shows the result. */
    private int status(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.STATUS)) {
            error(sender, "oshops.common.no-permission");
            return 0;
        }
        this.plugin.diagnostics().status(sender);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== lists & inspect

    private int ownList(final CommandContext<CommandSourceStack> ctx, final int page) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player) || !Permissions.has(sender, Permissions.LIST)) {
            error(sender, ctx.getSource().getExecutor() instanceof Player ? "oshops.common.no-permission" : "oshops.common.player-only");
            return 0;
        }
        this.printShops(sender, "oshops.list.header-own", Argument.string("owner", player.getName()), this.service.shopsOf(player.getUniqueId()), page, null);
        return Command.SINGLE_SUCCESS;
    }

    private int listOf(final CommandContext<CommandSourceStack> ctx, final int page) {
        final ShopOwner owner = ctx.getArgument("player", ShopOwner.class);
        this.printShops(ctx.getSource().getSender(), "oshops.list.header-of", Argument.string("owner", owner.name()),
            this.service.shopsOf(owner.id()), page, null);
        return Command.SINGLE_SUCCESS;
    }

    private enum ListFilter { ALL, ITEM, WORLD, FROZEN, UNCONFIGURED }

    /** Every shop, or those matching one filter; sorted by owner, then oldest first. */
    private int listAll(final CommandContext<CommandSourceStack> ctx, final ListFilter filter, final int page) {
        final CommandSender sender = ctx.getSource().getSender();
        final Material item = filter == ListFilter.ITEM ? ctx.getArgument("item", Material.class) : null;
        final World world = filter == ListFilter.WORLD ? ctx.getArgument("world", World.class) : null;
        final List<Shop> found = new ArrayList<>();
        for (final Shop shop : this.service.registry().all()) {
            if (matches(shop, filter, item, world)) {
                found.add(shop);
            }
        }
        found.sort(ALL_SHOPS_ORDER);
        final String header;
        final ComponentLike arg;
        switch (filter) {
            case ITEM -> {
                header = "oshops.list.header-all-item";
                arg = Argument.component("item", this.service.names().of(ItemStack.of(Objects.requireNonNull(item))));
            }
            case WORLD -> {
                header = "oshops.list.header-all-world";
                arg = Argument.component("world", this.texts().format().world(Objects.requireNonNull(world)));
            }
            case FROZEN -> {
                header = "oshops.list.header-all-frozen";
                arg = Component.empty();
            }
            case UNCONFIGURED -> {
                header = "oshops.list.header-all-unconfigured";
                arg = Component.empty();
            }
            default -> {
                header = "oshops.list.header-all";
                arg = Component.empty();
            }
        }
        this.printShops(sender, header, arg, found, page, null);
        return Command.SINGLE_SUCCESS;
    }

    /** By owner name (ignoring case), then oldest first; the id keeps the order stable. */
    static final java.util.Comparator<Shop> ALL_SHOPS_ORDER = java.util.Comparator
        .comparing((Shop shop) -> shop.ownerName(), String.CASE_INSENSITIVE_ORDER)
        .thenComparingLong(Shop::createdAt)
        .thenComparing(Shop::id);

    static boolean matches(final Shop shop, final ListFilter filter, final @Nullable Material item, final @Nullable World world) {
        final ItemStack sold = shop.item();
        final boolean configured = shop.isConfigured() && sold != null && shop.currency() != null;
        return switch (filter) {
            case ALL -> true;
            case ITEM -> configured && sold.getType() == item;
            case WORLD -> world != null && world.getUID().equals(shop.anchor().world());
            case FROZEN -> shop.frozen();
            case UNCONFIGURED -> !configured;
        };
    }

    private int near(final Player player, final int radius) {
        final Location here = player.getLocation();
        final List<Shop> found = new ArrayList<>();
        for (final Shop shop : this.service.registry().all()) {
            final Location at = shop.anchor().center();
            if (at != null && at.getWorld().equals(here.getWorld()) && at.distanceSquared(here) <= (double) radius * radius) {
                found.add(shop);
            }
        }
        found.sort(java.util.Comparator.comparingDouble(s -> {
            final Location at = s.anchor().center();
            return at == null ? Double.MAX_VALUE : at.distanceSquared(here);
        }));
        this.printShops(player, "oshops.list.header-near", Argument.component("radius", this.number(radius, player)), found, 1, here);
        return Command.SINGLE_SUCCESS;
    }

    private void printShops(final CommandSender sender, final String headerKey, final ComponentLike headerArg, final List<Shop> shops,
                            final int page, final @Nullable Location from) {
        if (shops.isEmpty()) {
            send(sender, Msg.of("oshops.list.empty"), null);
            return;
        }
        final int pages = (shops.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        final int p = Math.min(page, pages);
        sender.sendMessage(Msg.of(headerKey, headerArg, Argument.component("page", this.number(p, sender)),
            Argument.component("pages", this.number(pages, sender)), Argument.component("count", this.number(shops.size(), sender))));
        final boolean canTp = sender instanceof Player && Permissions.has(sender, Permissions.TP);
        final boolean canInspect = Permissions.has(sender, Permissions.INSPECT);
        for (final Shop shop : shops.subList((p - 1) * PAGE_SIZE, Math.min(shops.size(), p * PAGE_SIZE))) {
            final String id = ShopArgument.shortId(shop.id());
            final Component idText = canTp ? clickable("#" + id, ClickEvent.runCommand("/" + ROOT + " tp " + shop.id()), "oshops.list.click-tp")
                : canInspect ? clickable("#" + id, ClickEvent.runCommand("/" + ROOT + " inspect " + shop.id()), "oshops.list.click-info")
                : Component.text("#" + id, Palette.MUTED);
            Component status = this.status(shop);
            if (from != null) {
                final Location at = shop.anchor().center();
                if (at != null) {
                    status = status.append(Msg.of("oshops.list.distance",
                        Argument.component("distance", this.number(Math.round(at.distance(from)), sender))));
                }
            }
            sender.sendMessage(Msg.of("oshops.list.entry",
                Argument.component("id", idText),
                Argument.component("selling", this.describe(shop, sender)),
                Argument.string("owner", shop.ownerName()),
                Argument.component("location", this.texts().location(shop.anchor())),
                Argument.component("status", status)));
        }
    }

    private Component describe(final Shop shop, final CommandSender viewer) {
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        if (!shop.isConfigured() || item == null || currency == null) {
            return Msg.of("oshops.list.unconfigured");
        }
        return Msg.of("oshops.list.selling",
            Argument.component("items", this.items(shop.amount(), this.service.names().of(item), viewer)),
            Argument.component("price", this.items(shop.price(), this.service.names().of(currency), viewer)));
    }

    private Component status(final Shop shop) {
        if (shop.frozen()) {
            return Msg.of("oshops.list.status-frozen");
        }
        if (!shop.anchor().isLoaded() || !shop.isConfigured()) {
            return Component.empty();
        }
        return this.service.stockTrades(shop) > 0 ? Component.empty() : Msg.of("oshops.list.status-empty");
    }

    /** Shows the details on the shop's thread, where its stock can be read. */
    private int inspect(final CommandSender sender, final Shop shop) {
        this.service.onShopThread(shop, this.guarded(sender, "shop inspect " + shop.id(), () -> this.inspectNow(sender, shop)));
        return Command.SINGLE_SUCCESS;
    }

    private void inspectNow(final CommandSender sender, final Shop shop) {
        sender.sendMessage(Msg.of("oshops.inspect.header", Argument.string("id", shop.id().toString())));
        sender.sendMessage(Msg.of("oshops.inspect.owner", Argument.string("owner", shop.ownerName()), Argument.string("uuid", shop.owner().toString())));
        Component location = this.texts().location(shop.anchor());
        if (sender instanceof Player && Permissions.has(sender, Permissions.TP)) {
            location = location.color(Palette.PRIMARY).clickEvent(ClickEvent.runCommand("/" + ROOT + " tp " + shop.id()))
                .hoverEvent(HoverEvent.showText(Msg.of("oshops.list.click-tp")));
        }
        sender.sendMessage(Msg.of("oshops.inspect.location", Argument.component("location", location),
            Argument.component("type", Msg.of(shop.extension() != null ? "oshops.inspect.type-double" : "oshops.inspect.type-" + shop.type().id()))));
        sender.sendMessage(Msg.of("oshops.inspect.created", Argument.component("time", this.time(shop.createdAt(), sender))));
        sender.sendMessage(Msg.of("oshops.inspect.selling", Argument.component("selling", this.describe(shop, sender))));
        final ItemStack currency = shop.currency();
        if (shop.anchor().ownedHere() && shop.isConfigured() && currency != null) {
            sender.sendMessage(Msg.of("oshops.inspect.stock",
                Argument.component("trades", this.number(Math.max(0, this.service.stockTrades(shop)), sender)),
                Argument.component("earned", this.items(this.service.currencyInShop(shop), this.service.names().of(currency), sender))));
        }
        sender.sendMessage(Msg.of(shop.frozen() ? "oshops.inspect.frozen" : "oshops.inspect.active"));
    }

    /** Teleports in front of the shop; the reply comes on the player's thread once they are there. */
    private void teleportTo(final Player player, final Shop shop) {
        final Location spot = this.service.teleportSpot(shop);
        if (spot == null) {
            error(player, "oshops.staff.world-missing");
            return;
        }
        player.teleportAsync(spot).thenAccept(ok -> this.service.threads().onPlayer(player, () -> {
            if (ok) {
                success(player, "oshops.staff.teleported", Argument.string("owner", shop.ownerName()));
            }
        }));
    }

    // ================================================================== sales log

    private int ownLog(final CommandContext<CommandSourceStack> ctx, final int page) {
        final CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof final Player player) || !Permissions.has(sender, Permissions.SALES)) {
            error(sender, ctx.getSource().getExecutor() instanceof Player ? "oshops.common.no-permission" : "oshops.common.player-only");
            return 0;
        }
        this.showLog(sender, player.getUniqueId(), player.getName(), page, false);
        return Command.SINGLE_SUCCESS;
    }

    private int otherLog(final CommandContext<CommandSourceStack> ctx, final int page, final boolean purchases) {
        final ShopOwner target = ctx.getArgument("player", ShopOwner.class);
        this.showLog(ctx.getSource().getSender(), target.id(), target.name(), page, purchases);
        return Command.SINGLE_SUCCESS;
    }

    /** {@code sales shop <shop> [page]}: the owner for their own shops, staff for every shop. */
    private int shopLog(final CommandContext<CommandSourceStack> ctx, final int page) {
        final CommandSender sender = ctx.getSource().getSender();
        final Shop shop = ctx.getArgument("shop", Shop.class);
        // The owner reads their own shop as the executor (so /execute as works); staff as themselves.
        final CommandSender reader = Permissions.has(sender, Permissions.SALES_OTHERS) ? sender
            : ctx.getSource().getExecutor() instanceof final Player player ? player : sender;
        if (!this.service.canSeeSales(reader, shop)) {
            if (reader instanceof final Player player && !shop.isOwner(player) && Permissions.has(player, Permissions.SALES)) {
                error(sender, "oshops.shop.not-yours", Argument.string("owner", shop.ownerName()));
            } else {
                error(sender, "oshops.common.no-permission");
            }
            return 0;
        }
        if (!this.service.checkReadable(sender)) {
            return 0;
        }
        final Component header = Msg.of("oshops.log.header-shop", Argument.string("shop", ShopArgument.shortId(shop.id())),
            Argument.string("owner", shop.ownerName()), Argument.component("location", this.texts().location(shop.anchor())),
            Argument.component("page", this.number(page, sender)));
        this.showRows(sender, this.service.storage().transactions().salesOfShop(shop.id(), page, PAGE_SIZE), header, false);
        return Command.SINGLE_SUCCESS;
    }

    private void showLog(final CommandSender sender, final UUID player, final String playerName, final int page, final boolean purchases) {
        if (!this.service.checkReadable(sender)) {
            return;
        }
        final CompletableFuture<List<TransactionRecord>> query = purchases
            ? this.service.storage().transactions().purchasesOf(player, page, PAGE_SIZE)
            : this.service.storage().transactions().salesOf(player, page, PAGE_SIZE);
        this.showRows(sender, query, Msg.of(purchases ? "oshops.log.header-purchases" : "oshops.log.header",
            Argument.string("owner", playerName), Argument.component("page", this.number(page, sender))), purchases);
    }

    /** Prints a page of the sales log under {@code header}. */
    private void showRows(final CommandSender sender, final CompletableFuture<List<TransactionRecord>> query, final Component header,
                          final boolean purchases) {
        // The storage answers on its own thread; the reply is built on the global thread.
        query.thenAcceptAsync(rows -> {
            if (rows.isEmpty()) {
                send(sender, Msg.of(purchases ? "oshops.log.empty-purchases" : "oshops.log.empty"), null);
                return;
            }
            sender.sendMessage(header);
            for (final TransactionRecord row : rows) {
                sender.sendMessage(Msg.of(purchases ? "oshops.log.purchase-entry" : "oshops.log.entry",
                    Argument.component("time", this.time(row.time(), sender)),
                    Argument.string("buyer", row.buyerName()),
                    Argument.string("owner", nameOf(row.owner())),
                    Argument.component("items", this.items(row.itemAmount(), this.itemName(row.item()), sender)),
                    Argument.component("price", this.items(row.priceTotal(), this.itemName(row.currency()), sender))));
            }
        }, this.service.threads().global()).exceptionally(error -> {
            this.plugin.getSLF4JLogger().error("Could not read the sales log for " + sender.getName(), error);
            error(sender, "oshops.staff.storage-error"); // safe from any thread
            return null;
        });
    }

    private Component itemName(final byte[] bytes) {
        return this.service.storedItemName(bytes);
    }

    // ================================================================== single-shop moderation

    private int open(final Player player, final Shop shop) {
        final Inventory inv = this.service.inventory(shop);
        if (inv == null) {
            error(player, "oshops.staff.look-at-shop");
            return 0;
        }
        Threads.forPlayer(player, () -> player.openInventory(inv));
        return Command.SINGLE_SUCCESS;
    }

    private int transfer(final CommandSender sender, final Shop shop, final ShopOwner target) {
        final String oldName = shop.ownerName();
        if (!this.service.transfer(sender, shop, target.id(), target.name())) {
            return 0;
        }
        success(sender, "oshops.staff.transferred", Argument.string("from", oldName), Argument.string("to", target.name()));
        this.plugin.getSLF4JLogger().info(sender.getName() + " transferred shop " + shop.id() + " from " + oldName + " to " + target.name() + ".");
        return Command.SINGLE_SUCCESS;
    }

    private int freeze(final CommandSender sender, final Shop shop, final boolean frozen) {
        if (shop.frozen() == frozen) {
            error(sender, frozen ? "oshops.staff.already-frozen" : "oshops.staff.not-frozen");
            return 0;
        }
        if (!this.service.setFrozen(sender, shop, frozen)) {
            return 0;
        }
        success(sender, frozen ? "oshops.staff.frozen" : "oshops.staff.unfrozen", Argument.string("owner", shop.ownerName()));
        this.service.notifyOwner(shop, locale -> Msg.of(frozen ? "oshops.notify.frozen" : "oshops.notify.unfrozen",
            Argument.component("location", this.texts().location(shop.anchor()))), true, frozen ? Sounds.WARN : Sounds.SUCCESS);
        this.plugin.getSLF4JLogger().info(sender.getName() + (frozen ? " froze" : " unfroze") + " shop " + shop.id() + " of " + shop.ownerName() + ".");
        return Command.SINGLE_SUCCESS;
    }

    private int remove(final CommandSender sender, final Shop shop, final boolean confirmed) {
        final Component location = this.texts().location(shop.anchor());
        return this.confirmFirst(sender, confirmed, Msg.of("oshops.staff.remove-title"),
            Msg.of("oshops.staff.remove-body", Argument.string("owner", shop.ownerName()), Argument.component("location", location)), () -> {
                if (this.service.registry().byId(shop.id()) == null) {
                    error(sender, "oshops.shop.gone");
                    return;
                }
                if (!this.service.remove(sender, shop)) {
                    return;
                }
                success(sender, "oshops.staff.removed", Argument.string("owner", shop.ownerName()));
                this.service.notifyOwner(shop, locale -> Msg.of("oshops.notify.removed", Argument.component("location", location)), true, Sounds.WARN);
                this.plugin.getSLF4JLogger().info(sender.getName() + " removed shop " + shop.id() + " of " + shop.ownerName() + " at " + shop.anchor() + ".");
            });
    }

    // ================================================================== moving

    private int pickup(final Player player, final Shop shop) {
        final PackedShop packed = this.service.pack(player, shop);
        if (packed == null) {
            if (this.service.storage().writable() && Permissions.has(player, Permissions.MOVE)) {
                error(player, "oshops.staff.look-at-shop");
            }
            return 0;
        }
        this.giveItem(player, this.service.packedItem(packed));
        success(player, "oshops.staff.picked-up", Argument.string("owner", packed.ownerName()));
        this.plugin.getSLF4JLogger().info(player.getName() + " picked up shop " + packed.id() + " of " + packed.ownerName() + " at " + shop.anchor() + ".");
        return Command.SINGLE_SUCCESS;
    }

    private int packedList(final CommandSender sender, final int page) {
        final List<PackedShop> all = new ArrayList<>(this.service.packedShops());
        if (all.isEmpty()) {
            send(sender, Msg.of("oshops.packed.empty"), null);
            return Command.SINGLE_SUCCESS;
        }
        final int pages = (all.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        final int p = Math.min(page, pages);
        sender.sendMessage(Msg.of("oshops.packed.header", Argument.component("page", this.number(p, sender)),
            Argument.component("pages", this.number(pages, sender)), Argument.component("count", this.number(all.size(), sender))));
        final boolean canGive = sender instanceof Player;
        for (final PackedShop packed : all.subList((p - 1) * PAGE_SIZE, Math.min(all.size(), p * PAGE_SIZE))) {
            final String id = ShopArgument.shortId(packed.id());
            final Component idText = canGive
                ? clickable("#" + id, ClickEvent.runCommand("/" + ROOT + " packed give " + packed.id()), "oshops.packed.click")
                : Component.text("#" + id, Palette.MUTED);
            sender.sendMessage(Msg.of("oshops.packed.entry",
                Argument.component("id", idText),
                Argument.string("owner", packed.ownerName()),
                Argument.string("by", packed.packedBy()),
                Argument.component("time", this.time(packed.packedAt(), sender))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int packedGive(final Player player, final PackedShop packed) {
        if (!Permissions.has(player, Permissions.MOVE)) {
            error(player, "oshops.common.no-permission");
            return 0;
        }
        this.giveItem(player, this.service.packedItem(packed));
        final ActionLog.Entry line = this.service.logEntry("PACKED_ITEM_GIVEN", player);
        if (line != null) {
            line.with("packed", packed.id()).player("owner", packed.ownerName(), packed.owner()).write();
        }
        Texts.send(player, Msg.of("oshops.staff.packed-given", Argument.string("owner", packed.ownerName())), Sounds.RECEIVE);
        return Command.SINGLE_SUCCESS;
    }

    private void giveItem(final Player player, final ItemStack stack) {
        this.service.threads().onPlayer(player, () -> player.getInventory().addItem(stack).values()
            .forEach(left -> player.getWorld().dropItemNaturally(player.getLocation(), left)));
    }

    // ================================================================== bulk moderation (confirmed first)

    private int purge(final CommandSender sender, final ShopOwner owner, final boolean confirmed) {
        final List<Shop> shops = this.service.shopsOf(owner.id());
        if (shops.isEmpty()) {
            send(sender, Msg.of("oshops.list.empty"), null);
            return 0;
        }
        return this.confirmFirst(sender, confirmed, Msg.of("oshops.staff.purge-title", Argument.string("owner", owner.name())),
            Msg.of("oshops.staff.purge-body", Argument.component("count", this.number(shops.size(), sender)), Argument.string("owner", owner.name())),
            () -> {
                final int removed = this.service.purge(sender, this.service.shopsOf(owner.id()), "purge");
                if (removed < 0) {
                    return;
                }
                success(sender, "oshops.staff.purged", Argument.component("count", this.number(removed, sender)), Argument.string("owner", owner.name()));
                this.plugin.getSLF4JLogger().info(sender.getName() + " purged " + removed + " shop(s) of " + owner.name() + ".");
            });
    }

    /** Owners who haven't been online for {@code days} days (never-seen players are left alone). */
    private Map<UUID, String> inactiveOwners(final int days) {
        final long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days);
        final Map<UUID, String> inactive = new LinkedHashMap<>();
        for (final Shop shop : this.service.registry().all()) {
            if (inactive.containsKey(shop.owner())) {
                continue;
            }
            final OfflinePlayer owner = Bukkit.getOfflinePlayer(shop.owner());
            final long lastSeen = owner.getLastSeen();
            if (!owner.isOnline() && lastSeen > 0 && lastSeen < cutoff) {
                inactive.put(shop.owner(), shop.ownerName());
            }
        }
        return inactive;
    }

    private int prune(final CommandSender sender, final int days, final boolean confirmed) {
        final Map<UUID, String> inactive = this.inactiveOwners(days);
        int shops = 0;
        for (final UUID id : inactive.keySet()) {
            shops += this.service.shopsOf(id).size();
        }
        if (shops == 0) {
            send(sender, Msg.of("oshops.staff.nothing-to-prune", Argument.component("days", this.number(days, sender))), null);
            return 0;
        }
        final String names = String.join(", ", inactive.values().stream().limit(10).toList()) + (inactive.size() > 10 ? ", …" : "");
        return this.confirmFirst(sender, confirmed, Msg.of("oshops.staff.prune-title"),
            Msg.of("oshops.staff.prune-body", Argument.component("count", this.number(shops, sender)),
                Argument.component("owners", this.number(inactive.size(), sender)), Argument.component("days", this.number(days, sender)),
                Argument.string("names", names)), () -> {
                final Map<UUID, String> now = this.inactiveOwners(days);
                final List<Shop> targets = new ArrayList<>();
                for (final UUID id : now.keySet()) {
                    targets.addAll(this.service.shopsOf(id));
                }
                final int removed = this.service.purge(sender, targets, "prune");
                if (removed < 0) {
                    return;
                }
                success(sender, "oshops.staff.pruned", Argument.component("count", this.number(removed, sender)),
                    Argument.component("owners", this.number(now.size(), sender)));
                this.plugin.getSLF4JLogger().info(sender.getName() + " pruned " + removed + " shop(s) of " + now.size()
                    + " player(s) inactive for " + days + "+ days.");
            });
    }

    private int cleanup(final CommandSender sender, final boolean confirmed) {
        final List<Shop> orphaned = new ArrayList<>();
        for (final Shop shop : this.service.registry().all()) {
            final World world = shop.anchor().bukkitWorld();
            if (world == null) {
                orphaned.add(shop);
            }
        }
        if (orphaned.isEmpty()) {
            send(sender, Msg.of("oshops.staff.cleanup-nothing"), null);
            return 0;
        }
        return this.confirmFirst(sender, confirmed, Msg.of("oshops.staff.cleanup-title"),
            Msg.of("oshops.staff.cleanup-body", Argument.component("count", this.number(orphaned.size(), sender))), () -> {
                final int removed = this.service.deleteOrphans(sender, orphaned);
                if (removed < 0) {
                    return;
                }
                success(sender, "oshops.staff.cleaned", Argument.component("count", this.number(removed, sender)));
                this.plugin.getSLF4JLogger().info(sender.getName() + " removed " + removed + " shop(s) in worlds that no longer exist.");
            });
    }

    // ================================================================== give

    private int give(final CommandContext<CommandSourceStack> ctx, final ShopType type, final int amount) throws CommandSyntaxException {
        final List<Player> targets = ctx.getArgument("player", PlayerSelectorArgumentResolver.class).resolve(ctx.getSource());
        final CommandSender sender = ctx.getSource().getSender();
        int given = 0;
        for (final Player target : targets) {
            if (!this.service.giveShopItems(sender, target, type, amount)) {
                return 0;
            }
            final ItemStack stack = this.service.items().create(type, amount);
            success(sender, "oshops.staff.given", Argument.component("items", this.items(amount, this.service.names().of(stack), sender)),
                Argument.string("player", target.getName()));
            given++;
        }
        return given;
    }
}
