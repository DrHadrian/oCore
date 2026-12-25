package de.drhadrian.oNetworkBridge.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import de.drhadrian.oNetworkBridge.Threads;
import de.drhadrian.oNetworkBridge.countdown.Countdown;
import de.drhadrian.oNetworkBridge.countdown.CountdownService;
import de.drhadrian.oNetworkBridge.text.Format;
import de.drhadrian.oNetworkBridge.text.Msg;
import de.drhadrian.oNetworkBridge.text.Palette;
import de.drhadrian.oNetworkBridge.text.Texts;
import de.drhadrian.oNetworkBridge.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * {@code /bridge}: help, info, version, reload, status, and {@code restart <time> [reason]} /
 * {@code restart cancel}. Every executor runs on the global thread, which owns the countdown
 * (Folia runs a player's command on their region's thread, so it is handed over).
 */
public final class BridgeCommand {

    public static final String ROOT = "bridge";

    /** What the command needs from the plugin. */
    public interface Host {
        String pluginName();

        String version();

        List<String> authors();

        /** Reloads config and lang; replies itself. */
        void reload(CommandSender sender);

        /** Runs every health check and shows them. */
        void status(CommandSender sender);
    }

    private record HelpEntry(String usage, String description, String permission) {
    }

    private static final List<HelpEntry> HELP = List.of(
        new HelpEntry("help", "help", Permissions.HELP),
        new HelpEntry("info", "info", Permissions.INFO),
        new HelpEntry("restart <time> [reason]", "restart", Permissions.RESTART),
        new HelpEntry("restart cancel", "restart-cancel", Permissions.RESTART),
        new HelpEntry("version", "version", Permissions.VERSION),
        new HelpEntry("reload", "reload", Permissions.RELOAD),
        new HelpEntry("status", "status", Permissions.STATUS));

    private final Host host;
    private final CountdownService countdowns;
    private final Supplier<Format> format;
    private final Threads threads;
    private final Logger logger;

    public BridgeCommand(final Host host, final CountdownService countdowns, final Supplier<Format> format, final Threads threads,
                         final Logger logger) {
        this.host = host;
        this.countdowns = countdowns;
        this.format = format;
        this.threads = threads;
        this.logger = logger;
    }

    // ================================================================== tree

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
                .executes(this.safe(ctx -> this.reload(ctx.getSource().getSender()))))
            .then(Commands.literal("status").requires(has(Permissions.STATUS))
                .executes(this.safe(ctx -> this.status(ctx.getSource().getSender()))))
            .then(Commands.literal("restart").requires(has(Permissions.RESTART))
                .then(Commands.literal("cancel")
                    .executes(this.safe(ctx -> this.cancel(ctx.getSource().getSender()))))
                .then(Commands.argument("time", new DurationArgument())
                    .executes(this.safe(ctx -> this.restart(ctx.getSource().getSender(), ctx.getArgument("time", Integer.class), null)))
                    .then(Commands.argument("reason", new ReasonArgument())
                        .executes(this.safe(ctx -> this.restart(ctx.getSource().getSender(), ctx.getArgument("time", Integer.class),
                            ctx.getArgument("reason", String.class)))))))
            .build();
    }

    private static java.util.function.Predicate<CommandSourceStack> has(final String permission) {
        return src -> Permissions.has(src.getSender(), permission);
    }

    /**
     * Every executor goes through this: it runs on the global thread (now, if this is it), and an
     * unexpected error is logged with context while the sender gets a short message.
     */
    Command<CommandSourceStack> safe(final Command<CommandSourceStack> command) {
        final SafeCommand.ErrorHandler<CommandSourceStack> onError = (source, input, error) -> {
            final CommandSender sender = source.getSender();
            this.logger.error("Error while running '/" + input + "' for " + who(sender), error);
            Texts.send(sender, Msg.of("onetworkbridge.common.internal-error"), Sounds.ERROR);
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

    /** Name and UUID of a player, otherwise the sender's name (e.g. "CONSOLE"). */
    static String who(final CommandSender sender) {
        return sender instanceof final Player player ? player.getName() + " (" + player.getUniqueId() + ")" : sender.getName();
    }

    // ================================================================== restart

    /** {@code /bridge restart <time> [reason]}: starts (or replaces) the countdown. */
    int restart(final CommandSender sender, final int seconds, final @Nullable String reason) {
        if (!Permissions.has(sender, Permissions.RESTART)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        final CountdownService.Started started = this.countdowns.start(seconds, reason, who(sender), Countdown.Source.COMMAND);
        final Component time = this.format.get().duration(Duration.ofSeconds(seconds), Texts.localeOf(sender));
        Texts.send(sender, Msg.of(started == CountdownService.Started.REPLACED ? "onetworkbridge.restart.replaced" : "onetworkbridge.restart.started",
            Argument.component("time", time)), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    /** {@code /bridge restart cancel}. */
    int cancel(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.RESTART)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        final CountdownService.Cancelled cancelled = this.countdowns.cancel(who(sender));
        if (cancelled == CountdownService.Cancelled.NONE_RUNNING) {
            Texts.send(sender, Msg.of("onetworkbridge.restart.none-running"), Sounds.ERROR);
            return 0;
        }
        if (cancelled == CountdownService.Cancelled.NEEDS_PROXY) {
            Texts.send(sender, Msg.of("onetworkbridge.restart.cancel-needs-proxy"), Sounds.ERROR);
            return 0;
        }
        Texts.send(sender, Msg.of("onetworkbridge.restart.cancelled"), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== help, info, version, reload, status

    private int helpOrDeny(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.HELP)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        return this.help(sender);
    }

    /** Header, then one clickable line per command the sender may use (the click inserts the command). */
    int help(final CommandSender sender) {
        sender.sendMessage(Msg.of("onetworkbridge.common.help-header"));
        for (final HelpEntry entry : HELP) {
            if (!Permissions.has(sender, entry.permission())) {
                continue;
            }
            final String usage = entry.usage();
            final int args = Math.min(index(usage, " <"), index(usage, " ["));
            final String insert = "/" + ROOT + " " + (args < usage.length() ? usage.substring(0, args) + " " : usage);
            final Component command = Component.text("/" + ROOT + " " + usage, Palette.PRIMARY)
                .clickEvent(ClickEvent.suggestCommand(insert))
                .hoverEvent(HoverEvent.showText(Msg.of("onetworkbridge.common.click-to-insert")));
            sender.sendMessage(Msg.of("onetworkbridge.common.help-line", Argument.component("command", command),
                Argument.component("description", Msg.of("onetworkbridge.description." + entry.description()))));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int index(final String text, final String part) {
        final int at = text.indexOf(part);
        return at < 0 ? text.length() : at;
    }

    private String authors() {
        return String.join(", ", this.host.authors());
    }

    private int info(final CommandSender sender) {
        sender.sendMessage(Msg.of("onetworkbridge.about.line-1"));
        sender.sendMessage(Msg.of("onetworkbridge.about.line-2"));
        sender.sendMessage(Msg.of("onetworkbridge.common.info-footer", Argument.string("version", this.host.version()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int version(final CommandSender sender) {
        sender.sendMessage(Msg.of("onetworkbridge.common.version", Argument.string("plugin", this.host.pluginName()),
            Argument.string("version", this.host.version()),
            Argument.string("server", Bukkit.getName() + " " + Bukkit.getMinecraftVersion()),
            Argument.string("authors", this.authors())));
        return Command.SINGLE_SUCCESS;
    }

    private int reload(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.RELOAD)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        this.host.reload(sender);
        return Command.SINGLE_SUCCESS;
    }

    private int status(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.STATUS)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        this.host.status(sender);
        return Command.SINGLE_SUCCESS;
    }
}
