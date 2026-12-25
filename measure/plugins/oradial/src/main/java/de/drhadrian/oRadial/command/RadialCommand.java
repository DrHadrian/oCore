package de.drhadrian.oRadial.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oRadial.Main;
import de.drhadrian.oRadial.Threads;
import de.drhadrian.oRadial.text.Msg;
import de.drhadrian.oRadial.text.Palette;
import de.drhadrian.oRadial.text.Texts;
import de.drhadrian.oRadial.ui.Sounds;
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
 * {@code /radial}: help, info and the admin commands. The menu itself opens in game (sneak +
 * right-click on a player), not by command.
 */
public final class RadialCommand {

    public static final String ROOT = "radial";

    /** One help line: the subcommand, its description key ({@code oradial.description.<name>}) and permission. */
    private record HelpEntry(String usage, String description, String permission) {
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS));

    private final Main plugin;
    private final Threads threads;

    public RadialCommand(final Main plugin, final Threads threads) {
        this.plugin = plugin;
        this.threads = threads;
    }

    public LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal(ROOT)
            .requires(src -> Permissions.any(src.getSender()))
            .executes(this.safe(ctx -> this.helpOrDeny(ctx.getSource().getSender())))
            .then(Commands.literal("help").requires(has(Permissions.HELP))
                .executes(this.safe(ctx -> this.help(ctx.getSource().getSender()))))
            .then(Commands.literal("info").requires(has(Permissions.INFO))
                .executes(this.safe(ctx -> this.info(ctx.getSource().getSender()))))
            .then(Commands.literal("version").requires(has(Permissions.VERSION))
                .executes(this.safe(ctx -> this.version(ctx.getSource().getSender()))))
            .then(Commands.literal("reload").requires(has(Permissions.RELOAD))
                .executes(this.safe(ctx -> this.plugin.reload(ctx.getSource().getSender()) ? Command.SINGLE_SUCCESS : 0)))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .build();
    }

    private static Predicate<CommandSourceStack> has(final String permission) {
        return src -> Permissions.has(src.getSender(), permission);
    }

    /**
     * Catches unexpected errors (players get {@code common.internal-error}, never Paper's generic
     * message) and runs the command on the global thread, which owns the plugin's state (Folia:
     * player commands arrive on the player's region thread).
     */
    private Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        final SafeCommand.ErrorHandler<CommandSourceStack> onError = (source, input, error) -> {
            final CommandSender sender = source.getSender();
            this.plugin.getSLF4JLogger().error("Error while running '/" + input + "' for " + who(sender), error);
            Texts.send(sender, Msg.of("oradial.common.internal-error"), Sounds.ERROR);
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

    /** The help list, with the same permission check as {@code help}. */
    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("oradial.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    private int help(final CommandSender sender) {
        sender.sendMessage(Msg.of("oradial.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (!Permissions.has(sender, entry.permission())) {
                continue;
            }
            final String full = "/" + ROOT + " " + entry.usage();
            final Component command = Component.text(full, Palette.PRIMARY)
                .clickEvent(ClickEvent.suggestCommand(full))
                .hoverEvent(HoverEvent.showText(Msg.of("oradial.common.click-to-insert")));
            sender.sendMessage(Msg.of("oradial.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("oradial.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int info(final CommandSender sender) {
        sender.sendMessage(Msg.of("oradial.about.line-1"));
        sender.sendMessage(Msg.of("oradial.about.line-2"));
        sender.sendMessage(Msg.of("oradial.common.info-footer", Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        sender.sendMessage(Msg.of("oradial.common.version", Argument.string("plugin", this.plugin.getPluginMeta().getName()),
            Argument.string("version", this.plugin.getPluginMeta().getVersion()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int status(final CommandSender sender) {
        this.plugin.diagnostics().status(sender);
        return Command.SINGLE_SUCCESS;
    }

    /** The authors from plugin.yml; empty when the metadata has none (e.g. a test server's generated plugin.yml). */
    private String authors() {
        final List<String> authors = this.plugin.getPluginMeta().getAuthors();
        return authors == null ? "" : String.join(", ", authors);
    }
}
