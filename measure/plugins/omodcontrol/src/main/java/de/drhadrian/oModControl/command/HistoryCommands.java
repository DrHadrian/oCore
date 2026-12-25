package de.drhadrian.oModControl.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oModControl.storage.HistoryRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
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
import org.bukkit.command.CommandSender;
import org.slf4j.Logger;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.function.UnaryOperator;

/** {@code /mods history [page]}: logged staff actions, newest first. */
public final class HistoryCommands {

    static final int PAGE_SIZE = 10;

    private final StorageManager storage;
    private final Texts texts;
    private final Executor mainThread;
    private final Logger logger;

    public HistoryCommands(final StorageManager storage, final Texts texts, final Executor mainThread, final Logger logger) {
        this.storage = storage;
        this.texts = texts;
        this.mainThread = mainThread;
        this.logger = logger;
    }

    public LiteralArgumentBuilder<CommandSourceStack> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return Commands.literal("history")
            .requires(source -> Permissions.has(source.getSender(), Permissions.HISTORY))
            .executes(safe.apply(ctx -> this.show(ctx.getSource().getSender(), 1)))
            .then(Commands.argument("page", IntegerArgumentType.integer(1, 100_000))
                .executes(safe.apply(ctx -> this.show(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "page")))));
    }

    int show(final CommandSender sender, final int page) {
        if (!Permissions.has(sender, Permissions.HISTORY)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (this.storage.locked()) {
            Texts.send(sender, Msg.of("omodcontrol.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        // One more than a page: tells whether there is a next one.
        this.storage.table(RecordType.HISTORY).newest("at", (page - 1) * PAGE_SIZE, PAGE_SIZE + 1)
            .whenCompleteAsync((entries, error) -> {
                if (error != null) {
                    this.logger.error("Could not read the history for " + sender.getName() + ": " + StorageException.reason(error));
                    Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                    return;
                }
                this.reply(sender, page, entries);
            }, this.mainThread);
        return Command.SINGLE_SUCCESS;
    }

    private void reply(final CommandSender sender, final int page, final List<HistoryRecord> entries) {
        final Locale locale = Texts.localeOf(sender);
        if (entries.isEmpty()) {
            sender.sendMessage(Msg.of(page == 1 ? "omodcontrol.history.empty" : "omodcontrol.history.no-page"));
            return;
        }
        sender.sendMessage(Msg.of("omodcontrol.history.header", Argument.component("page", this.texts.number(page, locale))));
        for (final HistoryRecord entry : entries.subList(0, Math.min(PAGE_SIZE, entries.size()))) {
            final Component target = entry.targetName().isEmpty() ? Component.empty()
                : Msg.of("omodcontrol.history.target", Argument.string("player", entry.targetName()));
            sender.sendMessage(Msg.of("omodcontrol.history.line",
                Argument.component("time", this.texts.dateTime(entry.at(), locale)),
                Argument.string("action", entry.action()),
                Argument.string("actor", entry.actorName()),
                Argument.component("target", target),
                Argument.string("details", entry.details())));
        }
        if (entries.size() > PAGE_SIZE) {
            final String next = "/" + ModsCommand.ROOT + " history " + (page + 1);
            sender.sendMessage(Msg.of("omodcontrol.history.more", Argument.component("command", Component.text(next, Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand(next)).hoverEvent(HoverEvent.showText(Msg.of("omodcontrol.common.click-to-run"))))));
        }
    }
}
