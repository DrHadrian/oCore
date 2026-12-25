package de.drhadrian.oModControl.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oModControl.Main;
import de.drhadrian.oModControl.Threads;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Palette;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.function.Predicate;

/**
 * {@code /mods}: one Brigadier tree. Every node checks its permission ({@link Permissions}), so
 * players only see what they may use; the executor checks again before acting.
 */
public final class ModsCommand {

    public static final String ROOT = "mods";

    private final Main plugin;
    private final StorageCommands storage;
    private final HistoryCommands history;
    private final RuleCommands rules;
    private final PlayerCommands players;
    private final QueueCommands queue;
    private final de.drhadrian.oModControl.pack.PackCommands pack;
    private final de.drhadrian.oModControl.pack.UpdateCommands updates;
    private final Threads threads;

    public ModsCommand(final Main plugin, final StorageCommands storage, final HistoryCommands history, final RuleCommands rules,
                       final PlayerCommands players, final QueueCommands queue, final de.drhadrian.oModControl.pack.PackCommands pack,
                       final de.drhadrian.oModControl.pack.UpdateCommands updates, final Threads threads) {
        this.queue = queue;
        this.pack = pack;
        this.updates = updates;
        this.plugin = plugin;
        this.storage = storage;
        this.history = history;
        this.rules = rules;
        this.players = players;
        this.threads = threads;
    }

    // ================================================================== tree

    public LiteralCommandNode<CommandSourceStack> build() {
        final LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(ROOT)
            .requires(src -> Permissions.any(src.getSender()))
            .executes(this.safe(ctx -> this.helpOrDeny(ctx.getSource().getSender())))
            .then(Commands.literal("help").requires(has(Permissions.HELP))
                .executes(this.safe(ctx -> this.help(ctx.getSource().getSender()))))
            .then(Commands.literal("info").requires(has(Permissions.INFO))
                .executes(this.safe(ctx -> this.about(ctx.getSource().getSender()))))
            .then(Commands.literal("version").requires(has(Permissions.VERSION))
                .executes(this.safe(ctx -> this.version(ctx.getSource().getSender()))))
            .then(Commands.literal("reload").requires(has(Permissions.RELOAD))
                .executes(this.safe(ctx -> this.plugin.reload(ctx.getSource().getSender()) ? Command.SINGLE_SUCCESS : 0)))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .then(this.storage.tree(this::safe))
            .then(this.history.tree(this::safe))
            .then(this.queue.tree(this::safe))
            .then(this.pack.tree(this::safe).then(this.updates.publishBranch(this::safe)));
        for (final LiteralArgumentBuilder<CommandSourceStack> branch : this.rules.tree(this::safe)) {
            root.then(branch);
        }
        for (final LiteralArgumentBuilder<CommandSourceStack> branch : this.players.tree(this::safe)) {
            root.then(branch);
        }
        for (final LiteralArgumentBuilder<CommandSourceStack> branch : this.updates.tree(this::safe)) {
            root.then(branch);
        }
        return root.build();
    }

    private static Predicate<CommandSourceStack> has(final String permission) {
        return source -> Permissions.has(source.getSender(), permission);
    }

    /**
     * Every executor goes through this: it runs on the global thread, which owns oModControl's state
     * (Paper: the main thread, so right away; Folia runs a player's command on their region's thread,
     * so it is handed over to the next tick). Unexpected errors are logged with context, the sender
     * gets a short message.
     */
    private Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        final SafeCommand.ErrorHandler<CommandSourceStack> onError = (source, input, error) -> {
            final CommandSender sender = source.getSender();
            this.plugin.getSLF4JLogger().error("Error while running '/" + input + "' for " + who(sender), error);
            Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
        };
        final Command<CommandSourceStack> wrapped = SafeCommand.wrap(command, onError);
        return ctx -> {
            if (Bukkit.isGlobalTickThread()) {
                return wrapped.run(ctx);
            }
            this.threads.global().execute(() -> {
                try {
                    wrapped.run(ctx);
                } catch (final CommandSyntaxException e) {
                    onError.handle(ctx.getSource(), ctx.getInput(), new IllegalStateException(e.getMessage(), e));
                }
            });
            return Command.SINGLE_SUCCESS;
        };
    }

    private static String who(final CommandSender sender) {
        return sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
    }

    private static Component clickable(final String text, final ClickEvent<?> click, final String hoverKey) {
        return Component.text(text, Palette.PRIMARY).clickEvent(click).hoverEvent(HoverEvent.showText(Msg.of(hoverKey)));
    }

    // ================================================================== help, info, version, status

    private record HelpEntry(String usage, String description, String permission) {
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS),
        new HelpEntry("queue", "queue", Permissions.RULES),
        new HelpEntry("add <project> <decision>", "add", Permissions.RULES),
        new HelpEntry("rule <project|file|mod> <id> <decision>", "rule", Permissions.RULES),
        new HelpEntry("remove <project|file|mod> <id>", "remove", Permissions.RULES),
        new HelpEntry("minversion <project> <version|none> [grace-days]", "minversion", Permissions.RULES),
        new HelpEntry("rules [page]", "rules", Permissions.INSPECT),
        new HelpEntry("inspect <player> [page]", "inspect", Permissions.INSPECT),
        new HelpEntry("exempt <player> <minutes> [reason]", "exempt", Permissions.EXEMPT),
        new HelpEntry("unexempt <player>", "unexempt", Permissions.EXEMPT),
        new HelpEntry("pack", "pack", Permissions.PACK),
        new HelpEntry("pack build", "pack-build", Permissions.PACK),
        new HelpEntry("pack import <file>", "pack-import", Permissions.PACK),
        new HelpEntry("pack publish", "pack-publish", Permissions.PACK),
        new HelpEntry("outdated", "outdated", Permissions.PACK),
        new HelpEntry("update [all|project] [optional|now|grace <days>]", "update", Permissions.PACK),
        new HelpEntry("pin <project>", "pin", Permissions.PACK),
        new HelpEntry("unpin <project>", "unpin", Permissions.PACK),
        new HelpEntry("rollback", "rollback", Permissions.PACK),
        new HelpEntry("versioncheck <game>", "versioncheck", Permissions.PACK),
        new HelpEntry("setversion <game>", "setversion", Permissions.PACK),
        new HelpEntry("history [page]", "history", Permissions.HISTORY),
        new HelpEntry("storage migrate <from> <to>", "storage", Permissions.STORAGE));

    /** {@code /mods} without arguments: the help list, with the same permission check as {@code help}. */
    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    private int help(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (!Permissions.has(sender, entry.permission())) {
                continue;
            }
            final String usage = entry.usage();
            final int angle = usage.indexOf(" <");
            final int square = usage.indexOf(" [");
            final int argsAt = angle >= 0 && (square < 0 || angle < square) ? angle : square >= 0 ? square : usage.length();
            final String full = "/" + ROOT + " " + usage;
            final String insert = "/" + ROOT + " " + usage.substring(0, argsAt) + (argsAt < usage.length() ? " " : "");
            final Component command = clickable(full, ClickEvent.suggestCommand(insert), "omodcontrol.common.click-to-insert");
            sender.sendMessage(Msg.of("omodcontrol.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("omodcontrol.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private String authors() {
        final List<String> authors = this.plugin.getPluginMeta().getAuthors();
        return authors == null ? "" : String.join(", ", authors);
    }

    /** What the plugin does, then version and authors (read from plugin.yml, never hardcoded). */
    private int about(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.INFO)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.about.line-1"));
        sender.sendMessage(Msg.of("omodcontrol.about.line-2"));
        sender.sendMessage(Msg.of("omodcontrol.common.info-footer", Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.VERSION)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.common.version", Argument.string("plugin", this.plugin.getPluginMeta().getName()),
            Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    /** Runs every health check (storage ones off the game threads) and shows the result. */
    private int status(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.STATUS)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        this.plugin.diagnostics().status(sender);
        return Command.SINGLE_SUCCESS;
    }
}
