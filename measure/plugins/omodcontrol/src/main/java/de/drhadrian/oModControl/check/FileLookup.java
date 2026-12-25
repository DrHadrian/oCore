package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * What Modrinth says about each file, by SHA-512: kept in memory (read from any thread: logins are
 * checked on async threads), asked once per file, and saved through {@link Sink}.
 *
 * <p>A file Modrinth didn't know is asked again after {@link #RECHECK_MILLIS}, in the background
 * (it may have been uploaded since); its old answer counts until then.
 */
public final class FileLookup {

    /** How long "not on Modrinth" is trusted before the file is asked about again. */
    public static final long RECHECK_MILLIS = 7L * 24 * 60 * 60 * 1000;

    /** Where new answers are saved (the storage, off the game threads). */
    public interface Sink {
        void files(List<FileRecord> records);

        void projects(List<ProjectRecord> records);
    }

    private final ModrinthClient client;
    private final Sink sink;
    private final LongSupplier clock;
    private final Logger logger;
    private final Map<String, FileRecord> files = new ConcurrentHashMap<>();
    private final Map<String, ProjectRecord> projects = new ConcurrentHashMap<>();
    /** {@code modId@version} of files Modrinth knows, to their project (finds modified copies). */
    private final Map<String, String> modrinthVersions = new ConcurrentHashMap<>();
    /** Hashes being asked right now, so two logins with the same file don't ask twice. */
    private final Map<String, CompletableFuture<Void>> asking = new ConcurrentHashMap<>();
    private volatile long lastFailure;
    private volatile String lastFailureReason = "";

    public FileLookup(final ModrinthClient client, final Sink sink, final LongSupplier clock, final Logger logger) {
        this.client = client;
        this.sink = sink;
        this.clock = clock;
        this.logger = logger;
    }

    /** Replaces what is known with what the storage has (on enable and after the storage changed). */
    public void load(final Collection<FileRecord> storedFiles, final Collection<ProjectRecord> storedProjects) {
        this.files.clear();
        this.projects.clear();
        this.modrinthVersions.clear();
        storedFiles.forEach(this::remember);
        storedProjects.forEach(p -> this.projects.put(p.id(), p));
    }

    private void remember(final FileRecord file) {
        this.files.put(file.sha512(), file);
        if (file.onModrinth() && file.project() != null && !file.modId().isEmpty()) {
            this.modrinthVersions.put(file.modId() + "@" + file.modVersion(), file.project());
        }
    }

    public @Nullable FileRecord file(final String sha512) {
        return this.files.get(sha512);
    }

    public Map<String, String> modrinthVersions() {
        return Map.copyOf(this.modrinthVersions);
    }

    /** Project titles by id. */
    public Map<String, String> names() {
        return this.projects.values().stream().collect(Collectors.toMap(ProjectRecord::id, ProjectRecord::title, (a, b) -> a));
    }

    public @Nullable ProjectRecord project(final String id) {
        return this.projects.get(id);
    }

    public int knownFiles() {
        return this.files.size();
    }

    /** When the last lookup failed (epoch ms, 0 = never) and why. */
    public long lastFailure() {
        return this.lastFailure;
    }

    public String lastFailureReason() {
        return this.lastFailureReason;
    }

    /**
     * What is known about the entries' files, asking Modrinth about files it hasn't been asked about
     * yet. Completes with every hash that is known afterwards; hashes Modrinth couldn't be asked about
     * are missing (the checker lets them in for now). Never fails.
     */
    public CompletableFuture<Map<String, FileRecord>> resolve(final List<Entry> entries) {
        final long now = this.clock.getAsLong();
        final Map<String, Entry> firstByHash = new LinkedHashMap<>();
        for (final Entry entry : entries) {
            if (entry.sha512() != null) {
                firstByHash.putIfAbsent(entry.sha512(), entry);
            }
        }
        final Map<String, Entry> unknown = new LinkedHashMap<>();
        final Map<String, Entry> stale = new LinkedHashMap<>();
        for (final Map.Entry<String, Entry> e : firstByHash.entrySet()) {
            final FileRecord known = this.files.get(e.getKey());
            if (known == null) {
                unknown.put(e.getKey(), e.getValue());
            } else if (!known.onModrinth() && now - known.checked() > RECHECK_MILLIS) {
                stale.put(e.getKey(), e.getValue());
            }
        }
        if (!stale.isEmpty()) {
            this.ask(stale, now); // in the background: the old answer counts meanwhile
        }
        final CompletableFuture<Void> lookup = unknown.isEmpty() ? CompletableFuture.completedFuture(null) : this.ask(unknown, now);
        return lookup.handle((ignored, error) -> this.knownOf(firstByHash.keySet()));
    }

    private Map<String, FileRecord> knownOf(final Set<String> hashes) {
        final Map<String, FileRecord> out = new HashMap<>();
        for (final String hash : hashes) {
            final FileRecord file = this.files.get(hash);
            if (file != null) {
                out.put(hash, file);
            }
        }
        return out;
    }

    /** Asks Modrinth about these files (those not already being asked about), remembers and saves the answers. */
    private CompletableFuture<Void> ask(final Map<String, Entry> byHash, final long now) {
        final Map<String, Entry> toAsk = new LinkedHashMap<>();
        final List<CompletableFuture<Void>> waiting = new java.util.ArrayList<>();
        final CompletableFuture<Void> mine = new CompletableFuture<>();
        for (final Map.Entry<String, Entry> e : byHash.entrySet()) {
            final CompletableFuture<Void> running = this.asking.putIfAbsent(e.getKey(), mine);
            if (running == null) {
                toAsk.put(e.getKey(), e.getValue());
            } else {
                waiting.add(running);
            }
        }
        if (toAsk.isEmpty()) {
            mine.complete(null);
        } else {
            this.client.versionsFromHashes(toAsk.keySet()).whenComplete((found, error) -> {
                try {
                    if (error != null) {
                        this.failed(ModrinthException.reason(error));
                    } else {
                        this.answered(toAsk, found, now);
                    }
                } catch (final RuntimeException e) {
                    this.logger.error("Could not use Modrinth's answer about " + toAsk.size() + " files", e);
                } finally {
                    toAsk.keySet().forEach(hash -> this.asking.remove(hash, mine));
                    mine.complete(null);
                }
            });
        }
        waiting.add(mine);
        return CompletableFuture.allOf(waiting.toArray(CompletableFuture[]::new));
    }

    private void failed(final String reason) {
        final long now = this.clock.getAsLong();
        // One warning per minute at most: during an outage every login would log it.
        if (now - this.lastFailure > 60_000) {
            this.logger.warn("Could not ask Modrinth about files (" + reason + "). Players with those files are let in and checked"
                + " again on their next login.");
        }
        this.lastFailure = now;
        this.lastFailureReason = reason;
    }

    private void answered(final Map<String, Entry> asked, final Map<String, ModrinthClient.Version> found, final long now) {
        final List<FileRecord> records = new java.util.ArrayList<>();
        final Set<String> newProjects = new java.util.HashSet<>();
        for (final Map.Entry<String, Entry> e : asked.entrySet()) {
            final Entry entry = e.getValue();
            final boolean mod = entry.kind() == Entry.Kind.MOD;
            final ModrinthClient.Version version = found.get(e.getKey());
            final FileRecord record;
            if (version != null && !version.project().isEmpty() && !version.id().isEmpty()) {
                record = new FileRecord(e.getKey(), true, version.project(), version.id(), version.versionNumber(), version.versionType(),
                    version.published(), mod ? entry.id() : "", mod ? entry.version() : "", entry.fileName(), now);
                if (!this.projects.containsKey(version.project())) {
                    newProjects.add(version.project());
                }
            } else {
                record = new FileRecord(e.getKey(), false, null, null, "", "", 0, mod ? entry.id() : "", mod ? entry.version() : "",
                    entry.fileName(), now);
            }
            this.remember(record);
            records.add(record);
        }
        this.lastFailure = 0;
        this.sink.files(records);
        if (!newProjects.isEmpty()) {
            this.fetchProjects(newProjects);
        }
    }

    /** Fetches project names (for messages); in the background, failures only mean ids are shown instead. */
    public CompletableFuture<Void> fetchProjects(final Collection<String> ids) {
        return this.client.projects(ids).handle((found, error) -> {
            if (error != null) {
                this.failed(ModrinthException.reason(error));
                return null;
            }
            final long now = this.clock.getAsLong();
            final List<ProjectRecord> records = found.values().stream()
                .map(p -> new ProjectRecord(p.id(), p.slug(), p.title(), p.type(), now)).toList();
            records.forEach(p -> this.projects.put(p.id(), p));
            if (!records.isEmpty()) {
                this.sink.projects(records);
            }
            return null;
        });
    }

    /** Remembers a project looked up some other way (e.g. by a staff command). */
    public void rememberProject(final ProjectRecord project) {
        this.projects.put(project.id(), project);
        this.sink.projects(List.of(project));
    }
}
