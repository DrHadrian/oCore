package de.drhadrian.oModControl.pack;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.check.RuleSet;
import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.log.LogLine;
import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.PackFileRecord;
import de.drhadrian.oModControl.storage.PackSnapshotRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.StateRecord;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The server's modpack: every required and recommended Modrinth project at one exact version, plus
 * the oModControl client mod when {@code pack.companion-project} is set. Owned by the global
 * thread; read from any thread (the snapshot map is immutable and replaced as a whole).
 *
 * <p>{@link #sync()} keeps the pack in step with the rules: a project that becomes required or
 * recommended is added at its newest fitting version, one that isn't any more is removed. Every
 * change of the contents raises the pack version (1.0.0, 1.0.1, ...) and keeps the contents before
 * it as a snapshot for {@code /mods rollback} (the newest {@value #SNAPSHOTS}).
 */
public final class PackService {

    public static final String VERSION_STATE = "pack.version";
    public static final String FIRST_VERSION = "1.0.0";
    static final int SNAPSHOTS = 10;
    private static final Gson GSON = new Gson();

    private final StorageManager storage;
    private final CheckService checks;
    private final ModrinthClient client;
    private final ActionLog log;
    private final Executor global;
    private final LongSupplier clock;
    private final Logger logger;
    private volatile Map<String, PackFileRecord> files = Map.of();
    private volatile String version = "";
    private volatile PackSettings settings;
    private volatile String lastProblem = "";
    /** The companion project's id once its URL name was looked up. */
    private volatile @Nullable String companionId;
    /** Global thread: a sync is running; another one was asked for meanwhile. */
    private boolean syncing;
    private boolean syncAgain;

    public PackService(final StorageManager storage, final CheckService checks, final ModrinthClient client, final ActionLog log,
                       final PackSettings settings, final Executor global, final LongSupplier clock, final Logger logger) {
        this.storage = storage;
        this.checks = checks;
        this.client = client;
        this.log = log;
        this.settings = settings;
        this.global = global;
        this.clock = clock;
        this.logger = logger;
    }

    /** The storage the pack is kept in. */
    public StorageManager storage() {
        return this.storage;
    }

    public Map<String, PackFileRecord> files() {
        return this.files;
    }

    /** The pack version, or "" while the pack never had contents. */
    public String version() {
        return this.version;
    }

    public PackSettings settings() {
        return this.settings;
    }

    public void settings(final PackSettings newSettings) {
        if (!newSettings.companionProject().equals(this.settings.companionProject())) {
            this.companionId = null;
        }
        this.settings = newSettings;
    }

    /** Why the last sync couldn't add everything, or "". */
    public String lastProblem() {
        return this.lastProblem;
    }

    /** What {@link #load()} reads from the storage. */
    public record Stored(List<PackFileRecord> files, String version) {
    }

    /** Reads the pack from the storage (blocking: on enable; after a reload {@link #read()} and {@link #apply} instead). */
    public void load() {
        if (this.storage.locked()) {
            this.apply(null, null);
            return;
        }
        Stored stored = null;
        Exception failure = null;
        try {
            final CompletableFuture<List<PackFileRecord>> files = this.storage.table(RecordType.PACK).all();
            final CompletableFuture<String> version = this.versionRead();
            stored = new Stored(files.get(30, TimeUnit.SECONDS), version.get(30, TimeUnit.SECONDS));
        } catch (final Exception e) {
            failure = e;
        }
        this.apply(stored, failure);
    }

    private CompletableFuture<String> versionRead() {
        return this.storage.table(RecordType.STATE).find(VERSION_STATE).thenApply(state -> state.map(StateRecord::value).orElse(""));
    }

    /** Queues the reads of {@link #load()} without waiting. Only while the storage isn't locked. */
    public CompletableFuture<Stored> read() {
        final CompletableFuture<List<PackFileRecord>> files = this.storage.table(RecordType.PACK).all();
        final CompletableFuture<String> version = this.versionRead();
        return files.thenCombine(version, Stored::new);
    }

    /** Takes over what {@link #read()} returned (global thread); nothing ({@code stored} and {@code error} null): the storage is locked. */
    public void apply(final @Nullable Stored stored, final @Nullable Throwable error) {
        if (stored == null) {
            if (error != null) {
                this.logger.error("Could not read the modpack from the storage: " + StorageException.reason(error), error);
            }
            this.files = Map.of();
            this.version = "";
            return;
        }
        final Map<String, PackFileRecord> map = new TreeMap<>();
        stored.files().forEach(f -> map.put(f.project(), f));
        this.files = Map.copyOf(map);
        this.version = stored.version();
    }

    // ================================================================== versions

    /** The next pack version: 1.0.0 for the first contents, then the last number goes up. */
    static String next(final String current) {
        if (current.isEmpty()) {
            return FIRST_VERSION;
        }
        final String[] parts = current.split("\\.");
        try {
            final int last = Integer.parseInt(parts[parts.length - 1]);
            parts[parts.length - 1] = Integer.toString(last + 1);
            return String.join(".", parts);
        } catch (final NumberFormatException e) {
            return current + ".1";
        }
    }

    // ================================================================== changes

    /** What a change did, for messages and the log. */
    public record Change(String from, String to, List<String> added, List<String> removed, List<String> updated) {
        public boolean empty() {
            return this.added.isEmpty() && this.removed.isEmpty() && this.updated.isEmpty();
        }
    }

    /**
     * Replaces the contents (global thread). Does nothing when they don't differ in anything a
     * player would download. Otherwise keeps the old contents as a snapshot (unless
     * {@code snapshot} is false: a rollback), raises the version, saves, logs and refreshes the
     * downloads players are offered.
     *
     * @return what changed, or null when the storage doesn't take writes
     */
    public @Nullable Change replace(final Actor actor, final Map<String, PackFileRecord> next, final String action, final boolean snapshot) {
        if (!this.storage.writable()) {
            return null;
        }
        final Map<String, PackFileRecord> before = this.files;
        final List<String> added = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        final List<String> updated = new ArrayList<>();
        for (final PackFileRecord file : next.values()) {
            final PackFileRecord old = before.get(file.project());
            if (old == null) {
                added.add(file.name() + " " + file.versionNumber());
            } else if (!old.version().equals(file.version()) || !old.client().equals(file.client())) {
                updated.add(file.name() + " " + old.versionNumber() + " -> " + file.versionNumber());
            }
        }
        for (final PackFileRecord old : before.values()) {
            if (!next.containsKey(old.project())) {
                removed.add(old.name());
            }
        }
        final String from = this.version;
        if (added.isEmpty() && removed.isEmpty() && updated.isEmpty()) {
            // Only pins or names changed: saved, no new version.
            this.files = Map.copyOf(next);
            this.storage.table(RecordType.PACK).putAll(List.copyOf(next.values())).exceptionally(this::failed);
            return new Change(from, from, List.of(), List.of(), List.of());
        }
        final String to = next(from);
        if (snapshot && !from.isEmpty()) {
            this.storage.table(RecordType.PACK_SNAPSHOTS).put(new PackSnapshotRecord(from, this.clock.getAsLong(), encode(before.values())))
                .exceptionally(this::failed);
            this.pruneSnapshots();
        }
        this.files = Map.copyOf(next);
        this.version = to;
        for (final PackFileRecord old : before.values()) {
            if (!next.containsKey(old.project())) {
                this.storage.table(RecordType.PACK).remove(old.project()).exceptionally(e -> {
                    this.failed(e);
                    return 0;
                });
            }
        }
        this.storage.table(RecordType.PACK).putAll(List.copyOf(next.values())).exceptionally(this::failed);
        this.storage.table(RecordType.STATE).put(new StateRecord(VERSION_STATE, to)).exceptionally(this::failed);
        final Change change = new Change(from, to, List.copyOf(added), List.copyOf(removed), List.copyOf(updated));
        this.log.log(action, actor, null, LogLine.details("from", from.isEmpty() ? "none" : from, "to", to,
            "added", added.isEmpty() ? null : String.join(", ", added), "removed", removed.isEmpty() ? null : String.join(", ", removed),
            "updated", updated.isEmpty() ? null : String.join(", ", updated)));
        this.checks.refreshInstalls();
        return change;
    }

    private @Nullable Void failed(final Throwable error) {
        this.logger.error("Could not save the modpack (" + StorageException.reason(error) + "); reading it back from the storage.");
        this.global.execute(this::load);
        return null;
    }

    private void pruneSnapshots() {
        this.storage.table(RecordType.PACK_SNAPSHOTS).newest("created", SNAPSHOTS, 1_000).thenAccept(old -> {
            for (final PackSnapshotRecord snapshot : old) {
                this.storage.table(RecordType.PACK_SNAPSHOTS).remove(snapshot.packVersion());
            }
        }).exceptionally(e -> {
            this.logger.warn("Could not delete old pack snapshots: " + StorageException.reason(e));
            return null;
        });
    }

    /** Pins or unpins a file (no new pack version). Returns the changed file, or null when it isn't in the pack or no writes are possible. */
    public @Nullable PackFileRecord pin(final Actor actor, final String project, final boolean pinned) {
        final PackFileRecord file = this.files.get(project);
        if (file == null || !this.storage.writable()) {
            return null;
        }
        final Map<String, PackFileRecord> next = new LinkedHashMap<>(this.files);
        next.put(project, file.withPinned(pinned));
        this.replace(actor, next, pinned ? "PACK_PINNED" : "PACK_UNPINNED", false);
        this.log.log(pinned ? "PACK_PINNED" : "PACK_UNPINNED", actor, null, LogLine.details("project", project, "name", file.name(), "version",
            file.versionNumber()));
        return next.get(project);
    }

    // ================================================================== snapshots

    static String encode(final java.util.Collection<PackFileRecord> contents) {
        return GSON.toJson(contents.stream().sorted(Comparator.comparing(PackFileRecord::project)).toArray(PackFileRecord[]::new));
    }

    static Map<String, PackFileRecord> decode(final String json) {
        final PackFileRecord[] array;
        try {
            array = GSON.fromJson(json, PackFileRecord[].class);
        } catch (final JsonParseException | IllegalArgumentException e) {
            throw new IllegalArgumentException("unreadable pack snapshot: " + e.getMessage(), e);
        }
        final Map<String, PackFileRecord> out = new TreeMap<>();
        if (array != null) {
            Arrays.stream(array).forEach(f -> out.put(f.project(), f));
        }
        return out;
    }

    /** The newest snapshot (the contents before the last change), if any. */
    public CompletableFuture<Optional<PackSnapshotRecord>> lastSnapshot() {
        if (this.storage.locked()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return this.storage.table(RecordType.PACK_SNAPSHOTS).newest("created", 0, 1).thenApply(list -> list.stream().findFirst());
    }

    /**
     * Goes back to a snapshot's contents (global thread): a new pack version with the old contents,
     * so launchers see an update. The snapshot is used up.
     */
    public @Nullable Change rollback(final Actor actor, final PackSnapshotRecord snapshot) {
        final Change change = this.replace(actor, decode(snapshot.files()), "PACK_ROLLED_BACK", false);
        if (change != null) {
            this.storage.table(RecordType.PACK_SNAPSHOTS).remove(snapshot.packVersion()).exceptionally(e -> {
                this.failed(e);
                return 0;
            });
        }
        return change;
    }

    // ================================================================== sync with the rules

    /** Which projects belong in the pack, and how: required and recommended rules, the client mod. */
    Map<String, String> wanted(final RuleSet rules) {
        final Map<String, String> out = new TreeMap<>();
        for (final RuleRecord rule : rules.rules().values()) {
            if (!rule.subject().startsWith(RuleRecord.PROJECT)) {
                continue;
            }
            final Decision decision = RuleSet.decision(rule);
            if (decision == Decision.REQUIRED) {
                out.put(rule.target(), PackFileRecord.REQUIRED);
            } else if (decision == Decision.RECOMMENDED) {
                out.put(rule.target(), PackFileRecord.OPTIONAL);
            }
        }
        final String companion = this.companionId;
        if (companion != null) {
            out.put(companion, PackFileRecord.REQUIRED);
        }
        return out;
    }

    /**
     * Brings the pack in step with the rules (global thread): adds missing projects at their newest
     * fitting version (asking Modrinth off the game threads), removes ones no longer wanted, and
     * follows changes between required and recommended. A sync asked for while one runs runs right
     * after it. Completes on the global thread with the change (null when nothing could be saved).
     */
    public CompletableFuture<@Nullable Change> sync() {
        if (this.syncing) {
            this.syncAgain = true;
            return CompletableFuture.completedFuture(null);
        }
        if (!this.storage.writable()) {
            return CompletableFuture.completedFuture(null);
        }
        this.syncing = true;
        final CompletableFuture<@Nullable Change> done = new CompletableFuture<>();
        this.resolveCompanion().thenCompose(ignored -> {
            final Map<String, String> wanted = this.wanted(this.checks.rules());
            final List<String> missing = wanted.keySet().stream().filter(p -> !this.files.containsKey(p)).toList();
            return this.fetch(missing).thenApply(found -> Map.entry(wanted, found));
        }).whenCompleteAsync((result, error) -> {
            Change change = null;
            try {
                if (error != null) {
                    this.logger.error("Could not bring the modpack in step with the rules", error);
                } else {
                    change = this.applySync(result.getValue());
                }
            } finally {
                this.syncing = false;
                done.complete(change);
                if (this.syncAgain) {
                    this.syncAgain = false;
                    this.sync();
                }
            }
        }, this.global);
        return done;
    }

    /** Applies a sync with the files found for missing projects; the wanted projects are read again (rules may have changed meanwhile). */
    private @Nullable Change applySync(final Map<String, PackFileRecord> found) {
        final Map<String, String> wanted = this.wanted(this.checks.rules());
        final Map<String, PackFileRecord> next = new TreeMap<>();
        for (final Map.Entry<String, String> e : wanted.entrySet()) {
            final PackFileRecord current = this.files.get(e.getKey());
            final PackFileRecord file = current != null ? current : found.get(e.getKey());
            if (file != null) {
                next.put(e.getKey(), file.client().equals(e.getValue()) ? file : file.withClient(e.getValue()));
            }
        }
        if (next.equals(this.files)) {
            return new Change(this.version, this.version, List.of(), List.of(), List.of());
        }
        return this.replace(Actor.PLUGIN, next, "PACK_SYNCED", true);
    }

    private CompletableFuture<Void> resolveCompanion() {
        final String wanted = this.settings.companionProject();
        if (wanted.isEmpty() || this.companionId != null) {
            if (wanted.isEmpty()) {
                this.companionId = null;
            }
            return CompletableFuture.completedFuture(null);
        }
        return this.client.project(wanted).handle((found, error) -> {
            if (error != null) {
                this.lastProblem = "the client mod project " + wanted + ": " + ModrinthException.reason(error);
            } else if (found.isEmpty()) {
                this.lastProblem = "Modrinth has no project " + wanted + " (pack.companion-project)";
            } else {
                this.companionId = found.get().id();
                this.checks.files().rememberProject(new ProjectRecord(found.get().id(), found.get().slug(), found.get().title(), found.get().type(),
                    this.clock.getAsLong()));
            }
            return null;
        });
    }

    /** The newest fitting file of each project; projects without one are missing from the result (and reported). */
    public CompletableFuture<Map<String, PackFileRecord>> fetch(final List<String> projects) {
        final String game = this.checks.settings().gameVersion();
        final String loader = this.checks.settings().loader();
        final Map<String, PackFileRecord> out = new HashMap<>();
        final List<String> problems = new ArrayList<>();
        final List<CompletableFuture<Void>> lookups = new ArrayList<>();
        for (final String project : projects) {
            lookups.add(this.projectInfo(project).thenCompose(info -> this.client.projectVersions(project, isMod(info) ? loader : null, game)
                .thenApply(versions -> {
                    final PackFileRecord file = pick(info, versions, PackFileRecord.REQUIRED);
                    synchronized (out) {
                        if (file == null) {
                            problems.add(info.title() + ": no version for " + game + " on Modrinth");
                        } else {
                            out.put(project, file);
                        }
                    }
                    return (Void) null;
                })).exceptionally(error -> {
                    synchronized (out) {
                        problems.add(project + ": " + ModrinthException.reason(error));
                    }
                    return null;
                }));
        }
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            synchronized (out) {
                final String problem = String.join("; ", problems);
                if (!problem.isEmpty() && !problem.equals(this.lastProblem)) {
                    this.logger.warn("Some modpack files couldn't be found on Modrinth: " + problem);
                }
                this.lastProblem = problem;
                return Map.copyOf(out);
            }
        });
    }

    static boolean isMod(final ProjectRecord info) {
        return info.type().isEmpty() || "mod".equals(info.type());
    }

    /** What is known about a project, asking Modrinth when it isn't known yet. */
    public CompletableFuture<ProjectRecord> projectInfo(final String project) {
        final ProjectRecord known = this.checks.files().project(project);
        if (known != null && !known.type().isEmpty()) {
            return CompletableFuture.completedFuture(known);
        }
        return this.client.project(project).thenApply(found -> {
            if (found.isEmpty()) {
                return new ProjectRecord(project, project, project, "", this.clock.getAsLong());
            }
            final ProjectRecord record = new ProjectRecord(found.get().id(), found.get().slug(), found.get().title(), found.get().type(),
                this.clock.getAsLong());
            this.checks.files().rememberProject(record);
            return record;
        });
    }

    /** The newest release (else beta, else alpha) with both hashes, as a pack file; null when there is none. */
    static @Nullable PackFileRecord pick(final ProjectRecord info, final List<ModrinthClient.Version> newestFirst, final String client) {
        for (final String type : List.of("release", "beta", "alpha")) {
            for (final ModrinthClient.Version v : newestFirst) {
                final PackFileRecord file = type.equals(v.versionType()) ? of(info, v, client) : null;
                if (file != null) {
                    return file;
                }
            }
        }
        return null;
    }

    /** A version as a pack file; null when its primary file lacks something a pack needs. */
    public static @Nullable PackFileRecord of(final ProjectRecord info, final ModrinthClient.Version v, final String client) {
        final ModrinthClient.VersionFile f = v.primaryFile();
        if (f == null || f.url().isEmpty() || !f.sha512().matches("[0-9a-f]{128}") || !f.sha1().matches("[0-9a-f]{40}") || f.size() <= 0
            || !Mrpack.safePath(f.fileName()) || f.fileName().contains("/") || f.fileName().contains("\\")) {
            return null;
        }
        return new PackFileRecord(info.id(), info.title().isBlank() ? info.slug() : info.title(), PackFileRecord.folderOf(info.type()), v.id(),
            v.versionNumber(), f.fileName(), f.url(), f.sha1(), f.sha512(), f.size(), client, false, v.published());
    }
}
