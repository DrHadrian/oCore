package de.drhadrian.oModControl.pack;

import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.check.RuleService;
import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.log.LogLine;
import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.storage.PackFileRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/**
 * Imports a Modrinth modpack: every file Modrinth knows becomes part of the server's pack at
 * exactly that version, and its project gets a rule (required, or recommended for files the pack
 * marks optional). Server-only files, files that aren't on Modrinth and overrides are left out and
 * counted. The pack file is read off the game threads; the changes are made on the global thread.
 */
public final class PackImport {

    /** Import files must be in the import folder, under a plain name. */
    public static final String NAME_PATTERN = "[A-Za-z0-9._+-]{1,128}\\.mrpack";

    private final PackService packs;
    private final RuleService rules;
    private final ModrinthClient client;
    private final ActionLog log;
    private final Executor async;
    private final Executor global;

    public PackImport(final PackService packs, final RuleService rules, final ModrinthClient client, final ActionLog log,
                      final Executor async, final Executor global) {
        this.packs = packs;
        this.rules = rules;
        this.client = client;
        this.log = log;
        this.async = async;
        this.global = global;
    }

    /**
     * What an import did.
     *
     * @param required     projects now required
     * @param recommended  projects now recommended
     * @param notOnModrinth files Modrinth doesn't know (left out)
     * @param serverOnly   files the pack marks as not for clients (left out)
     * @param overrides    override files (not imported)
     * @param packGame     the Minecraft version the pack is for
     * @param packLoader   the Fabric Loader version the pack names, or ""
     */
    public record Result(int required, int recommended, int notOnModrinth, int serverOnly, int overrides, String packGame, String packLoader) {
        public int imported() {
            return this.required + this.recommended;
        }
    }

    /** Fails with this when the import can't change anything (the storage doesn't take writes). */
    public static final class Busy extends RuntimeException {
        public Busy() {
            super("the storage doesn't take changes right now");
        }
    }

    /** Imports {@code file}; completes on the global thread. Fails with a {@link Mrpack.PackException} for unusable files. */
    public CompletableFuture<Result> run(final Actor actor, final File file) {
        return CompletableFuture.supplyAsync(() -> {
            try (InputStream in = new FileInputStream(file)) {
                return Mrpack.read(in);
            } catch (final IOException e) {
                throw new CompletionException(new Mrpack.PackException("it can't be read: " + e.getMessage(), e));
            } catch (final Mrpack.PackException e) {
                throw new CompletionException(e);
            }
        }, this.async).thenCompose(read -> {
            final List<Mrpack.IndexFile> forClients = read.files().stream().filter(f -> !f.client().equals("unsupported")).toList();
            final int serverOnly = read.files().size() - forClients.size();
            return this.client.versionsFromHashes(forClients.stream().map(Mrpack.IndexFile::sha512).toList())
                .thenCompose(found -> this.names(found.values()).thenApply(info -> new Looked(read, forClients, serverOnly, found, info)));
        }).thenApplyAsync(looked -> this.apply(actor, file.getName(), looked), this.global);
    }

    private record Looked(Mrpack.Read read, List<Mrpack.IndexFile> forClients, int serverOnly, Map<String, ModrinthClient.Version> found,
                          Map<String, ProjectRecord> info) {
    }

    /** Project names and types for every project found. */
    private CompletableFuture<Map<String, ProjectRecord>> names(final java.util.Collection<ModrinthClient.Version> versions) {
        final Map<String, ProjectRecord> out = new HashMap<>();
        final List<CompletableFuture<Void>> lookups = new ArrayList<>();
        for (final String project : versions.stream().map(ModrinthClient.Version::project).distinct().toList()) {
            lookups.add(this.packs.projectInfo(project).thenAccept(info -> {
                synchronized (out) {
                    out.put(project, info);
                }
            }));
        }
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            synchronized (out) {
                return Map.copyOf(out);
            }
        });
    }

    /** On the global thread: the pack first (so the rules' sync keeps these exact versions), then the rules. */
    private Result apply(final Actor actor, final String fileName, final Looked looked) {
        if (this.rules.refusal() != null) {
            throw new Busy();
        }
        final Map<String, PackFileRecord> imported = new LinkedHashMap<>();
        int notOnModrinth = 0;
        for (final Mrpack.IndexFile file : looked.forClients()) {
            final ModrinthClient.Version version = looked.found().get(file.sha512());
            final ProjectRecord info = version == null ? null : looked.info().get(version.project());
            final PackFileRecord record = version == null || info == null ? null : of(info, version, file);
            if (record == null) {
                notOnModrinth++;
            } else {
                imported.put(record.project(), record);
            }
        }
        final Map<String, PackFileRecord> next = new LinkedHashMap<>(this.packs.files());
        next.putAll(imported);
        if (!imported.isEmpty() && this.packs.replace(actor, next, "PACK_IMPORTED", true) == null) {
            throw new Busy();
        }
        int required = 0;
        int recommended = 0;
        final List<RuleService.Wanted> wanted = new ArrayList<>();
        for (final PackFileRecord file : imported.values()) {
            final boolean isRequired = file.client().equals(PackFileRecord.REQUIRED);
            wanted.add(new RuleService.Wanted(RuleRecord.PROJECT + file.project(), file.name(), isRequired ? Decision.REQUIRED : Decision.RECOMMENDED));
            if (isRequired) {
                required++;
            } else {
                recommended++;
            }
        }
        this.rules.setAll(actor, wanted);
        final Result result = new Result(required, recommended, notOnModrinth, looked.serverOnly(), looked.read().overrides().size(),
            looked.read().header().minecraft(), looked.read().header().fabricLoader());
        this.log.log("PACK_IMPORT_FILE", actor, null, LogLine.details("file", LogLine.playerText(fileName), "required", Integer.toString(required),
            "recommended", Integer.toString(recommended), "not-on-modrinth", Integer.toString(notOnModrinth), "server-only",
            Integer.toString(result.serverOnly()), "overrides", Integer.toString(result.overrides())));
        return result;
    }

    /** The pack file for exactly the imported file (which may not be the version's primary file). */
    static @Nullable PackFileRecord of(final ProjectRecord info, final ModrinthClient.Version version, final Mrpack.IndexFile file) {
        final ModrinthClient.VersionFile match = version.files().stream().filter(f -> f.sha512().equals(file.sha512())).findFirst().orElse(null);
        if (match == null || match.url().isEmpty() || !match.sha1().matches("[0-9a-f]{40}") || match.size() <= 0
            || !Mrpack.safePath(match.fileName()) || match.fileName().contains("/") || match.fileName().contains("\\")) {
            return null;
        }
        final String client = file.client().equals("optional") ? PackFileRecord.OPTIONAL : PackFileRecord.REQUIRED;
        return new PackFileRecord(info.id(), info.title().isBlank() ? info.slug() : info.title(), PackFileRecord.folderOf(info.type()), version.id(),
            version.versionNumber(), match.fileName(), match.url(), match.sha1(), match.sha512(), match.size(), client, false, version.published());
    }
}
