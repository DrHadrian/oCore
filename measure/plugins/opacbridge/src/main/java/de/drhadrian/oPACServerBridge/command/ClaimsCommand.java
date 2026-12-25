package de.drhadrian.oPACServerBridge.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oPACServerBridge.ActingContext;
import de.drhadrian.oPACServerBridge.Main;
import de.drhadrian.oPACServerBridge.PlayerView;
import de.drhadrian.oPACServerBridge.claims.ClaimService;
import de.drhadrian.oPACServerBridge.claims.ClaimStorage;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.log.ClaimLog;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.log.HistoryQuery;
import de.drhadrian.oPACServerBridge.net.Protocol;
import de.drhadrian.oPACServerBridge.storage.StorageConfig;
import de.drhadrian.oPACServerBridge.text.Msg;
import de.drhadrian.oPACServerBridge.text.Palette;
import de.drhadrian.oPACServerBridge.ui.Dialogs;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

/** The {@code /claims} command tree (Paper Brigadier API). Executors only delegate; all text is in the lang files. */
public final class ClaimsCommand {
    public static final String ROOT = "claims";

    private final Main plugin;

    public ClaimsCommand(Main plugin) {
        this.plugin = plugin;
    }

    private record HelpEntry(String usage, Predicate<CommandSender> visible, String description) {
    }

    private List<HelpEntry> helpEntries() {
        return List.of(
                new HelpEntry("/claims help", has(Permissions.HELP), "help"),
                new HelpEntry("/claims info", has(Permissions.INFO), "info"),
                new HelpEntry("/claims overview", has(Permissions.OVERVIEW), "overview"),
                new HelpEntry("/claims claim", has(Permissions.CLAIM), "claim"),
                new HelpEntry("/claims unclaim", has(Permissions.UNCLAIM), "unclaim"),
                new HelpEntry("/claims unclaimall", has(Permissions.UNCLAIM_ALL), "unclaimall"),
                new HelpEntry("/claims color <hex|reset>", has(Permissions.COLOR), "color"),
                new HelpEntry("/claims name <title|reset>", has(Permissions.NAME), "name"),
                new HelpEntry("/claims history [page]", has(Permissions.HISTORY), "history"),
                new HelpEntry("/claims history player <player> [page]", has(Permissions.HISTORY_OTHERS), "history-player"),
                new HelpEntry("/claims history here [page]", has(Permissions.HISTORY_OTHERS), "history-here"),
                new HelpEntry("/claims admin", this::mayUseAdmin, "admin"),
                new HelpEntry("/claims version", has(Permissions.VERSION), "version"),
                new HelpEntry("/claims reload", has(Permissions.RELOAD), "reload"),
                new HelpEntry("/claims status", has(Permissions.STATUS), "status"),
                new HelpEntry("/claims storage", has(Permissions.STORAGE), "storage"));
    }

    private static Predicate<CommandSender> has(String permission) {
        return sender -> Permissions.has(sender, permission);
    }

    private boolean mayUseAdmin(CommandSender sender) {
        return Permissions.has(sender, Permissions.ADMIN_SERVER) || Permissions.has(sender, Permissions.ADMIN_IMPERSONATE);
    }

    // ------------------------------------------------------------------ tree

    public LiteralCommandNode<CommandSourceStack> build() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(ROOT)
                .requires(source -> Permissions.any(source.getSender()))
                .executes(ctx -> helpOrDeny(ctx.getSource().getSender()));

        root.then(node("help", Permissions.HELP).executes(ctx -> help(ctx.getSource().getSender())));
        root.then(node("info", Permissions.INFO).executes(ctx -> info(ctx.getSource().getSender())));
        root.then(node("version", Permissions.VERSION).executes(ctx -> version(ctx.getSource().getSender())));
        root.then(node("reload", Permissions.RELOAD).executes(ctx -> reload(ctx.getSource().getSender())));
        root.then(node("status", Permissions.STATUS).executes(ctx -> status(ctx.getSource().getSender())));

        root.then(node("overview", Permissions.OVERVIEW).executes(player(this::overview)));
        root.then(node("claim", Permissions.CLAIM)
                .executes(player((p, v) -> singleChunk(p, v, Protocol.ACTION_CLAIM))));
        root.then(node("unclaim", Permissions.UNCLAIM)
                .executes(player((p, v) -> singleChunk(p, v, Protocol.ACTION_UNCLAIM))));
        root.then(node("unclaimall", Permissions.UNCLAIM_ALL).executes(player(this::unclaimAll)));

        root.then(node("color", Permissions.COLOR)
                .then(Commands.literal("reset").executes(player((p, v) -> color(p, v, null))))
                .then(Commands.argument("hex", new HexColorArgument())
                        .executes(ctx -> {
                            Integer hex = ctx.getArgument("hex", Integer.class);
                            return player((p, v) -> color(p, v, hex)).run(ctx);
                        })));

        root.then(node("name", Permissions.NAME)
                .then(Commands.literal("reset").executes(player((p, v) -> claimName(p, v, null))))
                .then(Commands.argument("title", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String title = StringArgumentType.getString(ctx, "title");
                            return player((p, v) -> claimName(p, v, title)).run(ctx);
                        })));

        root.then(Commands.literal("history")
                .requires(source -> Permissions.has(source.getSender(), Permissions.HISTORY)
                        || Permissions.has(source.getSender(), Permissions.HISTORY_OTHERS))
                .executes(ctx -> historyOwn(ctx, 1))
                .then(Commands.argument("page", IntegerArgumentType.integer(1, MAX_PAGE))
                        .executes(ctx -> historyOwn(ctx, IntegerArgumentType.getInteger(ctx, "page"))))
                .then(Commands.literal("player")
                        .requires(source -> Permissions.has(source.getSender(), Permissions.HISTORY_OTHERS))
                        .then(Commands.argument("player", new OwnerArgument(plugin))
                                .executes(ctx -> historyOf(ctx, 1))
                                .then(Commands.argument("page", IntegerArgumentType.integer(1, MAX_PAGE))
                                        .executes(ctx -> historyOf(ctx, IntegerArgumentType.getInteger(ctx, "page"))))))
                .then(Commands.literal("here")
                        .requires(source -> Permissions.has(source.getSender(), Permissions.HISTORY_OTHERS))
                        .executes(ctx -> historyHere(ctx, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1, MAX_PAGE))
                                .executes(ctx -> historyHere(ctx, IntegerArgumentType.getInteger(ctx, "page"))))));

        root.then(Commands.literal("admin")
                .requires(source -> mayUseAdmin(source.getSender()))
                .executes(player(this::adminStatus))
                .then(Commands.literal("self").executes(player(this::adminSelf)))
                .then(Commands.literal("server")
                        .requires(source -> Permissions.has(source.getSender(), Permissions.ADMIN_SERVER))
                        .executes(player(this::adminServer)))
                .then(Commands.literal("as")
                        .requires(source -> Permissions.has(source.getSender(), Permissions.ADMIN_IMPERSONATE))
                        .then(Commands.argument("player", new OwnerArgument(plugin))
                                .executes(ctx -> {
                                    String name = ctx.getArgument("player", String.class);
                                    return player((p, v) -> adminAs(p, v, name)).run(ctx);
                                }))));

        root.then(node("storage", Permissions.STORAGE)
                .executes(ctx -> storageInfo(ctx.getSource().getSender()))
                .then(Commands.literal("migrate")
                        .then(Commands.argument("from", new StorageTypeArgument())
                                .then(Commands.argument("to", new StorageTypeArgument())
                                        .executes(ctx -> migrate(ctx, false))
                                        .then(Commands.literal("confirm").executes(ctx -> migrate(ctx, true))))))
                .then(Commands.literal("switch")
                        .then(Commands.argument("type", new StorageTypeArgument())
                                .executes(ctx -> {
                                    CommandSender sender = ctx.getSource().getSender();
                                    String type = ctx.getArgument("type", String.class);
                                    return onGlobal(sender, () -> plugin.storage().switchTo(sender, type));
                                }))));
        return root.build();
    }

    private static LiteralArgumentBuilder<CommandSourceStack> node(String literal, String permission) {
        return Commands.literal(literal).requires(source -> Permissions.has(source.getSender(), permission));
    }

    // ------------------------------------------------------------------ plumbing

    /** A command for a player: the player to answer, and what was read from them on their own thread. */
    private interface PlayerAction {
        void run(Player player, PlayerView view);
    }

    /**
     * Runs the action for the executing player ("/execute as" is honored); everybody else gets a message.
     * The player is read on their own thread, then the action runs on the global thread, which owns the claims
     * (both at once on Paper). Arguments are read from the context before that.
     */
    private Command<CommandSourceStack> player(PlayerAction action) {
        return ctx -> {
            CommandSourceStack source = ctx.getSource();
            CommandSender sender = source.getSender();
            Player player = source.getExecutor() instanceof Player executor ? executor
                    : sender instanceof Player senderPlayer ? senderPlayer : null;
            if (player == null) {
                Reply.error(sender, "opacbridge.common.player-only");
                return 0;
            }
            plugin.withView(player, view -> {
                try {
                    action.run(player, view);
                } catch (RuntimeException e) {
                    plugin.getSLF4JLogger().error("Command failed", e);
                    Reply.error(sender, "opacbridge.common.internal-error");
                }
            });
            return Command.SINGLE_SUCCESS;
        };
    }

    /** Runs an admin command on the global thread (at once for the console), answering errors like any command. */
    private int onGlobal(CommandSender sender, Runnable work) {
        plugin.threads().onGlobal(() -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                plugin.getSLF4JLogger().error("Command failed", e);
                Reply.error(sender, "opacbridge.common.internal-error");
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    private static Component command(String text) {
        return Component.text(text, Palette.PRIMARY)
                .clickEvent(ClickEvent.suggestCommand(text))
                .hoverEvent(HoverEvent.showText(Msg.of("opacbridge.common.click-to-insert")));
    }

    private boolean frozen(CommandSender sender) {
        if (plugin.frozen()) {
            Reply.warn(sender, "opacbridge.storage.busy");
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ help, info, version, reload, status

    private int helpOrDeny(CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Reply.error(sender, "opacbridge.common.no-permission");
            return 0;
        }
        return help(sender);
    }

    private int help(CommandSender sender) {
        Reply.plain(sender, "opacbridge.common.help-header");
        for (HelpEntry entry : helpEntries()) {
            if (entry.visible().test(sender)) {
                Reply.plain(sender, "opacbridge.common.help-line", Argument.component("command", command(entry.usage())),
                        Argument.component("description", Component.translatable("opacbridge.description." + entry.description())));
            }
        }
        return Command.SINGLE_SUCCESS;
    }

    private int info(CommandSender sender) {
        Reply.plain(sender, "opacbridge.info.line-1");
        Reply.plain(sender, "opacbridge.info.line-2");
        Reply.plain(sender, "opacbridge.info.line-3");
        Reply.plain(sender, "opacbridge.common.info-footer", Argument.string("version", plugin.getPluginMeta().getVersion()),
                Argument.string("authors", String.join(", ", plugin.getPluginMeta().getAuthors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(CommandSender sender) {
        Reply.plain(sender, "opacbridge.common.version", Argument.string("plugin", plugin.getPluginMeta().getName()),
                Argument.string("version", plugin.getPluginMeta().getVersion()),
                Argument.string("server", plugin.getServer().getMinecraftVersion()),
                Argument.string("authors", String.join(", ", plugin.getPluginMeta().getAuthors())));
        return Command.SINGLE_SUCCESS;
    }

    /** Reloads on the global thread; the reply (reloaded, or reloaded with problems) comes from the reload checks. */
    private int reload(CommandSender sender) {
        return onGlobal(sender, () -> {
            plugin.openDialogs().closeAll();
            plugin.reloadBridgeConfig(sender);
            plugin.diagnostics().afterReload(sender);
        });
    }

    /**
     * Every check, started on the global thread (it owns the state the checks read); the storage check talks to the
     * database off the game threads, and the lines are sent from the global thread.
     */
    private int status(CommandSender sender) {
        return onGlobal(sender, () -> plugin.diagnostics().status(sender));
    }

    // ------------------------------------------------------------------ claiming

    private void singleChunk(Player player, PlayerView view, int action) {
        if (frozen(player)) {
            return;
        }
        int cx = view.chunkX();
        int cz = view.chunkZ();
        Protocol.ClaimRequest request = new Protocol.ClaimRequest(0, action, view.dimension(), cx, cz, cx, cz);
        ClaimService.Outcome outcome = plugin.handleRequest(view, request);

        boolean claiming = action == Protocol.ACTION_CLAIM;
        if (outcome.changed() > 0) {
            Reply.success(player, claiming ? "opacbridge.claim.claimed" : "opacbridge.claim.unclaimed",
                    Argument.string("x", Integer.toString(cx)), Argument.string("z", Integer.toString(cz)));
        } else if (outcome.status() == Protocol.STATUS_OK) {
            Reply.warn(player, claiming ? "opacbridge.claim.already-yours" : "opacbridge.claim.not-claimed");
        } else if (outcome.note() != null) {
            Reply.error(player, "opacbridge.claim.failed", Argument.component("reason", resultComponent(outcome.note())));
        } else {
            Reply.error(player, "opacbridge.common.internal-error");
        }
    }

    /** The reason of a refused request as an (unstyled) translatable component. */
    public static Component resultComponent(ClaimService.Note note) {
        List<ComponentLike> args = new ArrayList<>();
        for (int i = 0; i < note.args().size(); i++) {
            args.add(Argument.string(argumentName(note.key(), i), note.args().get(i)));
        }
        return Component.translatable("opacbridge.result." + note.key(), args);
    }

    /** Names of the positional note arguments, matching the placeholders in the lang files. */
    public static String argumentName(String key, int index) {
        return switch (key) {
            case "unknown-dimension" -> "dimension";
            case "too-large", "too-far" -> "max";
            case "limit-reached" -> "limit";
            default -> "count";
        };
    }

    private void overview(Player player, PlayerView view) {
        ClaimStore store = plugin.store();
        UUID id = view.id();
        Locale locale = view.locale();
        int limit = view.ownLimit();
        ClaimStore.Owner owner = store.owner(id);
        int color = owner == null ? ClaimStore.defaultColor(id) : owner.color;
        Component title = owner == null || owner.claimName.isEmpty()
                ? Component.translatable("opacbridge.overview.default-title") : Component.text(owner.claimName);
        Component swatch = Component.text("██ #" + String.format("%06X", color), TextColor.color(color));

        Reply.plain(player, "opacbridge.overview.header");
        Reply.plain(player, "opacbridge.overview.claims",
                Argument.component("used", plugin.format().integer(store.count(id), locale)),
                Argument.component("limit", limit == Integer.MAX_VALUE
                        ? Component.translatable("opacbridge.overview.unlimited")
                        : plugin.format().integer(limit, locale)));
        Reply.plain(player, "opacbridge.overview.color", Argument.component("swatch", swatch),
                Argument.component("title", title));
        ActingContext context = plugin.contextOf(view);
        if (!context.isSelf()) {
            Reply.plain(player, "opacbridge.overview.acting", Argument.string("name", context.name()),
                    Argument.component("command", command("/claims admin self")));
        }
        int reach = view.ownDistance();
        Reply.plain(player, "opacbridge.overview.reach", Argument.component("reach", reach == 0
                ? Component.translatable("opacbridge.overview.unlimited")
                : Component.translatable("opacbridge.overview.chunks",
                Argument.component("count", plugin.format().integer(reach, locale)))));
        Reply.plain(player, plugin.channel().hasSession(id)
                ? "opacbridge.overview.sync-active" : "opacbridge.overview.sync-missing");
    }

    /** @param value 0xRRGGBB, or null to reset */
    private void color(Player player, PlayerView view, Integer value) {
        if (frozen(player)) {
            return;
        }
        UUID id = view.id();
        ClaimStore store = plugin.store();
        ClaimStore.Owner owner = store.ownerOrCreate(id, view.name());
        owner.color = value == null ? ClaimStore.defaultColor(id) : value;
        store.markDirty();
        if (store.count(id) > 0) {
            plugin.channel().broadcastOwner(id);
        }
        plugin.claimLog().record(ClaimLog.simple(HistoryEntry.COLOR_CHANGED, view.name(), id, id, view.name(),
                value == null ? "reset" : String.format("#%06X", owner.color)));
        Reply.success(player, "opacbridge.color.set", Argument.component("swatch",
                Component.text("#" + String.format("%06X", owner.color), TextColor.color(owner.color))));
    }

    /** @param title the new title, or null to reset */
    private void claimName(Player player, PlayerView view, String title) {
        if (frozen(player)) {
            return;
        }
        UUID id = view.id();
        ClaimStore store = plugin.store();
        ClaimStore.Owner owner = store.ownerOrCreate(id, view.name());
        owner.claimName = title == null ? "" : ClaimStorage.sanitize(title, ClaimStorage.MAX_CLAIM_NAME);
        store.markDirty();
        if (store.count(id) > 0) {
            plugin.channel().broadcastOwner(id);
        }
        plugin.claimLog().record(ClaimLog.simple(HistoryEntry.TITLE_CHANGED, view.name(), id, id, view.name(),
                owner.claimName));
        if (owner.claimName.isEmpty()) {
            Reply.success(player, "opacbridge.name.reset");
        } else {
            Reply.success(player, "opacbridge.name.set", Argument.string("title", owner.claimName));
        }
    }

    private void unclaimAll(Player player, PlayerView view) {
        if (frozen(player)) {
            return;
        }
        UUID id = view.id();
        Locale locale = view.locale();
        int count = plugin.store().count(id);
        if (count == 0) {
            Reply.warn(player, "opacbridge.claim.none");
            return;
        }
        Dialogs.confirmDestructive(plugin, player, Msg.of("opacbridge.unclaimall.title"),
                Msg.of("opacbridge.unclaimall.body", Argument.component("count", plugin.format().integer(count, locale))),
                Permissions.UNCLAIM_ALL,
                () -> { // global thread, after the permission was checked again
                    try {
                        if (frozen(player)) {
                            return;
                        }
                        int now = plugin.store().count(id);
                        if (now == 0) {
                            Reply.warn(player, "opacbridge.claim.none");
                            return;
                        }
                        List<ClaimService.Change> removed = plugin.service().unclaimAll(id);
                        plugin.channel().broadcastChanges(removed);
                        for (ClaimService.Change change : removed) {
                            plugin.claimLog().record(ClaimLog.unclaimAll(view.name(), id, id, view.name(),
                                    change.dimension(), change.chunks().length));
                        }
                        Reply.success(player, "opacbridge.claim.removed-all",
                                Argument.component("count", plugin.format().integer(now, locale)));
                    } catch (RuntimeException e) {
                        plugin.getSLF4JLogger().error("Removing all claims of " + view.name() + " (" + id + ") failed", e);
                        Reply.error(player, "opacbridge.common.internal-error");
                    }
                });
    }

    // ------------------------------------------------------------------ admin

    private void adminStatus(Player player, PlayerView view) {
        ActingContext context = plugin.contextOf(view);
        if (context.isSelf()) {
            Reply.plain(player, "opacbridge.admin.status-self");
        } else {
            Reply.plain(player, "opacbridge.admin.status-other", Argument.string("name", context.name()));
        }
        StringBuilder usage = new StringBuilder("/claims admin self");
        if (view.adminServer()) {
            usage.append("|server");
        }
        if (view.adminImpersonate()) {
            usage.append("|as <player>");
        }
        Reply.plain(player, "opacbridge.admin.usage", Argument.component("usage", command(usage.toString())));
    }

    private void adminSelf(Player player, PlayerView view) {
        boolean wasOther = !plugin.contextOf(view).isSelf();
        plugin.setContext(view, ActingContext.SELF);
        if (wasOther) {
            logActingAs(view, view.id(), view.name(), "self");
        }
        Reply.success(player, "opacbridge.admin.now-self");
    }

    private void logActingAs(PlayerView view, UUID owner, String ownerName, String kind) {
        plugin.claimLog().record(ClaimLog.simple(HistoryEntry.ACTING_AS, view.name(), view.id(), owner, ownerName,
                kind));
    }

    private void adminServer(Player player, PlayerView view) {
        if (!view.adminServer()) { // the permission may have been taken away since the command was parsed
            Reply.error(player, "opacbridge.common.no-permission");
            return;
        }
        plugin.setContext(view, plugin.serverContext());
        logActingAs(view, Main.SERVER_OWNER_ID, plugin.config().serverClaimName(), "server");
        Reply.success(player, "opacbridge.admin.now-server", Argument.string("name", plugin.config().serverClaimName()),
                Argument.component("command", command("/claims admin self")));
    }

    private void adminAs(Player player, PlayerView view, String name) {
        if (!view.adminImpersonate()) { // the permission may have been taken away since the command was parsed
            Reply.error(player, "opacbridge.common.no-permission");
            return;
        }
        ActingContext target = resolveTarget(name);
        if (target == null) {
            Reply.error(player, "opacbridge.admin.unknown-owner", Argument.string("name", name));
            return;
        }
        if (target.id().equals(view.id())) {
            boolean wasOther = !plugin.contextOf(view).isSelf();
            plugin.setContext(view, ActingContext.SELF);
            if (wasOther) {
                logActingAs(view, view.id(), view.name(), "self");
            }
            Reply.success(player, "opacbridge.admin.that-is-you");
            return;
        }
        plugin.setContext(view, target);
        logActingAs(view, target.id(), target.name(), "player");
        Reply.success(player, "opacbridge.admin.now-player", Argument.string("name", target.name()),
                Argument.component("command", command("/claims admin self")));
    }

    private ActingContext resolveTarget(String name) {
        Player online = plugin.getServer().getPlayerExact(name);
        if (online != null) {
            return new ActingContext(Protocol.CONTEXT_PLAYER, online.getUniqueId(), online.getName());
        }
        UUID known = plugin.store().findOwnerIdByName(name);
        if (known != null && !known.equals(Main.SERVER_OWNER_ID)) {
            return new ActingContext(Protocol.CONTEXT_PLAYER, known, plugin.store().owner(known).name);
        }
        OfflinePlayer cached = plugin.getServer().getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new ActingContext(Protocol.CONTEXT_PLAYER, cached.getUniqueId(),
                    cached.getName() != null ? cached.getName() : name);
        }
        return null;
    }

    // ------------------------------------------------------------------ storage

    private int storageInfo(CommandSender sender) {
        Reply.plain(sender, "opacbridge.storage.info", Argument.string("type", StorageConfig.displayName(plugin.backend().type())),
                Argument.string("details", plugin.backend().describe()));
        Reply.plain(sender, "opacbridge.storage.migrate-hint",
                Argument.component("command", command("/claims storage migrate <from> <to>")));
        return Command.SINGLE_SUCCESS;
    }

    private int migrate(CommandContext<CommandSourceStack> ctx, boolean confirmed) {
        CommandSender sender = ctx.getSource().getSender();
        String from = ctx.getArgument("from", String.class);
        String to = ctx.getArgument("to", String.class);
        return onGlobal(sender, () -> plugin.storage().migrate(sender, from, to, confirmed));
    }

    // ------------------------------------------------------------------ history

    /** Entries per page, and the highest page number accepted. */
    private static final int PAGE = 8;
    private static final int MAX_PAGE = 1000;

    private int historyOwn(CommandContext<CommandSourceStack> ctx, int page) throws CommandSyntaxException {
        if (!Permissions.has(ctx.getSource().getSender(), Permissions.HISTORY)) {
            Reply.error(ctx.getSource().getSender(), "opacbridge.common.no-permission");
            return 0;
        }
        return player((p, v) -> showHistory(p, new HistoryQuery.ByPlayer(v.id()),
                Msg.of("opacbridge.history.header-own", Argument.string("page", Integer.toString(page))),
                "opacbridge.history.empty-own", page, v.locale(), "/claims history ")).run(ctx);
    }

    private int historyOf(CommandContext<CommandSourceStack> ctx, int page) {
        CommandSender sender = ctx.getSource().getSender();
        String name = ctx.getArgument("player", String.class);
        Locale locale = sender instanceof Player p ? p.locale() : Locale.ENGLISH;
        return onGlobal(sender, () -> { // owner names live in the claim store
            UUID id = resolvePlayer(name);
            if (id == null) {
                Reply.error(sender, "opacbridge.common.player-not-found", Argument.string("player", name));
                return;
            }
            String shown = id.equals(Main.SERVER_OWNER_ID) ? plugin.config().serverClaimName()
                    : plugin.store().owner(id) != null ? plugin.store().owner(id).name : name;
            showHistory(sender, new HistoryQuery.ByPlayer(id),
                    Msg.of("opacbridge.history.header-player", Argument.string("player", shown),
                            Argument.string("page", Integer.toString(page))),
                    "opacbridge.history.empty-player", page, locale, "/claims history player " + name + " ");
        });
    }

    private int historyHere(CommandContext<CommandSourceStack> ctx, int page) throws CommandSyntaxException {
        return player((p, v) -> {
            HistoryQuery.At here = new HistoryQuery.At(v.dimension(), v.chunkX(), v.chunkZ());
            showHistory(p, here, Msg.of("opacbridge.history.header-here",
                            Argument.string("x", Integer.toString(v.chunkX() * 16)),
                            Argument.string("z", Integer.toString(v.chunkZ() * 16)),
                            Argument.string("dimension", HistoryLines.dimension(v.dimension())),
                            Argument.string("page", Integer.toString(page))),
                    "opacbridge.history.empty-here", page, v.locale(), "/claims history here ");
        }).run(ctx);
    }

    /** A player by name: online, known as a claim owner (also the server's name), or known to the server. */
    private UUID resolvePlayer(String name) {
        Player online = plugin.getServer().getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        if (name.equalsIgnoreCase(plugin.config().serverClaimName())) {
            return Main.SERVER_OWNER_ID;
        }
        UUID known = plugin.store().findOwnerIdByName(name);
        if (known != null) {
            return known;
        }
        OfflinePlayer cached = plugin.getServer().getOfflinePlayerIfCached(name);
        return cached != null ? cached.getUniqueId() : null;
    }

    /**
     * Reads one page async (the storage may be a database) and sends it from there: messages are safe from any
     * thread. Entries not saved yet are included, so an action shows up at once.
     */
    private void showHistory(CommandSender to, HistoryQuery query, Component header, String emptyKey, int page,
                             Locale locale, String command) {
        var backend = plugin.backend();
        var log = plugin.claimLog();
        plugin.threads().async().execute(() -> {
            List<HistoryEntry> rows;
            try {
                var pending = log.pendingSnapshot();
                List<HistoryEntry> saved = backend.history(query, 0, page * PAGE + 1);
                rows = de.drhadrian.oPACServerBridge.log.HistoryPages.page(query, pending, saved, page, PAGE);
            } catch (java.io.IOException | RuntimeException e) {
                plugin.getSLF4JLogger().warn("Could not read the claim history: {}", e.getMessage());
                Reply.error(to, "opacbridge.history.unavailable", Argument.string("reason", String.valueOf(e.getMessage())));
                return;
            }
            if (rows.isEmpty()) {
                Reply.plain(to, page == 1 ? emptyKey : "opacbridge.history.no-page",
                        Argument.string("page", Integer.toString(page)));
                return;
            }
            boolean more = rows.size() > PAGE;
            to.sendMessage(header);
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            for (HistoryEntry entry : rows.subList(0, Math.min(PAGE, rows.size()))) {
                to.sendMessage(HistoryLines.line(entry, locale, zone));
            }
            List<Component> nav = new ArrayList<>();
            if (page > 1) {
                nav.add(pageButton("opacbridge.common.previous-page", command + (page - 1)));
            }
            if (more) {
                nav.add(pageButton("opacbridge.common.next-page", command + (page + 1)));
            }
            if (!nav.isEmpty()) {
                to.sendMessage(Component.text("  ").append(Component.join(
                        net.kyori.adventure.text.JoinConfiguration.separator(Component.text(" · ", Palette.SEPARATOR)),
                        nav)));
            }
        });
    }

    private static Component pageButton(String key, String command) {
        return Msg.of(key).color(Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Msg.of("opacbridge.common.click-to-run")));
    }
}
