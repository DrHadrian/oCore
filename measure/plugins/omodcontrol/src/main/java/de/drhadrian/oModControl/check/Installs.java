package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Downloads for the projects players may be told to install or update: required and recommended
 * projects, and projects with a minimum version. Worked out ahead of time (on enable, after rule
 * changes and every hour), so a login never waits for it. The newest release for the configured
 * loader and game version wins; without a release the newest beta, then alpha.
 */
public final class Installs {

    private final ModrinthClient client;
    private final Logger logger;
    private volatile Map<String, Checker.Install> byProject = Map.of();
    private volatile String lastProblem = "";

    public Installs(final ModrinthClient client, final Logger logger) {
        this.client = client;
        this.logger = logger;
    }

    public Map<String, Checker.Install> all() {
        return this.byProject;
    }

    /** Why the last refresh couldn't find everything, or "". */
    public String lastProblem() {
        return this.lastProblem;
    }

    /** The project ids that need a download under these rules. */
    static Set<String> wanted(final RuleSet rules) {
        final Set<String> out = new java.util.TreeSet<>();
        for (final RuleRecord rule : rules.rules().values()) {
            if (!rule.subject().startsWith(RuleRecord.PROJECT)) {
                continue;
            }
            final Decision decision = RuleSet.decision(rule);
            if (decision == Decision.REQUIRED || decision == Decision.RECOMMENDED || rule.minPublished() > 0 && decision.allows()) {
                out.add(rule.target());
            }
        }
        return out;
    }

    /**
     * Looks the downloads up again. Projects that fail keep their previous download. Completes when
     * done; never fails.
     *
     * @param projectType the project's type ({@code mod}, {@code resourcepack}, ...) by id, when known (packs aren't filtered by loader)
     * @param packFiles   the modpack's files by project: players are offered exactly these versions, Modrinth isn't asked
     */
    public CompletableFuture<Void> refresh(final RuleSet rules, final String loader, final String gameVersion,
                                           final Function<String, @Nullable ProjectRecord> projectType,
                                           final java.util.Map<String, de.drhadrian.oModControl.storage.PackFileRecord> packFiles) {
        final Set<String> wanted = wanted(rules);
        final Map<String, Checker.Install> before = this.byProject;
        final Map<String, Checker.Install> next = new HashMap<>();
        final List<String> problems = new ArrayList<>();
        final List<CompletableFuture<Void>> lookups = new ArrayList<>();
        for (final String project : wanted) {
            final de.drhadrian.oModControl.storage.PackFileRecord inPack = packFiles.get(project);
            if (inPack != null) {
                synchronized (next) {
                    next.put(project, new Checker.Install(project, inPack.name(), inPack.version(), inPack.url(), inPack.sha512(), inPack.fileName()));
                }
                continue;
            }
            final ProjectRecord known = projectType.apply(project);
            final boolean pack = known != null && !known.type().isEmpty() && !"mod".equals(known.type());
            final RuleRecord rule = rules.project(project);
            final String name = known != null && !known.title().isBlank() ? known.title() : rule == null ? project : rule.name();
            lookups.add(this.client.projectVersions(project, pack ? null : loader, gameVersion).handle((versions, error) -> {
                synchronized (next) {
                    if (error != null) {
                        problems.add(name + ": " + ModrinthException.reason(error));
                        final Checker.Install old = before.get(project);
                        if (old != null) {
                            next.put(project, old);
                        }
                        return null;
                    }
                    final Checker.Install install = pick(project, name, versions);
                    if (install == null) {
                        problems.add(name + ": no version for " + (pack ? "" : loader + " ") + gameVersion + " on Modrinth");
                    } else {
                        next.put(project, install);
                    }
                }
                return null;
            }));
        }
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)).handle((ignored, error) -> {
            synchronized (next) {
                this.byProject = Map.copyOf(next);
                final String problem = String.join("; ", problems);
                if (!problem.isEmpty() && !problem.equals(this.lastProblem)) {
                    this.logger.warn("Some downloads couldn't be found on Modrinth: " + problem);
                }
                this.lastProblem = problem;
            }
            return null;
        });
    }

    /** The newest release (else beta, else alpha) that has a file; null when there is none. */
    static Checker.@Nullable Install pick(final String project, final String name, final List<ModrinthClient.Version> newestFirst) {
        for (final String type : List.of("release", "beta", "alpha")) {
            for (final ModrinthClient.Version version : newestFirst) {
                final ModrinthClient.VersionFile file = version.primaryFile();
                if (type.equals(version.versionType()) && file != null && !file.url().isEmpty() && file.sha512().matches("[0-9a-f]{128}")) {
                    return new Checker.Install(project, cut(name, 128), version.id(), cut(file.url(), 512), file.sha512(), cut(file.fileName(), 255));
                }
            }
        }
        return null;
    }

    private static String cut(final String text, final int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }
}
