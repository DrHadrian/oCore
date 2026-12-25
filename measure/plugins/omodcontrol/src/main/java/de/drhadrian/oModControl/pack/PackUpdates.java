package de.drhadrian.oModControl.pack;

import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.RuleService;
import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.log.LogLine;
import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.PackFileRecord;
import de.drhadrian.oModControl.storage.PackSnapshotRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.StateRecord;
import de.drhadrian.oModControl.storage.StorageException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Keeping the modpack up to date: which files have newer versions, updating them (with how strict
 * the update is for players), going back, moving to another Minecraft version, and uploading new
 * pack versions to Modrinth. Everything that changes state runs on the global thread; Modrinth is
 * asked off it.
 *
 * <p>Minimum versions make players update. When the pack is uploaded to Modrinth they are only set
 * once the upload worked, so players are never asked for a version their launcher can't get yet.
 */
public final class PackUpdates {

    static final long DAY = 86_400_000L;
    public static final int MAX_GRACE_DAYS = 90;
    /** The pack version last uploaded to Modrinth. */
    public static final String PUBLISHED_STATE = "pack.published";

    /** How strict an update is for players. */
    public enum Strictness {
        /** Only the pack and the offered downloads change; older versions stay allowed. */
        OPTIONAL,
        /** Older versions are let in for some days, with a reminder, then refused. */
        GRACE,
        /** Older versions are refused from now on. */
        NOW;

        public String configName() {
            return this.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * A pack file and the newest version of it Modrinth has for a Minecraft version.
     *
     * @param newest  null when there is none (or the lookup failed: then {@code problem} says why)
     * @param problem why the lookup failed, or null
     */
    public record Found(PackFileRecord current, @Nullable PackFileRecord newest, @Nullable String problem) {
        /** A newer version exists. */
        public boolean outdated() {
            return this.newest != null && !this.newest.version().equals(this.current.version()) && this.newest.published() > this.current.published();
        }
    }

    /**
     * What an update did.
     *
     * @param minimums  how many projects get a minimum version
     * @param published completes with the uploaded version's number when the pack is uploaded, with
     *                  null when uploading isn't set up; fails when the upload failed
     */
    public record Applied(PackService.Change change, int minimums, CompletableFuture<@Nullable String> published) {
    }

    /** Builds the pack file. */
    @FunctionalInterface
    public interface Builder {
        PackCommands.Built build() throws Mrpack.PackException;
    }

    private final PackService packs;
    private final RuleService rules;
    private final CheckService checks;
    private final ModrinthClient client;
    private final ActionLog log;
    private final Builder builder;
    private final Executor global;
    private final LongSupplier clock;
    private final Logger logger;
    /** Writes check.game-version and reloads; completes on the global thread. */
    private final Function<String, CompletableFuture<Void>> setGame;
    /** Global thread: an upload is running. */
    private boolean publishing;

    public PackUpdates(final PackService packs, final RuleService rules, final CheckService checks, final ModrinthClient client, final ActionLog log,
                       final Builder builder, final Function<String, CompletableFuture<Void>> setGame, final Executor global,
                       final LongSupplier clock, final Logger logger) {
        this.packs = packs;
        this.rules = rules;
        this.checks = checks;
        this.client = client;
        this.log = log;
        this.builder = builder;
        this.setGame = setGame;
        this.global = global;
        this.clock = clock;
        this.logger = logger;
    }

    // ================================================================== looking

    /** The newest version of every pack file for {@code game}, sorted by name; completes on the global thread. */
    public CompletableFuture<List<Found>> look(final String game) {
        final String loader = this.checks.settings().loader();
        final List<CompletableFuture<Found>> lookups = new ArrayList<>();
        for (final PackFileRecord file : this.packs.files().values()) {
            lookups.add(this.packs.projectInfo(file.project())
                .thenCompose(info -> this.client.projectVersions(file.project(), PackService.isMod(info) ? loader : null, game)
                    .thenApply(versions -> new Found(file, PackService.pick(info, versions, file.client()), null)))
                .exceptionally(error -> new Found(file, null, ModrinthException.reason(error))));
        }
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)).thenApplyAsync(ignored -> lookups.stream()
            .map(CompletableFuture::join)
            .sorted(Comparator.comparing((Found f) -> f.current().name().toLowerCase(java.util.Locale.ROOT)))
            .toList(), this.global);
    }

    // ================================================================== updating

    /**
     * Updates the chosen files to their newest version (global thread). Files that changed since
     * they were looked up are left alone. Returns null when nothing can be saved right now.
     */
    public @Nullable Applied update(final Actor actor, final List<Found> chosen, final Strictness strictness, final int graceDays) {
        if (this.rules.refusal() != null) {
            return null;
        }
        final Map<String, PackFileRecord> next = new LinkedHashMap<>(this.packs.files());
        final List<PackFileRecord> updated = new ArrayList<>();
        for (final Found found : chosen) {
            final PackFileRecord now = next.get(found.current().project());
            if (found.newest() == null || now == null || !now.version().equals(found.current().version()) || !found.outdated()) {
                continue;
            }
            final PackFileRecord newer = found.newest().withPinned(now.pinned()).withClient(now.client());
            next.put(now.project(), newer);
            updated.add(newer);
        }
        if (updated.isEmpty()) {
            final String version = this.packs.version();
            return new Applied(new PackService.Change(version, version, List.of(), List.of(), List.of()), 0, CompletableFuture.completedFuture(null));
        }
        final PackService.Change change = this.packs.replace(actor, next, "PACK_UPDATED", true);
        if (change == null) {
            return null;
        }
        final List<PackFileRecord> minimums = strictness == Strictness.OPTIONAL ? List.of()
            : updated.stream().filter(f -> this.checks.rules().project(f.project()) != null).toList();
        final long graceUntil = strictness == Strictness.GRACE ? this.clock.getAsLong() + Math.clamp(graceDays, 1, MAX_GRACE_DAYS) * DAY : 0;
        this.log.log("UPDATE_STRICTNESS", actor, null, LogLine.details("pack-version", change.to(), "strictness", strictness.configName(),
            "grace-until", graceUntil == 0 ? null : Instant.ofEpochMilli(graceUntil).toString(), "minimums", Integer.toString(minimums.size())));
        final CompletableFuture<@Nullable String> published;
        if (this.packs.settings().canPublish()) {
            published = this.publish(actor, change);
            published.thenAcceptAsync(ignored -> this.minimums(actor, minimums, graceUntil), this.global);
        } else {
            this.minimums(actor, minimums, graceUntil);
            published = CompletableFuture.completedFuture(null);
        }
        return new Applied(change, minimums.size(), published);
    }

    /** Sets the minimum versions (global thread), only for files that are still at that version. */
    private void minimums(final Actor actor, final List<PackFileRecord> files, final long graceUntil) {
        try {
            this.setMinimums(actor, files, graceUntil);
        } catch (final RuntimeException e) {
            this.logger.error("Could not set the minimum versions after a pack update", e);
        }
    }

    private void setMinimums(final Actor actor, final List<PackFileRecord> files, final long graceUntil) {
        for (final PackFileRecord file : files) {
            final PackFileRecord now = this.packs.files().get(file.project());
            if (now == null || !now.version().equals(file.version()) || this.checks.rules().project(file.project()) == null) {
                continue;
            }
            this.rules.minVersion(actor, RuleRecord.PROJECT + file.project(), file.version(), file.versionNumber(), file.published(), graceUntil);
        }
    }

    /** Clears minimum versions newer than the pack's file (after going back), so players with the pack's version aren't refused. */
    private int relaxMinimums(final Actor actor) {
        int cleared = 0;
        for (final PackFileRecord file : this.packs.files().values()) {
            final RuleRecord rule = this.checks.rules().project(file.project());
            if (rule != null && rule.minPublished() > 0 && file.published() > 0 && rule.minPublished() > file.published()) {
                this.rules.minVersion(actor, rule.subject(), null, "", 0, 0);
                cleared++;
            }
        }
        return cleared;
    }

    // ================================================================== pins and rollback

    /** What a rollback did; {@code published} as in {@link Applied}. */
    public record RolledBack(PackService.Change change, int minimumsCleared, CompletableFuture<@Nullable String> published) {
    }

    /** Goes back to a snapshot (global thread); null when nothing can be saved right now. */
    public @Nullable RolledBack rollback(final Actor actor, final PackSnapshotRecord snapshot) {
        if (this.rules.refusal() != null) {
            return null;
        }
        final PackService.Change change = this.packs.rollback(actor, snapshot);
        if (change == null) {
            return null;
        }
        final int cleared = this.relaxMinimums(actor);
        final CompletableFuture<@Nullable String> published = this.packs.settings().canPublish() && !change.empty()
            ? this.publish(actor, change) : CompletableFuture.completedFuture(null);
        return new RolledBack(change, cleared, published);
    }

    // ================================================================== another Minecraft version

    /** What moving to another Minecraft version did. */
    public record Moved(PackService.Change change, List<String> leftOut, int minimumsCleared, CompletableFuture<@Nullable String> published) {
    }

    /**
     * Moves the pack and the check to {@code game} (global thread): every file to its newest version
     * for it (files without one are left out), then check.game-version is written and the
     * configuration reloaded, then the pack is uploaded. Completes on the global thread; fails
     * when nothing could be saved.
     */
    public CompletableFuture<Moved> moveTo(final Actor actor, final String game, final List<Found> found) {
        if (this.rules.refusal() != null) {
            return CompletableFuture.failedFuture(new PackImport.Busy());
        }
        final Map<String, PackFileRecord> next = new LinkedHashMap<>();
        final List<String> leftOut = new ArrayList<>();
        final Map<String, PackFileRecord> before = this.packs.files();
        for (final PackFileRecord now : before.values()) {
            final Found match = found.stream().filter(f -> f.current().project().equals(now.project())).findFirst().orElse(null);
            if (match == null || match.newest() == null) {
                leftOut.add(now.name());
            } else {
                next.put(now.project(), match.newest().withPinned(now.pinned()).withClient(now.client()));
            }
        }
        final PackService.Change change = this.packs.replace(actor, next, "PACK_GAME_CHANGED", true);
        if (change == null) {
            return CompletableFuture.failedFuture(new PackImport.Busy());
        }
        final int cleared = this.relaxMinimums(actor);
        final String from = this.checks.settings().gameVersion();
        this.log.log("GAME_VERSION_SET", actor, null, LogLine.details("from", from, "to", game, "left-out",
            leftOut.isEmpty() ? null : LogLine.playerText(String.join(", ", leftOut))));
        return this.setGame.apply(game).thenApply(ignored -> {
            final CompletableFuture<@Nullable String> published = this.packs.settings().canPublish() && !change.empty()
                ? this.publish(actor, change) : CompletableFuture.completedFuture(null);
            return new Moved(change, List.copyOf(leftOut), cleared, published);
        });
    }

    // ================================================================== uploading

    /** The pack version last uploaded, or "". */
    public CompletableFuture<String> lastPublished() {
        if (this.packs.settings().modrinthProject().isEmpty() || this.packs.storage().locked()) {
            return CompletableFuture.completedFuture("");
        }
        return this.packs.storage().table(RecordType.STATE).find(PUBLISHED_STATE).thenApply(found -> found.map(StateRecord::value).orElse(""));
    }

    /** Fails a publish with this when another upload is running. */
    public static final class Uploading extends RuntimeException {
        public Uploading() {
            super("another upload is still running");
        }
    }

    /**
     * Uploads the pack as it is now (global thread) with a changelog from {@code change}; completes
     * with the uploaded version number. Fails with a {@link ModrinthException} or
     * {@link Mrpack.PackException} that says why.
     */
    public CompletableFuture<@Nullable String> publish(final Actor actor, final PackService.@Nullable Change change) {
        final PackSettings settings = this.packs.settings();
        if (!settings.canPublish()) {
            return CompletableFuture.failedFuture(new ModrinthException("uploading isn't set up (pack.modrinth.project and pack.modrinth.token)"));
        }
        if (this.publishing) {
            return CompletableFuture.failedFuture(new Uploading());
        }
        final PackCommands.Built built;
        try {
            built = this.builder.build();
        } catch (final Mrpack.PackException e) {
            return CompletableFuture.failedFuture(e);
        }
        final String version = this.packs.version();
        final String game = this.checks.settings().gameVersion();
        final String changelog = changelog(change);
        this.publishing = true;
        final CompletableFuture<@Nullable String> done = new CompletableFuture<>();
        this.client.project(settings.modrinthProject()).thenCompose(found -> {
            if (found.isEmpty()) {
                throw new CompletionException(new ModrinthException("Modrinth has no project " + settings.modrinthProject() + " (pack.modrinth.project)"));
            }
            if (!"modpack".equals(found.get().type())) {
                throw new CompletionException(new ModrinthException("the project " + settings.modrinthProject() + " isn't a modpack project"));
            }
            return this.client.createVersion(settings.token(), new ModrinthClient.NewVersion(found.get().id(), settings.name() + " " + version, version,
                changelog, game, this.checks.settings().loader(), settings.status()), built.fileName(), built.bytes());
        }).whenCompleteAsync((created, error) -> {
            this.publishing = false;
            if (error != null) {
                final String reason = ModrinthException.reason(error);
                this.logger.warn("Could not upload modpack version " + version + " to Modrinth: " + reason);
                this.log.log("PACK_PUBLISH_FAILED", actor, null, LogLine.details("version", version, "reason", reason));
                done.completeExceptionally(error);
                return;
            }
            if (!this.packs.storage().locked()) {
                this.packs.storage().table(RecordType.STATE).put(new StateRecord(PUBLISHED_STATE, version)).exceptionally(e -> {
                    this.logger.error("Could not save which pack version was uploaded: " + StorageException.reason(e));
                    return null;
                });
            }
            this.logger.info("Uploaded modpack version " + version + " to Modrinth.");
            this.log.log("PACK_PUBLISHED", actor, null, LogLine.details("version", version, "modrinth-version", created.id(), "project",
                settings.modrinthProject()));
            done.complete(version);
        }, this.global);
        return done;
    }

    /** The version's changelog on Modrinth, in Markdown. */
    static String changelog(final PackService.@Nullable Change change) {
        if (change == null || change.empty()) {
            return "Rebuilt the pack.";
        }
        final StringBuilder out = new StringBuilder();
        section(out, "Added", change.added());
        section(out, "Updated", change.updated());
        section(out, "Removed", change.removed());
        return out.toString().strip();
    }

    private static void section(final StringBuilder out, final String title, final List<String> lines) {
        if (lines.isEmpty()) {
            return;
        }
        out.append("**").append(title).append("**\n");
        for (final String line : lines) {
            out.append("- ").append(line.replace(" -> ", " → ").replaceAll("[\\p{Cntrl}*_`\\[\\]<>]", "")).append('\n');
        }
        out.append('\n');
    }
}
