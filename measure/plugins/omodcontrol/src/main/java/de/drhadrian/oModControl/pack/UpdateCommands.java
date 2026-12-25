package de.drhadrian.oModControl.pack;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.command.Permissions;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.PackFileRecord;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Dialogs;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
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
 * Keeping the modpack up to date: {@code outdated}, {@code update}, {@code pin}, {@code unpin},
 * {@code rollback}, {@code versioncheck}, {@code setversion} and {@code pack publish}. Admins only
 * ({@code omodcontrol.admin.pack}).
 */
public final class UpdateCommands {

    /** Files offered in one update dialog; more are updated by name. */
    static final int DIALOG_FILES = 25;
    static final int DEFAULT_GRACE_DAYS = 7;
    static final String PROJECT_PATTERN = "[A-Za-z0-9]{1,64}";
    static final String GAME_PATTERN = "[0-9A-Za-z._+-]{1,32}";
    static final int LIST_LIMIT = 15;

    private final PackService packs;
    private final PackUpdates updates;
    private final CheckService checks;
    private final Dialogs dialogs;
    private final Texts texts;
    private final Executor global;
    private final Logger logger;

    public UpdateCommands(final PackService packs, final PackUpdates updates, final CheckService checks, final Dialogs dialogs, final Texts texts,
                          final Executor global, final Logger logger) {
        this.packs = packs;
        this.updates = updates;
        this.checks = checks;
        this.dialogs = dialogs;
        this.texts = texts;
        this.global = global;
        this.logger = logger;
    }

    // ================================================================== tree

    /** The top-level branches ({@code outdated}, {@code update}, ...). */
    public List<LiteralArgumentBuilder<CommandSourceStack>> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        final RequiredArgumentBuilder<CommandSourceStack, String> target = this.packProject("target", true);
        target.executes(safe.apply(ctx -> this.update(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "target"), null, 0)))
            .then(Commands.literal("optional").executes(safe.apply(ctx -> this.update(ctx.getSource().getSender(),
                StringArgumentType.getString(ctx, "target"), PackUpdates.Strictness.OPTIONAL, 0))))
            .then(Commands.literal("now").executes(safe.apply(ctx -> this.update(ctx.getSource().getSender(),
                StringArgumentType.getString(ctx, "target"), PackUpdates.Strictness.NOW, 0))))
            .then(Commands.literal("grace").then(Commands.argument("days", IntegerArgumentType.integer(1, PackUpdates.MAX_GRACE_DAYS))
                .executes(safe.apply(ctx -> this.update(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "target"),
                    PackUpdates.Strictness.GRACE, IntegerArgumentType.getInteger(ctx, "days"))))));
        return List.of(
            Commands.literal("outdated").requires(has())
                .executes(safe.apply(ctx -> this.outdated(ctx.getSource().getSender()))),
            Commands.literal("update").requires(has())
                .executes(safe.apply(ctx -> this.update(ctx.getSource().getSender(), "all", null, 0)))
                .then(target),
            Commands.literal("pin").requires(has())
                .then(this.packProject("project", false)
                    .executes(safe.apply(ctx -> this.pin(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "project"), true)))),
            Commands.literal("unpin").requires(has())
                .then(this.packProject("project", false)
                    .executes(safe.apply(ctx -> this.pin(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "project"), false)))),
            Commands.literal("rollback").requires(has())
                .executes(safe.apply(ctx -> this.rollback(ctx.getSource().getSender(), false)))
                .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.rollback(ctx.getSource().getSender(), true)))),
            Commands.literal("versioncheck").requires(has())
                .then(Commands.argument("game", StringArgumentType.word())
                    .executes(safe.apply(ctx -> this.versionCheck(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "game"))))),
            Commands.literal("setversion").requires(has())
                .then(Commands.argument("game", StringArgumentType.word())
                    .executes(safe.apply(ctx -> this.setVersion(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "game"), false)))
                    .then(Commands.literal("confirm").executes(safe.apply(ctx -> this.setVersion(ctx.getSource().getSender(),
                        StringArgumentType.getString(ctx, "game"), true))))));
    }

    /** {@code publish}, below {@code pack}. */
    public LiteralArgumentBuilder<CommandSourceStack> publishBranch(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return Commands.literal("publish").executes(safe.apply(ctx -> this.publish(ctx.getSource().getSender())));
    }

    private static java.util.function.Predicate<CommandSourceStack> has() {
        return source -> Permissions.has(source.getSender(), Permissions.PACK);
    }

    /** A project in the pack, suggested by id with its name as tooltip (and {@code all} when wanted). */
    private RequiredArgumentBuilder<CommandSourceStack, String> packProject(final String name, final boolean withAll) {
        return Commands.argument(name, StringArgumentType.word()).suggests((ctx, builder) -> {
            final String typed = builder.getRemainingLowerCase();
            if (withAll && "all".startsWith(typed)) {
                builder.suggest("all");
            }
            this.packs.files().values().stream()
                .filter(f -> f.project().toLowerCase(Locale.ROOT).startsWith(typed))
                .sorted(java.util.Comparator.comparing(PackFileRecord::project))
                .limit(100)
                .forEach(f -> builder.suggest(f.project(), MessageComponentSerializer.message().serialize(Component.text(f.name()))));
            return builder.buildFuture();
        });
    }

    // ================================================================== helpers

    private static boolean deny(final CommandSender sender) {
        return PackCommands.deny(sender);
    }

    /** The pack file for what was typed, or null after telling the sender. */
    private @Nullable PackFileRecord file(final CommandSender sender, final String project) {
        final PackFileRecord file = project.matches(PROJECT_PATTERN) ? this.packs.files().get(project) : null;
        if (file == null) {
            Texts.send(sender, Msg.of("omodcontrol.update.not-in-pack", Argument.string("project", project)), Sounds.ERROR);
        }
        return file;
    }

    private static void busy(final CommandSender sender) {
        Texts.send(sender, Msg.of("omodcontrol.storage.unavailable"), Sounds.ERROR);
    }

    private static Component line(final PackUpdates.Found found) {
        final PackFileRecord newest = found.newest();
        return Msg.of(found.current().pinned() ? "omodcontrol.update.line-pinned" : "omodcontrol.update.line",
            Argument.string("name", found.current().name()), Argument.string("from", found.current().versionNumber()),
            Argument.string("to", newest == null ? "?" : newest.versionNumber()));
    }

    /** Reports a failed upload. */
    private void publishFailed(final CommandSender sender, final Throwable error) {
        final Throwable cause = PackCommands.cause(error);
        final String reason;
        if (cause instanceof ModrinthException || cause instanceof Mrpack.PackException || cause instanceof PackUpdates.Uploading) {
            reason = cause.getMessage();
        } else {
            this.logger.error("Could not upload the modpack for " + sender.getName(), cause);
            reason = "an unexpected error, see the server log";
        }
        Texts.send(sender, Msg.of("omodcontrol.update.publish-failed", Argument.string("reason", reason)), Sounds.ERROR);
    }

    /** Tells the sender about the upload that follows a change. */
    private void follow(final CommandSender sender, final CompletableFuture<@Nullable String> published, final boolean minimumsWait) {
        if (!this.packs.settings().canPublish()) {
            return;
        }
        sender.sendMessage(Msg.of(minimumsWait ? "omodcontrol.update.publishing-minimums" : "omodcontrol.update.publishing"));
        published.whenComplete((version, error) -> {
            if (error != null) {
                this.publishFailed(sender, error);
                if (minimumsWait) {
                    sender.sendMessage(Msg.of("omodcontrol.update.minimums-not-set"));
                }
            } else if (version != null) {
                Texts.send(sender, Msg.of("omodcontrol.update.published", Argument.string("version", version)), Sounds.SUCCESS);
            }
        });
    }

    // ================================================================== outdated

    int outdated(final CommandSender sender) {
        if (deny(sender)) {
            return 0;
        }
        if (this.packs.files().isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.pack.info-empty"));
            return Command.SINGLE_SUCCESS;
        }
        sender.sendMessage(Msg.of("omodcontrol.update.looking"));
        this.updates.look(this.checks.settings().gameVersion()).whenComplete((found, error) -> {
            if (error != null) {
                this.logger.error("Could not look for pack updates", error);
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            final Locale locale = Texts.localeOf(sender);
            final List<PackUpdates.Found> outdated = found.stream().filter(PackUpdates.Found::outdated).toList();
            final long failed = found.stream().filter(f -> f.problem() != null).count();
            if (outdated.isEmpty()) {
                Texts.send(sender, Msg.of("omodcontrol.update.all-current", Argument.component("count", this.texts.number(found.size(), locale))),
                    Sounds.SUCCESS);
            } else {
                sender.sendMessage(Msg.of("omodcontrol.update.outdated-header", Argument.component("count", this.texts.number(outdated.size(), locale))));
                for (final PackUpdates.Found f : outdated.stream().limit(LIST_LIMIT).toList()) {
                    sender.sendMessage(line(f).clickEvent(ClickEvent.suggestCommand("/mods update " + f.current().project()))
                        .hoverEvent(HoverEvent.showText(Msg.of("omodcontrol.update.click-update"))));
                }
                if (outdated.size() > LIST_LIMIT) {
                    sender.sendMessage(Msg.of("omodcontrol.update.more", Argument.component("count", this.texts.number(outdated.size() - LIST_LIMIT, locale))));
                }
                sender.sendMessage(Msg.of("omodcontrol.update.outdated-hint"));
            }
            if (failed > 0) {
                sender.sendMessage(Msg.of("omodcontrol.update.lookup-failed", Argument.component("count", this.texts.number(failed, locale))));
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== update

    /**
     * {@code /mods update <all|project> [optional|now|grace <days>]}. Without a strictness a player
     * gets the dialog (checkboxes and strictness), the console updates without minimum versions.
     */
    int update(final CommandSender sender, final String target, final PackUpdates.@Nullable Strictness strictness, final int graceDays) {
        if (deny(sender)) {
            return 0;
        }
        final boolean all = target.equalsIgnoreCase("all");
        if (!all && this.file(sender, target) == null) {
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.update.looking"));
        this.updates.look(this.checks.settings().gameVersion()).whenComplete((found, error) -> {
            if (error != null) {
                this.logger.error("Could not look for pack updates", error);
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            // "all" leaves pinned files out; a file named on its own is updated even when pinned.
            final List<PackUpdates.Found> outdated = found.stream().filter(PackUpdates.Found::outdated)
                .filter(f -> all ? !f.current().pinned() : f.current().project().equals(target)).toList();
            if (outdated.isEmpty()) {
                Texts.send(sender, Msg.of(all ? "omodcontrol.update.nothing" : "omodcontrol.update.nothing-one"), Sounds.SUCCESS);
                return;
            }
            if (strictness == null && sender instanceof final Player player) {
                this.dialog(player, outdated);
            } else {
                this.apply(sender, outdated, strictness == null ? PackUpdates.Strictness.OPTIONAL : strictness, graceDays);
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    private void dialog(final Player player, final List<PackUpdates.Found> outdated) {
        final Locale locale = player.locale();
        final List<PackUpdates.Found> shown = outdated.stream().limit(DIALOG_FILES).toList();
        final List<DialogInput> inputs = new ArrayList<>();
        for (int i = 0; i < shown.size(); i++) {
            inputs.add(DialogInput.bool("f" + i, Dialogs.render(line(shown.get(i)), locale)).initial(true).build());
        }
        inputs.add(DialogInput.singleOption("strictness", Dialogs.render(Msg.of("omodcontrol.update.strictness"), locale), List.of(
            SingleOptionDialogInput.OptionEntry.create("optional", Dialogs.render(Msg.of("omodcontrol.update.strictness-optional"), locale), true),
            SingleOptionDialogInput.OptionEntry.create("grace", Dialogs.render(Msg.of("omodcontrol.update.strictness-grace"), locale), false),
            SingleOptionDialogInput.OptionEntry.create("now", Dialogs.render(Msg.of("omodcontrol.update.strictness-now"), locale), false)))
            .width(300).build());
        inputs.add(DialogInput.numberRange("days", Dialogs.render(Msg.of("omodcontrol.update.grace-days"), locale), 1, 30)
            .step(1f).initial((float) DEFAULT_GRACE_DAYS).width(300).build());
        final List<Component> body = new ArrayList<>();
        body.add(Msg.of("omodcontrol.update.dialog-body"));
        if (outdated.size() > shown.size()) {
            body.add(Msg.of("omodcontrol.update.dialog-more", Argument.component("count", this.texts.number(outdated.size() - shown.size(), locale))));
        }
        if (this.packs.settings().canPublish()) {
            body.add(Msg.of("omodcontrol.update.dialog-publish"));
        }
        this.dialogs.form(player, Msg.of("omodcontrol.update.dialog-title"), body, inputs, Msg.of("omodcontrol.update.dialog-confirm"),
            (clicker, response) -> this.confirmed(clicker, shown, response));
    }

    /** The dialog's Update button (global thread): everything is checked again. */
    private void confirmed(final Player player, final List<PackUpdates.Found> shown, final DialogResponseView response) {
        if (deny(player)) {
            return;
        }
        final List<PackUpdates.Found> chosen = new ArrayList<>();
        for (int i = 0; i < shown.size(); i++) {
            if (Boolean.TRUE.equals(response.getBoolean("f" + i))) {
                chosen.add(shown.get(i));
            }
        }
        if (chosen.isEmpty()) {
            Texts.send(player, Msg.of("omodcontrol.update.none-chosen"), Sounds.WARN);
            return;
        }
        final String picked = response.getText("strictness");
        final PackUpdates.Strictness strictness = switch (picked == null ? "" : picked) {
            case "grace" -> PackUpdates.Strictness.GRACE;
            case "now" -> PackUpdates.Strictness.NOW;
            default -> PackUpdates.Strictness.OPTIONAL;
        };
        final Float days = response.getFloat("days");
        final int graceDays = days == null || days.isNaN() ? DEFAULT_GRACE_DAYS : Math.clamp(Math.round(days), 1, 30);
        this.apply(player, chosen, strictness, graceDays);
    }

    /** Global thread. */
    private void apply(final CommandSender sender, final List<PackUpdates.Found> chosen, final PackUpdates.Strictness strictness, final int graceDays) {
        final PackUpdates.Applied applied = this.updates.update(Actor.of(sender), chosen, strictness, graceDays);
        if (applied == null) {
            busy(sender);
            return;
        }
        if (applied.change().empty()) {
            Texts.send(sender, Msg.of("omodcontrol.update.changed-meanwhile"), Sounds.WARN);
            return;
        }
        final Locale locale = Texts.localeOf(sender);
        this.logger.info(sender.getName() + " updated " + applied.change().updated().size() + " modpack files (" + strictness.configName() + ").");
        Texts.send(sender, Msg.of("omodcontrol.update.updated", Argument.component("count", this.texts.number(applied.change().updated().size(), locale)),
            Argument.string("version", applied.change().to())), Sounds.SUCCESS);
        switch (strictness) {
            case OPTIONAL -> sender.sendMessage(Msg.of("omodcontrol.update.result-optional"));
            case GRACE -> sender.sendMessage(Msg.of("omodcontrol.update.result-grace", Argument.component("days", this.texts.number(graceDays, locale))));
            case NOW -> sender.sendMessage(Msg.of("omodcontrol.update.result-now"));
        }
        this.follow(sender, applied.published(), applied.minimums() > 0);
    }

    // ================================================================== pins

    int pin(final CommandSender sender, final String project, final boolean pinned) {
        if (deny(sender)) {
            return 0;
        }
        final PackFileRecord file = this.file(sender, project);
        if (file == null) {
            return 0;
        }
        if (file.pinned() == pinned) {
            Texts.send(sender, Msg.of(pinned ? "omodcontrol.update.already-pinned" : "omodcontrol.update.not-pinned",
                Argument.string("name", file.name())), Sounds.WARN);
            return 0;
        }
        if (this.packs.pin(Actor.of(sender), project, pinned) == null) {
            busy(sender);
            return 0;
        }
        Texts.send(sender, Msg.of(pinned ? "omodcontrol.update.pinned" : "omodcontrol.update.unpinned", Argument.string("name", file.name()),
            Argument.string("version", file.versionNumber())), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== rollback

    int rollback(final CommandSender sender, final boolean confirmed) {
        if (deny(sender)) {
            return 0;
        }
        this.packs.lastSnapshot().whenCompleteAsync((found, error) -> {
            if (error != null) {
                this.logger.error("Could not read the pack snapshots", error);
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            if (found.isEmpty()) {
                Texts.send(sender, Msg.of("omodcontrol.update.no-snapshot"), Sounds.WARN);
                return;
            }
            final String back = found.get().packVersion();
            if (sender instanceof final Player player && !confirmed) {
                this.dialogs.confirmDestructive(player, Msg.of("omodcontrol.update.rollback-title"),
                    Msg.of("omodcontrol.update.rollback-body", Argument.string("from", this.packs.version()), Argument.string("to", back)),
                    () -> this.rollbackNow(player, back));
            } else if (!confirmed) {
                sender.sendMessage(Msg.of("omodcontrol.update.rollback-console", Argument.string("from", this.packs.version()), Argument.string("to", back)));
            } else {
                this.rollbackNow(sender, back);
            }
        }, this.global);
        return Command.SINGLE_SUCCESS;
    }

    /** Global thread: reads the newest snapshot again, and only goes back if it is still the one that was offered. */
    private void rollbackNow(final CommandSender sender, final String expected) {
        if (deny(sender)) {
            return;
        }
        this.packs.lastSnapshot().whenCompleteAsync((found, error) -> {
            if (error != null || found.isEmpty() || !found.get().packVersion().equals(expected)) {
                Texts.send(sender, Msg.of("omodcontrol.update.rollback-changed"), Sounds.WARN);
                return;
            }
            final PackUpdates.RolledBack done = this.updates.rollback(Actor.of(sender), found.get());
            if (done == null) {
                busy(sender);
                return;
            }
            this.logger.info(sender.getName() + " rolled the modpack back to the contents of version " + expected + ".");
            Texts.send(sender, Msg.of("omodcontrol.update.rolled-back", Argument.string("to", expected), Argument.string("version", done.change().to())),
                Sounds.SUCCESS);
            if (done.minimumsCleared() > 0) {
                sender.sendMessage(Msg.of("omodcontrol.update.minimums-cleared",
                    Argument.component("count", this.texts.number(done.minimumsCleared(), Texts.localeOf(sender)))));
            }
            if (!done.change().empty()) {
                this.follow(sender, done.published(), false);
            }
        }, this.global);
    }

    // ================================================================== other Minecraft versions

    int versionCheck(final CommandSender sender, final String game) {
        if (deny(sender)) {
            return 0;
        }
        if (!game.matches(GAME_PATTERN)) {
            Texts.send(sender, Msg.of("omodcontrol.update.bad-game", Argument.string("game", game)), Sounds.ERROR);
            return 0;
        }
        if (this.packs.files().isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.pack.info-empty"));
            return Command.SINGLE_SUCCESS;
        }
        sender.sendMessage(Msg.of("omodcontrol.update.checking", Argument.string("game", game)));
        this.updates.look(game).whenComplete((found, error) -> {
            if (error != null) {
                this.logger.error("Could not check the pack for Minecraft " + game, error);
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            this.report(sender, game, found);
            sender.sendMessage(Msg.of("omodcontrol.update.setversion-hint", Argument.string("game", game)));
        });
        return Command.SINGLE_SUCCESS;
    }

    /** Ready and missing files for a Minecraft version. */
    private void report(final CommandSender sender, final String game, final List<PackUpdates.Found> found) {
        final Locale locale = Texts.localeOf(sender);
        final List<PackUpdates.Found> missing = found.stream().filter(f -> f.newest() == null).toList();
        final long failed = missing.stream().filter(f -> f.problem() != null).count();
        sender.sendMessage(Msg.of("omodcontrol.update.check-result", Argument.string("game", game),
            Argument.component("ready", this.texts.number(found.size() - missing.size(), locale)),
            Argument.component("total", this.texts.number(found.size(), locale))));
        for (final PackUpdates.Found f : missing.stream().limit(LIST_LIMIT).toList()) {
            sender.sendMessage(Msg.of(f.problem() == null ? "omodcontrol.update.check-missing" : "omodcontrol.update.check-failed",
                Argument.string("name", f.current().name())));
        }
        if (missing.size() > LIST_LIMIT) {
            sender.sendMessage(Msg.of("omodcontrol.update.more", Argument.component("count", this.texts.number(missing.size() - LIST_LIMIT, locale))));
        }
        if (failed > 0) {
            sender.sendMessage(Msg.of("omodcontrol.update.lookup-failed", Argument.component("count", this.texts.number(failed, locale))));
        }
    }

    int setVersion(final CommandSender sender, final String game, final boolean confirmed) {
        if (deny(sender)) {
            return 0;
        }
        if (!game.matches(GAME_PATTERN)) {
            Texts.send(sender, Msg.of("omodcontrol.update.bad-game", Argument.string("game", game)), Sounds.ERROR);
            return 0;
        }
        if (game.equals(this.checks.settings().gameVersion())) {
            Texts.send(sender, Msg.of("omodcontrol.update.same-game", Argument.string("game", game)), Sounds.WARN);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.update.checking", Argument.string("game", game)));
        this.updates.look(game).whenComplete((found, error) -> {
            if (error != null) {
                this.logger.error("Could not check the pack for Minecraft " + game, error);
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            if (found.stream().anyMatch(f -> f.problem() != null)) {
                // A failed lookup would drop a file that may well exist: never move like that.
                this.report(sender, game, found);
                Texts.send(sender, Msg.of("omodcontrol.update.setversion-lookup-failed"), Sounds.ERROR);
                return;
            }
            final long missing = found.stream().filter(f -> f.newest() == null).count();
            final Component body = Msg.of(missing == 0 ? "omodcontrol.update.setversion-body" : "omodcontrol.update.setversion-body-missing",
                Argument.string("from", this.checks.settings().gameVersion()), Argument.string("game", game),
                Argument.component("count", this.texts.number(missing, Texts.localeOf(sender))));
            if (sender instanceof final Player player && !confirmed) {
                this.report(sender, game, found);
                this.dialogs.confirmDestructive(player, Msg.of("omodcontrol.update.setversion-title", Argument.string("game", game)), body,
                    () -> this.move(player, game, found));
            } else if (!confirmed) {
                this.report(sender, game, found);
                sender.sendMessage(body);
                sender.sendMessage(Msg.of("omodcontrol.update.setversion-console", Argument.string("game", game)));
            } else {
                this.move(sender, game, found);
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    /** Global thread. */
    private void move(final CommandSender sender, final String game, final List<PackUpdates.Found> found) {
        if (deny(sender)) {
            return;
        }
        this.updates.moveTo(Actor.of(sender), game, found).whenComplete((moved, error) -> {
            if (error != null) {
                final Throwable cause = PackCommands.cause(error);
                if (cause instanceof PackImport.Busy) {
                    busy(sender);
                } else {
                    this.logger.error("Could not move the modpack to Minecraft " + game + " for " + sender.getName(), cause);
                    Texts.send(sender, Msg.of("omodcontrol.update.setversion-failed", Argument.string("reason", ModrinthException.reason(cause))),
                        Sounds.ERROR);
                }
                return;
            }
            this.logger.info(sender.getName() + " moved the modpack and the check to Minecraft " + game + ".");
            Texts.send(sender, Msg.of("omodcontrol.update.setversion-done", Argument.string("game", game),
                Argument.string("version", moved.change().to())), Sounds.SUCCESS);
            if (!moved.leftOut().isEmpty()) {
                sender.sendMessage(Msg.of("omodcontrol.update.setversion-left-out",
                    Argument.string("names", String.join(", ", moved.leftOut().stream().limit(LIST_LIMIT).toList()))));
            }
            if (moved.minimumsCleared() > 0) {
                sender.sendMessage(Msg.of("omodcontrol.update.minimums-cleared",
                    Argument.component("count", this.texts.number(moved.minimumsCleared(), Texts.localeOf(sender)))));
            }
            if (!moved.change().empty()) {
                this.follow(sender, moved.published(), false);
            }
        });
    }

    // ================================================================== publish

    int publish(final CommandSender sender) {
        if (deny(sender)) {
            return 0;
        }
        if (!this.packs.settings().canPublish()) {
            Texts.send(sender, Msg.of("omodcontrol.update.publish-not-set-up"), Sounds.ERROR);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.update.publishing"));
        this.updates.publish(Actor.of(sender), null).whenComplete((version, error) -> {
            if (error != null) {
                this.publishFailed(sender, error);
            } else {
                Texts.send(sender, Msg.of("omodcontrol.update.published", Argument.string("version", String.valueOf(version))), Sounds.SUCCESS);
            }
        });
        return Command.SINGLE_SUCCESS;
    }
}
