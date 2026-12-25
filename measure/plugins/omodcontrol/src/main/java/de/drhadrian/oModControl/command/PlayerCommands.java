package de.drhadrian.oModControl.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.CheckSettings;
import de.drhadrian.oModControl.check.Checker;
import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.check.ExemptService;
import de.drhadrian.oModControl.check.ReportCodec;
import de.drhadrian.oModControl.check.RuleSet;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.storage.ExemptionRecord;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.ReportRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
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
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/** Staff commands about one player: {@code inspect}, {@code exempt} and {@code unexempt}. */
public final class PlayerCommands {

    /** The longest exemption without {@code omodcontrol.admin.exempt-long}. */
    public static final int MODERATOR_MAX_MINUTES = 60;
    /** The longest exemption at all (one year). */
    public static final int MAX_MINUTES = 525_600;
    /** Mods and packs per page of {@code /mods inspect}. */
    static final int PAGE_SIZE = 15;

    private final CheckService checks;
    private final ExemptService exempts;
    private final StorageManager storage;
    private final Texts texts;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Logger logger;

    public PlayerCommands(final CheckService checks, final ExemptService exempts, final StorageManager storage, final Texts texts,
                          final Executor mainThread, final LongSupplier clock, final Logger logger) {
        this.checks = checks;
        this.exempts = exempts;
        this.storage = storage;
        this.texts = texts;
        this.mainThread = mainThread;
        this.clock = clock;
        this.logger = logger;
    }

    public List<LiteralArgumentBuilder<CommandSourceStack>> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return List.of(
            Commands.literal("inspect").requires(has(Permissions.INSPECT))
                .then(Commands.argument("player", new PlayerArgument(this.checks))
                    .executes(safe.apply(ctx -> this.inspect(ctx.getSource().getSender(), ctx.getArgument("player", KnownPlayer.class), 1)))
                    .then(Commands.argument("page", IntegerArgumentType.integer(1, 100_000))
                        .executes(safe.apply(ctx -> this.inspect(ctx.getSource().getSender(), ctx.getArgument("player", KnownPlayer.class),
                            IntegerArgumentType.getInteger(ctx, "page")))))),
            Commands.literal("exempt").requires(has(Permissions.EXEMPT))
                .then(Commands.argument("player", new PlayerArgument(this.checks))
                    .then(Commands.argument("minutes", IntegerArgumentType.integer(1, MAX_MINUTES))
                        .executes(safe.apply(ctx -> this.exempt(ctx.getSource().getSender(), ctx.getArgument("player", KnownPlayer.class),
                            IntegerArgumentType.getInteger(ctx, "minutes"), "")))
                        .then(Commands.argument("reason", StringArgumentType.greedyString())
                            .executes(safe.apply(ctx -> this.exempt(ctx.getSource().getSender(), ctx.getArgument("player", KnownPlayer.class),
                                IntegerArgumentType.getInteger(ctx, "minutes"), StringArgumentType.getString(ctx, "reason"))))))),
            Commands.literal("unexempt").requires(has(Permissions.EXEMPT))
                .then(Commands.argument("player", new PlayerArgument(this.checks))
                    .executes(safe.apply(ctx -> this.unexempt(ctx.getSource().getSender(), ctx.getArgument("player", KnownPlayer.class))))));
    }

    private static java.util.function.Predicate<CommandSourceStack> has(final String permission) {
        return source -> Permissions.has(source.getSender(), permission);
    }

    private static boolean deny(final CommandSender sender, final String permission) {
        if (Permissions.has(sender, permission)) {
            return false;
        }
        Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
        return true;
    }

    private boolean unwritable(final CommandSender sender) {
        if (this.storage.writable()) {
            return false;
        }
        final boolean migrating = this.storage.state() == StorageManager.State.MIGRATING;
        Texts.send(sender, Msg.of(migrating ? "omodcontrol.storage.busy" : "omodcontrol.storage.unavailable"), migrating ? Sounds.WARN : Sounds.ERROR);
        return true;
    }

    // ================================================================== exempt

    int exempt(final CommandSender sender, final KnownPlayer target, final int minutes, final String reason) {
        if (deny(sender, Permissions.EXEMPT)) {
            return 0;
        }
        if (minutes > MODERATOR_MAX_MINUTES && !Permissions.has(sender, Permissions.EXEMPT_LONG)) {
            Texts.send(sender, Msg.of("omodcontrol.exempt.too-long", Argument.component("max",
                this.texts.number(MODERATOR_MAX_MINUTES, Texts.localeOf(sender)))), Sounds.ERROR);
            return 0;
        }
        if (this.unwritable(sender)) {
            return 0;
        }
        final ExemptionRecord exemption = this.exempts.exempt(Actor.of(sender), target.id(), target.name(), minutes, reason);
        if (exemption == null) {
            this.unwritable(sender);
            return 0;
        }
        Texts.send(sender, Msg.of("omodcontrol.exempt.added", Argument.string("player", target.name()),
            Argument.component("until", this.texts.dateTime(exemption.until(), Texts.localeOf(sender)))), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    int unexempt(final CommandSender sender, final KnownPlayer target) {
        if (deny(sender, Permissions.EXEMPT) || this.unwritable(sender)) {
            return 0;
        }
        if (this.exempts.end(Actor.of(sender), target.id()) == null) {
            Texts.send(sender, Msg.of("omodcontrol.exempt.none", Argument.string("player", target.name())), Sounds.ERROR);
            return 0;
        }
        Texts.send(sender, Msg.of("omodcontrol.exempt.removed", Argument.string("player", target.name())), Sounds.SUCCESS);
        return Command.SINGLE_SUCCESS;
    }

    // ================================================================== inspect

    /**
     * {@code /mods inspect <player> [page]}: the player's last check, and every mod and pack they had,
     * with what it means under the rules as they are now (so staff see at once whether a rule change
     * already fixed it). Problems come first, then the rest by name, {@link #PAGE_SIZE} per page.
     */
    int inspect(final CommandSender sender, final KnownPlayer target, final int page) {
        if (deny(sender, Permissions.INSPECT)) {
            return 0;
        }
        if (this.storage.locked()) {
            Texts.send(sender, Msg.of("omodcontrol.storage.unavailable"), Sounds.ERROR);
            return 0;
        }
        this.storage.table(RecordType.REPORTS).find(target.id()).whenCompleteAsync((report, error) -> {
            if (error != null) {
                this.logger.error("Could not read the mod check of " + target.name() + " for " + sender.getName() + ": "
                    + StorageException.reason(error));
                Texts.send(sender, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
                return;
            }
            if (report.isEmpty()) {
                sender.sendMessage(Msg.of("omodcontrol.inspect.never", Argument.string("player", target.name())));
                return;
            }
            this.show(sender, target, report.get(), page);
        }, this.mainThread);
        return Command.SINGLE_SUCCESS;
    }

    /** One line of the list: the status key, the name to show and the entry (null for a missing required mod). */
    private record Line(String status, String name, @Nullable Entry entry, boolean problem) {
    }

    private void show(final CommandSender sender, final KnownPlayer target, final ReportRecord report, final int page) {
        final Locale locale = Texts.localeOf(sender);
        final List<Entry> entries = ReportCodec.readEntries(report.entries());
        final List<Line> lines = new ArrayList<>();
        int hidden = 0;
        if (!entries.isEmpty()) {
            final Checker.Evaluation now = this.evaluate(entries);
            final List<Line> fine = new ArrayList<>();
            for (final Checker.Finding finding : now.findings()) {
                final @Nullable String problem = statusKey(finding);
                if (problem != null) {
                    lines.add(new Line(problem, this.name(finding), finding.entry(), true));
                } else if (finding.source() == Checker.Source.BUILT_IN || finding.source() == Checker.Source.NESTED) {
                    hidden++; // part of the game, or covered by the mod whose jar it is in
                } else {
                    fine.add(new Line(this.fineKey(finding), this.name(finding), finding.entry(), false));
                }
            }
            for (final String subject : now.missing()) {
                final RuleRecord rule = this.checks.rules().get(subject);
                lines.add(new Line("missing", rule == null ? subject : rule.name(), null, true));
            }
            fine.sort(Comparator.comparing((Line line) -> line.name().toLowerCase(Locale.ROOT)).thenComparing(Line::name));
            lines.addAll(fine);
        }
        final int pages = Math.max(1, (lines.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) {
            sender.sendMessage(Msg.of("omodcontrol.inspect.no-page", Argument.component("page", this.texts.number(page, locale)),
                Argument.component("pages", this.texts.number(pages, locale))));
            return;
        }
        sender.sendMessage(Msg.of(page == 1 ? "omodcontrol.inspect.header" : "omodcontrol.inspect.header-page",
            Argument.string("player", target.name()),
            Argument.component("time", this.texts.dateTime(report.at(), locale)),
            Argument.component("page", this.texts.number(page, locale)),
            Argument.component("pages", this.texts.number(pages, locale))));
        if (page == 1) {
            sender.sendMessage(Msg.of("omodcontrol.inspect.result", Argument.component("result", Msg.of("omodcontrol.inspect.result-" + resultKey(report)))));
            sender.sendMessage(report.companion().isEmpty() ? Msg.of("omodcontrol.inspect.companion-none")
                : Msg.of("omodcontrol.inspect.companion", Argument.string("version", report.companion())));
            final ExemptionRecord exemption = this.checks.exemption(target.id());
            if (exemption != null) {
                sender.sendMessage(Msg.of("omodcontrol.inspect.exempt", Argument.component("until", this.texts.dateTime(exemption.until(), locale)),
                    Argument.string("by", exemption.byName()), Argument.string("reason", exemption.reason().isEmpty() ? "-" : exemption.reason())));
            }
            if (!lines.isEmpty()) {
                final long problems = lines.stream().filter(Line::problem).count();
                sender.sendMessage(Msg.of(problems == 0 ? "omodcontrol.inspect.list-header" : "omodcontrol.inspect.list-header-problems",
                    Argument.component("count", this.texts.number(lines.size(), locale)),
                    Argument.component("problems", this.texts.number(problems, locale))));
            }
        }
        final int from = (page - 1) * PAGE_SIZE;
        for (final Line line : lines.subList(from, Math.min(from + PAGE_SIZE, lines.size()))) {
            final Entry entry = line.entry();
            if (entry == null) {
                sender.sendMessage(Msg.of("omodcontrol.inspect.missing", Argument.string("name", line.name())));
                continue;
            }
            sender.sendMessage(Msg.of("omodcontrol.inspect.line", Argument.component("status", Msg.of("omodcontrol.inspect.status-" + line.status())),
                Argument.string("name", line.name()), Argument.string("version", entry.version().isEmpty() ? "-" : entry.version()),
                Argument.string("file", entry.fileName().isEmpty() ? "-" : entry.fileName())));
        }
        if (page == pages && hidden > 0) {
            sender.sendMessage(Msg.of("omodcontrol.inspect.hidden", Argument.component("count", this.texts.number(hidden, locale))));
        }
        if (page < pages) {
            final String next = "/" + ModsCommand.ROOT + " inspect " + target.name() + " " + (page + 1);
            sender.sendMessage(Msg.of("omodcontrol.inspect.more", Argument.component("command", Component.text(next, Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand(next)).hoverEvent(HoverEvent.showText(Msg.of("omodcontrol.common.click-to-run"))))));
        }
    }

    /** The project's name, else the rule's name, else the mod id or pack file name. */
    private String name(final Checker.Finding finding) {
        final Entry entry = finding.entry();
        final Map<String, String> names = this.checks.files().names();
        final FileRecord file = entry.sha512() == null ? null : this.checks.files().file(entry.sha512());
        if (file != null && file.project() != null && names.containsKey(file.project())) {
            return names.get(file.project());
        }
        final RuleRecord rule = finding.subject() == null ? null : this.checks.rules().get(finding.subject());
        return rule != null && !rule.name().isEmpty() ? rule.name() : entry.id();
    }

    /** The status of an entry that is fine: what its rule says (required, recommended, allowed). */
    private String fineKey(final Checker.Finding finding) {
        final RuleRecord rule = finding.subject() == null ? null : this.checks.rules().get(finding.subject());
        final @Nullable Decision decision = rule == null ? null : Decision.parse(rule.decision());
        if (decision == null) {
            return "fine";
        }
        return switch (decision) {
            case REQUIRED -> "required";
            case RECOMMENDED -> "recommended";
            case ALLOWED -> "allowed";
            case BLOCKED -> "fine"; // can't be fine and blocked; shown neutrally should it ever happen
        };
    }

    /** The stored entries under the current rules and knowledge. */
    private Checker.Evaluation evaluate(final List<Entry> entries) {
        final Map<String, FileRecord> files = new HashMap<>();
        for (final Entry entry : entries) {
            if (entry.sha512() != null) {
                final FileRecord file = this.checks.files().file(entry.sha512());
                if (file != null) {
                    files.put(entry.sha512(), file);
                }
            }
        }
        final CheckSettings settings = this.checks.settings();
        final RuleSet rules = this.checks.rules();
        return Checker.evaluate(new Checker.Input(entries, files, rules, this.checks.files().modrinthVersions(), this.checks.installs().all(),
            this.checks.files().names(), settings.unlistedMods(), settings.unlistedPacks(), this.clock.getAsLong(), settings.packUrl()));
    }

    /** A known result, else "other" (a value from a newer version). */
    private static String resultKey(final ReportRecord report) {
        return switch (report.result()) {
            case "ok", "fix", "blocked", "missing", "error", "internal", "off" -> report.result();
            default -> "other";
        };
    }

    /** The status of an entry worth listing, or null when it is fine. */
    static @Nullable String statusKey(final Checker.Finding finding) {
        return switch (finding.outcome()) {
            case DISABLE -> "remove";
            case UPDATE -> "update";
            case UPDATE_LATER -> "update-later";
            case REFUSE -> "modified";
            case OK -> switch (finding.source()) {
                case UNLISTED -> "undecided";
                case UNRESOLVED -> "unresolved";
                default -> null;
            };
        };
    }
}
