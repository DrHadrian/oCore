package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.protocol.Protocol;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides what a player's reported mods and packs mean under the rules. Pure logic: no server, no
 * storage, no network; everything it needs is in {@link Input}, so it is tested directly and can
 * run on any thread.
 *
 * <p>For each reported file, the first rule that matches wins:
 * <ol>
 *   <li>{@code file:<sha512>}: this exact file</li>
 *   <li>{@code project:<id>}: any file of this Modrinth project</li>
 *   <li>{@code mod:<id>}: the mod id it reports</li>
 *   <li>otherwise it is unlisted: {@link Input#unlistedMods} or {@link Input#unlistedPacks} decides</li>
 * </ol>
 * Before that, a file Modrinth doesn't know but whose mod id and version match a Modrinth file of a
 * project (a modified copy) is blocked, unless a {@code file:} rule decides it. Files the plugin
 * couldn't look up (Modrinth unreachable) are let in and looked at on the next login. Built-in mods
 * ({@link #BUILT_IN}) are ignored; mods inside another mod's jar are covered by that jar, unless a
 * {@code mod:} rule blocks them.
 */
public final class Checker {

    /** Mods every Fabric client reports without a file of its own. */
    public static final Set<String> BUILT_IN = Set.of("minecraft", "java", "fabricloader");

    /**
     * The mod id of the oModControl client mod, which reports itself like every other mod. It is
     * always allowed, whichever file it comes in: a jar that only claims this id can't run beside the
     * real one (Fabric refuses two mods with the same id), and one that replaces it controls the
     * report anyway.
     */
    public static final String COMPANION = "omodcontrol";

    private Checker() {
    }

    /**
     * Where a download comes from, for required and recommended projects (the newest fitting
     * version, looked up beforehand).
     */
    public record Install(String project, String name, String version, String url, String sha512, String fileName) {
    }

    /**
     * Everything a decision needs.
     *
     * @param entries          what the client reported
     * @param files            what Modrinth said about the reported hashes; a hash missing here couldn't be looked up
     * @param rules            the rules
     * @param modrinthVersions {@code modId@version} of files Modrinth knows, to their project (finds modified copies)
     * @param installs         downloads for required and recommended projects, by project id
     * @param names            project titles by project id
     * @param unlistedMods     what happens with mods no rule covers
     * @param unlistedPacks    what happens with resource and shader packs no rule covers
     * @param now              the time (epoch ms)
     * @param packUrl          where the server's modpack is, or ""
     */
    public record Input(List<Entry> entries, Map<String, FileRecord> files, RuleSet rules, Map<String, String> modrinthVersions,
                        Map<String, Install> installs, Map<String, String> names, Unlisted unlistedMods, Unlisted unlistedPacks, long now,
                        String packUrl) {
        public Input {
            entries = List.copyOf(entries);
            files = Map.copyOf(files);
            modrinthVersions = Map.copyOf(modrinthVersions);
            installs = Map.copyOf(installs);
            names = Map.copyOf(names);
        }
    }

    /** Why an entry got its outcome. */
    public enum Source {
        /** A staff rule. */
        RULE,
        /** No rule: the unlisted setting. */
        UNLISTED,
        /** Built into the client. */
        BUILT_IN,
        /** Inside another mod's jar. */
        NESTED,
        /** Couldn't be looked up; let in for now. */
        UNRESOLVED,
        /** A modified copy of a Modrinth file. */
        TAMPERED
    }

    /** What happens with an entry. */
    public enum Outcome {
        /** Fine. */
        OK,
        /** Must be removed before joining. */
        DISABLE,
        /** Must be updated before joining. */
        UPDATE,
        /** Should be updated; still let in until the deadline. */
        UPDATE_LATER,
        /** Not allowed, the player is refused. */
        REFUSE
    }

    /**
     * The decision about one reported entry.
     *
     * @param entry   what was reported
     * @param subject what it counts as for rules and the queue: {@code project:...}, {@code file:...}
     *                or {@code mod:...}; null for built-in and nested mods
     * @param source  why
     * @param outcome what happens
     */
    public record Finding(Entry entry, @Nullable String subject, Source source, Outcome outcome) {
    }

    /**
     * The whole decision.
     *
     * @param result   OK, FIX (must change something) or BLOCKED (refused)
     * @param actions  what the player should do, required ones first
     * @param deadline the earliest grace deadline of an update that is still optional (epoch ms), 0 for none
     * @param findings one per reported entry, in report order
     * @param missing  required rules nobody's entry satisfied, by subject
     */
    public record Evaluation(Protocol.Result result, List<Protocol.Action> actions, long deadline, List<Finding> findings, List<String> missing) {
        public Evaluation {
            actions = List.copyOf(actions);
            findings = List.copyOf(findings);
            missing = List.copyOf(missing);
        }

        /** Subjects nobody decided on yet (for the approval queue). */
        public List<String> unlisted() {
            return this.findings.stream().filter(f -> f.source() == Source.UNLISTED && f.subject() != null).map(Finding::subject).distinct().toList();
        }
    }

    public static Evaluation evaluate(final Input in) {
        final List<Finding> findings = new ArrayList<>();
        final List<Protocol.Action> required = new ArrayList<>();
        final List<Protocol.Action> optional = new ArrayList<>();
        final Set<String> presentProjects = new HashSet<>();
        final Set<String> presentHashes = new HashSet<>();
        final Set<String> presentMods = new HashSet<>();
        boolean refused = false;
        long deadline = 0;

        for (final Entry entry : in.entries()) {
            if (entry.kind() == Entry.Kind.MOD) {
                presentMods.add(entry.id());
            }
            final Finding finding = decide(in, entry);
            findings.add(finding);
            if (entry.sha512() != null) {
                presentHashes.add(entry.sha512());
                final FileRecord file = in.files().get(entry.sha512());
                if (file != null && file.onModrinth() && file.project() != null) {
                    presentProjects.add(file.project());
                }
            }
            switch (finding.outcome()) {
                case OK -> { }
                case REFUSE -> {
                    refused = true;
                    required.add(disable(in, entry, finding));
                }
                case DISABLE -> required.add(disable(in, entry, finding));
                case UPDATE, UPDATE_LATER -> {
                    final boolean now = finding.outcome() == Outcome.UPDATE;
                    final RuleRecord rule = in.rules().get(finding.subject() == null ? "" : finding.subject());
                    final String project = rule == null ? "" : rule.target();
                    (now ? required : optional).add(update(in, project, entry, now));
                    if (!now && rule != null && (deadline == 0 || rule.graceUntil() < deadline)) {
                        deadline = rule.graceUntil();
                    }
                }
            }
        }

        final List<String> missing = new ArrayList<>();
        for (final RuleRecord rule : in.rules().with(Decision.REQUIRED)) {
            if (!satisfied(rule, presentProjects, presentHashes, presentMods)) {
                missing.add(rule.subject());
                required.add(install(in, rule, Protocol.ActionType.INSTALL, true));
            }
        }
        for (final RuleRecord rule : in.rules().with(Decision.RECOMMENDED)) {
            if (!satisfied(rule, presentProjects, presentHashes, presentMods)) {
                optional.add(install(in, rule, Protocol.ActionType.RECOMMEND, false));
            }
        }

        final Protocol.Result result = refused ? Protocol.Result.BLOCKED : required.isEmpty() ? Protocol.Result.OK : Protocol.Result.FIX;
        final List<Protocol.Action> actions = new ArrayList<>(required);
        actions.addAll(optional);
        return new Evaluation(result, actions, deadline, findings, missing);
    }

    private static Finding decide(final Input in, final Entry entry) {
        if (entry.kind() == Entry.Kind.MOD && COMPANION.equals(entry.id()) && !entry.nested()) {
            return new Finding(entry, null, Source.BUILT_IN, Outcome.OK);
        }
        final String hash = entry.sha512();
        if (hash == null) {
            if (entry.nested()) {
                final RuleRecord rule = in.rules().mod(entry.id());
                final boolean blocked = rule != null && RuleSet.decision(rule) == Decision.BLOCKED;
                return blocked ? new Finding(entry, rule.subject(), Source.RULE, Outcome.DISABLE) : new Finding(entry, null, Source.NESTED, Outcome.OK);
            }
            if (entry.kind() == Entry.Kind.MOD && BUILT_IN.contains(entry.id())) {
                return new Finding(entry, null, Source.BUILT_IN, Outcome.OK);
            }
            // A mod without a file that isn't built in: only its mod id can be judged.
            final RuleRecord rule = in.rules().mod(entry.id());
            if (rule != null) {
                return new Finding(entry, rule.subject(), Source.RULE, RuleSet.decision(rule).allows() ? Outcome.OK : Outcome.DISABLE);
            }
            return unlisted(in, entry, RuleRecord.MOD + entry.id());
        }

        final RuleRecord fileRule = in.rules().file(hash);
        if (fileRule != null) {
            return new Finding(entry, fileRule.subject(), Source.RULE, RuleSet.decision(fileRule).allows() ? Outcome.OK : Outcome.DISABLE);
        }
        final FileRecord file = in.files().get(hash);
        if (file == null) {
            return new Finding(entry, RuleRecord.FILE + hash, Source.UNRESOLVED, Outcome.OK);
        }
        if (file.onModrinth() && file.project() != null) {
            final RuleRecord rule = in.rules().project(file.project());
            if (rule != null) {
                return new Finding(entry, rule.subject(), Source.RULE, projectOutcome(in, rule, file));
            }
            final RuleRecord modRule = entry.kind() == Entry.Kind.MOD ? in.rules().mod(entry.id()) : null;
            if (modRule != null) {
                return new Finding(entry, modRule.subject(), Source.RULE, RuleSet.decision(modRule).allows() ? Outcome.OK : Outcome.DISABLE);
            }
            return unlisted(in, entry, RuleRecord.PROJECT + file.project());
        }
        // Not on Modrinth.
        if (entry.kind() == Entry.Kind.MOD && in.modrinthVersions().containsKey(entry.id() + "@" + entry.version())) {
            return new Finding(entry, RuleRecord.FILE + hash, Source.TAMPERED, Outcome.REFUSE);
        }
        final RuleRecord modRule = entry.kind() == Entry.Kind.MOD ? in.rules().mod(entry.id()) : null;
        if (modRule != null) {
            return new Finding(entry, modRule.subject(), Source.RULE, RuleSet.decision(modRule).allows() ? Outcome.OK : Outcome.DISABLE);
        }
        return unlisted(in, entry, RuleRecord.FILE + hash);
    }

    /** An allowed project's file may still be too old. */
    private static Outcome projectOutcome(final Input in, final RuleRecord rule, final FileRecord file) {
        if (!RuleSet.decision(rule).allows()) {
            return Outcome.DISABLE;
        }
        if (rule.minPublished() > 0 && file.published() > 0 && file.published() < rule.minPublished()) {
            return rule.graceUntil() > in.now() ? Outcome.UPDATE_LATER : Outcome.UPDATE;
        }
        return Outcome.OK;
    }

    private static Finding unlisted(final Input in, final Entry entry, final String subject) {
        final Unlisted policy = entry.kind() == Entry.Kind.MOD ? in.unlistedMods() : in.unlistedPacks();
        return new Finding(entry, subject, Source.UNLISTED, policy == Unlisted.ALLOW ? Outcome.OK : Outcome.DISABLE);
    }

    private static boolean satisfied(final RuleRecord rule, final Set<String> projects, final Set<String> hashes, final Set<String> mods) {
        final String target = rule.target();
        if (rule.subject().startsWith(RuleRecord.PROJECT)) {
            return projects.contains(target);
        }
        if (rule.subject().startsWith(RuleRecord.FILE)) {
            return hashes.contains(target);
        }
        return mods.contains(target);
    }

    private static String nameOf(final Input in, final @Nullable String project, final String fallback) {
        if (project != null) {
            final String name = in.names().get(project);
            if (name != null && !name.isBlank()) {
                return name;
            }
        }
        return fallback;
    }

    private static Protocol.Action disable(final Input in, final Entry entry, final Finding finding) {
        final FileRecord file = entry.sha512() == null ? null : in.files().get(entry.sha512());
        final String name = nameOf(in, file == null ? null : file.project(), entry.id());
        return new Protocol.Action(Protocol.ActionType.DISABLE, true, cut(name, 128), file == null || file.project() == null ? "" : file.project(), "",
            "", entry.sha512() == null ? "" : entry.sha512(), entry.fileName());
    }

    private static Protocol.Action update(final Input in, final String project, final Entry entry, final boolean required) {
        final Install install = in.installs().get(project);
        final String name = nameOf(in, project.isEmpty() ? null : project, entry.id());
        if (install == null) {
            return new Protocol.Action(Protocol.ActionType.UPDATE, required, cut(name, 128), project, "", "", "", entry.fileName());
        }
        return new Protocol.Action(Protocol.ActionType.UPDATE, required, cut(name, 128), project, install.version(), install.url(), install.sha512(),
            install.fileName());
    }

    private static Protocol.Action install(final Input in, final RuleRecord rule, final Protocol.ActionType type, final boolean required) {
        final boolean isProject = rule.subject().startsWith(RuleRecord.PROJECT);
        final Install install = isProject ? in.installs().get(rule.target()) : null;
        final String name = rule.name().isBlank() ? rule.target() : rule.name();
        if (install == null) {
            return new Protocol.Action(type, required, cut(name, 128), isProject ? rule.target() : "", "", "", "", "");
        }
        return new Protocol.Action(type, required, cut(name, 128), install.project(), install.version(), install.url(), install.sha512(),
            install.fileName());
    }

    private static String cut(final String text, final int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }
}
