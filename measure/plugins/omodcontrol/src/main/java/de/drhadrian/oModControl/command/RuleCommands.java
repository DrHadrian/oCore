package de.drhadrian.oModControl.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.check.RuleService;
import de.drhadrian.oModControl.check.RuleSet;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Palette;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Dialogs;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * Staff commands that change or list the rules:
 * {@code add}, {@code rule}, {@code remove}, {@code minversion} and {@code rules}.
 */
public final class RuleCommands {

    static final int PAGE_SIZE = 10;
    static final long DAY = 86_400_000L;
    static final int MAX_GRACE_DAYS = 365;

    private final RuleService rules;
    private final CheckService checks;
    private final ModrinthClient modrinth;
    private final Dialogs dialogs;
    private final Texts texts;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Logger logger;

    public RuleCommands(final RuleService rules, final CheckService checks, final ModrinthClient modrinth, final Dialogs dialogs, final Texts texts,
                        final Executor mainThread, final LongSupplier clock, final Logger logger) {
        this.rules = rules;
        this.checks = checks;
        this.modrinth = modrinth;
        this.dialogs = dialogs;
        this.texts = texts;
        this.mainThread = mainThread;
        this.clock = clock;
        this.logger = logger;
    }

    // ================================================================== tree

    public List<LiteralArgumentBuilder<CommandSourceStack>> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        final LiteralArgumentBuilder<CommandSourceStack> rule = Commands.literal("rule").requires(has(Permissions.RULES));
        final LiteralArgumentBuilder<CommandSourceStack> remove = Commands.literal("remove").requires(has(Permissions.RULES));
        for (final TargetArgument.Kind kind : TargetArgument.Kind.values()) {
            rule.then(Commands.literal(kind.literal())
                .then(Commands.argument("target", new TargetArgument(kind, this.checks::rules))
                    .then(Commands.argument("decision", new DecisionArgument())
                        .executes(safe.apply(ctx -> this.rule(ctx.getSource().getSender(), kind, ctx.getArgument("target", String.class),
                            ctx.getArgument("decision", Decision.class)))))));
            remove.then(Commands.literal(kind.literal())
                .then(Commands.argument("target", new TargetArgument(kind, this.checks::rules))
                    .executes(safe.apply(ctx -> this.remove(ctx.getSource().getSender(), kind.prefix() + ctx.getArgument("target", String.class),
                        false)))
                    .then(Commands.literal("confirm")
                        .executes(safe.apply(ctx -> this.remove(ctx.getSource().getSender(),
                            kind.prefix() + ctx.getArgument("target", String.class), true))))));
        }
        return List.of(
            Commands.literal("add").requires(has(Permissions.RULES))
                .then(Commands.argument("project", StringArgumentType.word())
                    .then(Commands.argument("decision", new DecisionArgument())
                        .executes(safe.apply(ctx -> this.add(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "project"),
                            ctx.getArgument("decision", Decision.class)))))),
            rule,
            remove,
            Commands.literal("minversion").requires(has(Permissions.RULES))
                .then(Commands.argument("project", new TargetArgument(TargetArgument.Kind.PROJECT, this.checks::rules))
                    .then(Commands.argument("version", StringArgumentType.word())
                        .executes(safe.apply(ctx -> this.minVersion(ctx.getSource().getSender(), ctx.getArgument("project", String.class),
                            StringArgumentType.getString(ctx, "version"), 0)))
                        .then(Commands.argument("grace-days", IntegerArgumentType.integer(0, MAX_GRACE_DAYS))
                            .executes(safe.apply(ctx -> this.minVersion(ctx.getSource().getSender(), ctx.getArgument("project", String.class),
                                StringArgumentType.getString(ctx, "version"), IntegerArgumentType.getInteger(ctx, "grace-days"))))))),
            Commands.literal("rules").requires(has(Permissions.INSPECT))
                .executes(safe.apply(ctx -> this.list(ctx.getSource().getSender(), 1)))
                .then(Commands.argument("page", IntegerArgumentType.integer(1, 100_000))
                    .executes(safe.apply(ctx -> this.list(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "page"))))));
    }

    private static java.util.function.Predicate<CommandSourceStack> has(final String permission) {
        return source -> Permissions.has(source.getSender(), permission);
    }

    // ================================================================== helpers

    private static boolean deny(final CommandSender sender, final String permission) {
        if (Permissions.has(sender, permission)) {
            return false;
        }
        Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
        return true;
    }

    /** True (after telling the sender) when rules can't be changed right now. */
    private boolean refused(final CommandSender sender) {
        final RuleService.Refusal refusal = this.rules.refusal();
        if (refusal == null) {
            return false;
        }
        Texts.send(sender, Msg.of(refusal == RuleService.Refusal.BUSY ? "omodcontrol.storage.busy" : "omodcontrol.storage.unavailable"),
            refusal == RuleService.Refusal.BUSY ? Sounds.WARN : Sounds.ERROR);
        return true;
    }

    static Component decision(final Decision decision) {
        return Msg.of("omodcontrol.decision." + decision.configName());
    }

    private static Component decision(final RuleRecord rule) {
        return decision(RuleSet.decision(rule));
    }

    /** The name shown for a subject without a rule: what is known about it, else the id (hashes shortened). */
    String nameOf(final String subject) {
        final RuleRecord rule = this.checks.rules().get(subject);
        if (rule != null && !rule.name().isBlank()) {
            return rule.name();
        }
        final String target = subject.substring(subject.indexOf(':') + 1);
        if (subject.startsWith(RuleRecord.PROJECT)) {
            final ProjectRecord project = this.checks.files().project(target);
            return project == null || project.title().isBlank() ? target : project.title();
        }
        if (subject.startsWith(RuleRecord.FILE)) {
            final FileRecord file = this.checks.files().file(target);
            if (file != null && !file.fileName().isBlank()) {
                return file.fileName();
            }
            return target.substring(0, 12) + "…";
        }
        return target;
    }

    private void reportModrinthError(final CommandSender sender, final String what, final Throwable error) {
        final String reason = ModrinthException.reason(error);
        this.logger.warn("Modrinth failed while " + what + " for " + sender.getName() + ": " + reason);
        Texts.send(sender, Msg.of("omodcontrol.rules.modrinth-failed", Argument.string("reason", reason)), Sounds.ERROR);
    }

    // ================================================================== add / rule

    /** {@code /mods add <project> <decision>}: looks the project up on Modrinth by id or slug. */
    int add(final CommandSender sender, final String project, final Decision decision) {
        if (deny(sender, Permissions.RULES) || this.refused(sender)) {
            return 0;
        }
        this.modrinth.project(project).whenCompleteAsync((found, error) -> {
            if (error != null) {
                this.reportModrinthError(sender, "looking up " + project, error);
                return;
            }
            if (found.isEmpty()) {
                Texts.send(sender, Msg.of("omodcontrol.rules.unknown-project", Argument.string("project", project)), Sounds.ERROR);
                return;
            }
            final ModrinthClient.Project p = found.get();
            this.checks.files().rememberProject(new ProjectRecord(p.id(), p.slug(), p.title(), p.type(), this.clock.getAsLong()));
            this.set(sender, RuleRecord.PROJECT + p.id(), p.title().isBlank() ? p.slug() : p.title(), decision);
        }, this.mainThread);
        return Command.SINGLE_SUCCESS;
    }

    /** {@code /mods rule <kind> <target> <decision>}: a rule by exact subject, without asking Modrinth. */
    int rule(final CommandSender sender, final TargetArgument.Kind kind, final String target, final Decision decision) {
        if (deny(sender, Permissions.RULES) || this.refused(sender)) {
            return 0;
        }
        final String subject = kind.prefix() + target;
        this.set(sender, subject, this.nameOf(subject), decision);
        return Command.SINGLE_SUCCESS;
    }

    private void set(final CommandSender sender, final String subject, final String name, final Decision decision) {
        final RuleRecord rule = this.rules.set(Actor.of(sender), subject, name, decision);
        if (rule == null) {
            this.refused(sender);
            return;
        }
        Texts.send(sender, Msg.of("omodcontrol.rules.set", Argument.string("name", rule.name()), Argument.component("decision", decision(decision))),
            Sounds.SUCCESS);
    }

    // ================================================================== remove

    /** {@code /mods remove <kind> <target> [confirm]}: deleting a rule asks for confirmation first. */
    int remove(final CommandSender sender, final String subject, final boolean confirmed) {
        if (deny(sender, Permissions.RULES) || this.refused(sender)) {
            return 0;
        }
        final RuleRecord rule = this.checks.rules().get(subject);
        if (rule == null) {
            Texts.send(sender, Msg.of("omodcontrol.rules.no-rule", Argument.string("subject", subject)), Sounds.ERROR);
            return 0;
        }
        if (!confirmed) {
            final Component body = Msg.of("omodcontrol.rules.confirm-body", Argument.string("name", rule.name()),
                Argument.component("decision", decision(rule)));
            if (sender instanceof final Player player) {
                this.dialogs.confirmDestructive(player, Msg.of("omodcontrol.rules.confirm-title"), body, () -> this.remove(player, subject, true));
            } else {
                Texts.send(sender, body, null);
                Texts.send(sender, Msg.of("omodcontrol.rules.confirm-console"), null);
            }
            return Command.SINGLE_SUCCESS;
        }
        final RuleRecord removed = this.rules.remove(Actor.of(sender), subject);
        if (removed == null) {
            // removed in the meantime, or the storage stopped accepting changes
            if (!this.refused(sender)) {
                Texts.send(sender, Msg.of("omodcontrol.rules.no-rule", Argument.string("subject", subject)), Sounds.ERROR);
            }
            return 0;
        }
        Texts.send(sender, Msg.of("omodcontrol.rules.removed", Argument.string("name", removed.name())), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== minimum version

    /**
     * {@code /mods minversion <project> <version|none> [grace-days]}: the oldest version of a project
     * that is let in, by Modrinth version id or version number, for the configured game version.
     */
    int minVersion(final CommandSender sender, final String project, final String version, final int graceDays) {
        if (deny(sender, Permissions.RULES) || this.refused(sender)) {
            return 0;
        }
        final String subject = RuleRecord.PROJECT + project;
        final RuleRecord rule = this.checks.rules().get(subject);
        if (rule == null) {
            Texts.send(sender, Msg.of("omodcontrol.rules.minversion-needs-rule", Argument.string("project", project)), Sounds.ERROR);
            return 0;
        }
        if (!RuleSet.decision(rule).allows()) {
            Texts.send(sender, Msg.of("omodcontrol.rules.minversion-blocked", Argument.string("name", rule.name())), Sounds.ERROR);
            return 0;
        }
        if ("none".equalsIgnoreCase(version)) {
            if (this.rules.minVersion(Actor.of(sender), subject, null, "", 0, 0) == null) {
                this.refused(sender);
                return 0;
            }
            Texts.send(sender, Msg.of("omodcontrol.rules.minversion-cleared", Argument.string("name", rule.name())), Sounds.SUCCESS);
            return Command.SINGLE_SUCCESS;
        }
        final ProjectRecord known = this.checks.files().project(project);
        final boolean mod = known == null || known.type().isEmpty() || "mod".equals(known.type());
        final String game = this.checks.settings().gameVersion();
        this.modrinth.projectVersions(project, mod ? this.checks.settings().loader() : null, game).whenCompleteAsync((versions, error) -> {
            if (error != null) {
                this.reportModrinthError(sender, "reading the versions of " + project, error);
                return;
            }
            final ModrinthClient.@Nullable Version match = versions.stream()
                .filter(v -> v.id().equals(version) || v.versionNumber().equals(version))
                .filter(v -> v.published() > 0)
                .findFirst().orElse(null);
            if (match == null) {
                Texts.send(sender, Msg.of("omodcontrol.rules.version-not-found", Argument.string("name", rule.name()),
                    Argument.string("version", version), Argument.string("game", game)), Sounds.ERROR);
                return;
            }
            final long graceUntil = graceDays > 0 ? this.clock.getAsLong() + graceDays * DAY : 0;
            if (this.rules.minVersion(Actor.of(sender), subject, match.id(), match.versionNumber(), match.published(), graceUntil) == null) {
                this.refused(sender);
                return;
            }
            final Locale locale = Texts.localeOf(sender);
            final Component grace = graceUntil == 0 ? Component.empty()
                : Msg.of("omodcontrol.rules.minversion-grace", Argument.component("date", this.texts.date(graceUntil, locale)));
            Texts.send(sender, Msg.of("omodcontrol.rules.minversion-set", Argument.string("name", rule.name()),
                Argument.string("version", match.versionNumber()), Argument.component("grace", grace)), Sounds.SUCCESS);
        }, this.mainThread);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== list

    /** {@code /mods rules [page]}: every rule, required first, then by name. */
    int list(final CommandSender sender, final int page) {
        if (deny(sender, Permissions.INSPECT)) {
            return 0;
        }
        final List<RuleRecord> all = this.checks.rules().rules().values().stream()
            .sorted(Comparator.comparing((RuleRecord r) -> RuleSet.decision(r).ordinal())
                .thenComparing(r -> r.name().toLowerCase(Locale.ROOT)).thenComparing(RuleRecord::subject))
            .toList();
        if (all.isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.rules.list-empty"));
            return Command.SINGLE_SUCCESS;
        }
        final int from = (page - 1) * PAGE_SIZE;
        if (from >= all.size()) {
            sender.sendMessage(Msg.of("omodcontrol.rules.no-page"));
            return Command.SINGLE_SUCCESS;
        }
        final Locale locale = Texts.localeOf(sender);
        sender.sendMessage(Msg.of("omodcontrol.rules.list-header", Argument.component("count", this.texts.number(all.size(), locale)),
            Argument.component("page", this.texts.number(page, locale))));
        for (final RuleRecord rule : all.subList(from, Math.min(all.size(), from + PAGE_SIZE))) {
            final Component min = rule.minPublished() > 0
                ? Msg.of("omodcontrol.rules.list-min", Argument.component("date", this.texts.date(rule.minPublished(), locale)))
                : Component.empty();
            sender.sendMessage(Msg.of("omodcontrol.rules.list-line", Argument.string("name", rule.name()), Argument.string("subject", rule.subject()),
                Argument.component("decision", decision(rule)), Argument.component("min", min)));
        }
        if (from + PAGE_SIZE < all.size()) {
            final String next = "/" + ModsCommand.ROOT + " rules " + (page + 1);
            sender.sendMessage(Msg.of("omodcontrol.rules.more", Argument.component("command", Component.text(next, Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand(next)).hoverEvent(HoverEvent.showText(Msg.of("omodcontrol.common.click-to-run"))))));
        }
        return Command.SINGLE_SUCCESS;
    }
}
