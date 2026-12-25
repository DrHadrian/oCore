package de.drhadrian.oModControl.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oModControl.Threads;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.check.Queue;
import de.drhadrian.oModControl.check.RuleService;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Dialogs;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.UnaryOperator;

/**
 * {@code /mods queue}: what players use that nobody decided on yet. Players get a dialog (one button
 * per entry, then Allow / Recommend / Require / Block); the console gets a list in chat.
 */
public final class QueueCommands {

    /** Entries per dialog page. */
    static final int PAGE_SIZE = 10;
    /** Entries listed in chat. */
    static final int CHAT_LINES = 20;

    private final CheckService checks;
    private final RuleService rules;
    private final StorageManager storage;
    private final Dialogs dialogs;
    private final Texts texts;
    private final Executor mainThread;
    private final Logger logger;

    public QueueCommands(final CheckService checks, final RuleService rules, final StorageManager storage, final Dialogs dialogs, final Texts texts,
                         final Executor mainThread, final Logger logger) {
        this.checks = checks;
        this.rules = rules;
        this.storage = storage;
        this.dialogs = dialogs;
        this.texts = texts;
        this.mainThread = mainThread;
        this.logger = logger;
    }

    public LiteralArgumentBuilder<CommandSourceStack> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return Commands.literal("queue")
            .requires(source -> Permissions.has(source.getSender(), Permissions.RULES))
            .executes(safe.apply(ctx -> this.open(ctx.getSource().getSender())));
    }

    /** The queue as it is now; empty while the storage is locked. Completes off the game threads. */
    public CompletableFuture<List<Queue.Item>> compute() {
        if (this.storage.locked()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return this.storage.table(RecordType.SIGHTINGS).all().thenApply(sightings -> Queue.build(sightings, this.checks.rules(),
            this.checks.files()::file, this.checks.files().names(), this.checks.files().modrinthVersions()));
    }

    int open(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.RULES)) {
            Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return 0;
        }
        if (this.storage.locked()) {
            Texts.send(sender, Msg.of("omodcontrol.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        this.withQueue(sender, items -> {
            if (sender instanceof final Player player) {
                this.overview(player, items, 0, Sounds.OPEN);
            } else {
                this.chat(sender, items);
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    /** Works the queue out, then runs {@code then} on the global thread. */
    private void withQueue(final CommandSender sender, final java.util.function.Consumer<List<Queue.Item>> then) {
        this.compute().whenCompleteAsync((items, error) -> {
            if (error != null) {
                this.logger.error("Could not read the approval queue for " + sender.getName() + ": " + StorageException.reason(error));
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            then.accept(items);
        }, this.mainThread);
    }

    // ================================================================== chat (console)

    private void chat(final CommandSender sender, final List<Queue.Item> items) {
        final Locale locale = Texts.localeOf(sender);
        if (items.isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.queue.chat-empty"));
            return;
        }
        sender.sendMessage(Msg.of("omodcontrol.queue.chat-header", Argument.component("count", this.texts.number(items.size(), locale))));
        for (final Queue.Item item : items.subList(0, Math.min(CHAT_LINES, items.size()))) {
            sender.sendMessage(Msg.of("omodcontrol.queue.chat-line", Argument.string("name", item.name()), Argument.string("subject", item.subject()),
                Argument.component("players", this.texts.number(item.players(), locale))));
        }
        if (items.size() > CHAT_LINES) {
            sender.sendMessage(Msg.of("omodcontrol.queue.chat-more", Argument.component("count", this.texts.number(items.size() - CHAT_LINES, locale))));
        }
    }

    // ================================================================== dialogs (players)

    private Dialogs.Button close() {
        // Sounds touch the player: on their own thread (Folia).
        return new Dialogs.Button(Msg.of("omodcontrol.common.close-button"), null, p -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK)));
    }

    /** The overview: one button per entry on this page, then the page buttons, Close last. */
    void overview(final Player player, final List<Queue.Item> items, final int page, final @Nullable Sound sound) {
        final Locale locale = player.locale();
        if (items.isEmpty()) {
            this.dialogs.menu(player, Msg.of("omodcontrol.queue.title"), List.of(Msg.of("omodcontrol.queue.empty")), List.of(), this.close(), sound);
            return;
        }
        final int pages = (items.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        final int shown = Math.max(0, Math.min(page, pages - 1));
        final List<Dialogs.Button> buttons = new ArrayList<>();
        for (final Queue.Item item : items.subList(shown * PAGE_SIZE, Math.min(items.size(), (shown + 1) * PAGE_SIZE))) {
            buttons.add(new Dialogs.Button(
                Msg.of("omodcontrol.queue.button", Argument.string("name", item.name()),
                    Argument.component("players", this.texts.number(item.players(), locale))),
                Msg.of("omodcontrol.queue.tooltip", Argument.component("kind", Msg.of("omodcontrol.queue.kind-" + item.kind().key())),
                    Argument.string("subject", item.subject()), Argument.component("time", this.texts.dateTime(item.lastSeen(), locale))),
                p -> this.detail(p, item, shown)));
        }
        if (shown > 0) {
            buttons.add(new Dialogs.Button(Msg.of("omodcontrol.common.previous-page"), null, p -> this.reopen(p, shown - 1, Sounds.CLICK)));
        }
        if (shown < pages - 1) {
            buttons.add(new Dialogs.Button(Msg.of("omodcontrol.common.next-page"), null, p -> this.reopen(p, shown + 1, Sounds.CLICK)));
        }
        this.dialogs.menu(player, Msg.of("omodcontrol.queue.title"), List.of(Msg.of("omodcontrol.queue.body"),
            Msg.of("omodcontrol.queue.page", Argument.component("page", this.texts.number(shown + 1, locale)),
                Argument.component("pages", this.texts.number(pages, locale)))), buttons, this.close(), sound);
    }

    /** Works the queue out again and shows a page of it. */
    private void reopen(final Player player, final int page, final @Nullable Sound sound) {
        this.withQueue(player, items -> {
            if (player.isOnline()) {
                this.overview(player, items, page, sound);
            }
        });
    }

    /** One entry: what is known about it, the four decisions, Back last. */
    void detail(final Player player, final Queue.Item item, final int page) {
        final Locale locale = player.locale();
        final List<Component> body = List.of(
            Msg.of("omodcontrol.queue.detail-kind", Argument.component("kind", Msg.of("omodcontrol.queue.kind-" + item.kind().key()))),
            Msg.of("omodcontrol.queue.detail-subject", Argument.string("subject", item.subject())),
            Msg.of("omodcontrol.queue.detail-players", Argument.component("players", this.texts.number(item.players(), locale))),
            Msg.of("omodcontrol.queue.detail-last", Argument.component("time", this.texts.dateTime(item.lastSeen(), locale))),
            Msg.of("omodcontrol.queue.detail-example", Argument.string("version", item.version().isEmpty() ? "-" : item.version()),
                Argument.string("file", item.fileName().isEmpty() ? "-" : item.fileName())));
        final List<Dialogs.Button> buttons = List.of(
            new Dialogs.Button(Msg.of("omodcontrol.queue.allow"), null, p -> this.decide(p, item, Decision.ALLOWED, page)),
            new Dialogs.Button(Msg.of("omodcontrol.queue.recommend"), null, p -> this.decide(p, item, Decision.RECOMMENDED, page)),
            new Dialogs.Button(Msg.of("omodcontrol.queue.require"), null, p -> this.decide(p, item, Decision.REQUIRED, page)),
            new Dialogs.Button(Msg.of("omodcontrol.queue.block"), null, p -> this.decide(p, item, Decision.BLOCKED, page)));
        final Dialogs.Button back = new Dialogs.Button(Msg.of("omodcontrol.common.back-button"), null, p -> this.reopen(p, page, Sounds.CLICK));
        this.dialogs.menu(player, Component.text(item.name()), body, buttons, back, Sounds.CLICK);
    }

    /** A decision button: everything is checked again at the click, then the overview reopens without a second sound. */
    void decide(final Player player, final Queue.Item item, final Decision decision, final int page) {
        if (!Permissions.has(player, Permissions.RULES)) {
            Texts.send(player, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return;
        }
        if (this.checks.rules().get(item.subject()) == null) {
            final RuleRecord rule = this.rules.set(Actor.player(player), item.subject(), item.name(), decision);
            if (rule == null) {
                final boolean busy = this.rules.refusal() == RuleService.Refusal.BUSY;
                Texts.send(player, Msg.of(busy ? "omodcontrol.storage.busy" : "omodcontrol.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
                return;
            }
            Texts.send(player, Msg.of("omodcontrol.rules.set", Argument.string("name", rule.name()),
                Argument.component("decision", RuleCommands.decision(decision))), Sounds.SUCCESS);
        } else {
            // Someone else decided while the dialog was open: theirs stays.
            Texts.send(player, Msg.of("omodcontrol.queue.already-decided", Argument.string("name", item.name())), Sounds.WARN);
        }
        this.reopen(player, page, null);
    }
}
