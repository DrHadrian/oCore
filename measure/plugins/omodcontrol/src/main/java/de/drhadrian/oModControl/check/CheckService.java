package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.protocol.Protocol;
import de.drhadrian.oModControl.storage.ExemptionRecord;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.PlayerRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.ReportRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.SightingRecord;
import de.drhadrian.oModControl.storage.StateRecord;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The mod check's state and decisions: the rules, what is known about files, and the downloads
 * players are pointed to. Logins are checked on async threads, so everything they read is an
 * immutable snapshot or a concurrent map; changes to the rules happen on the global thread.
 */
public final class CheckService {

    /** Name of the rule version in the stored state. */
    public static final String RULE_VERSION = "rules.version";

    /** How a check ended. */
    public enum Status {
        /** The client mod answered and the rules were applied. */
        CHECKED,
        /** No client mod answered in time. */
        MISSING,
        /** The client mod's answer was unusable (unreadable, wrong code, stopped halfway): refused. */
        ERROR,
        /** Our own error while checking: let in and logged, never the player's fault. */
        INTERNAL,
        /** The storage is locked: nobody is checked until it is fixed. */
        OFF
    }

    /** The result of one login's check. */
    public record Outcome(Status status, Checker.Evaluation evaluation, Protocol.Verdict verdict) {

        /** True when this player may not join (ignoring report-only mode). */
        public boolean refused() {
            return switch (this.status) {
                case CHECKED -> this.evaluation.result() != Protocol.Result.OK;
                case MISSING, ERROR -> true;
                case INTERNAL, OFF -> false;
            };
        }
    }

    private final StorageManager storage;
    private final FileLookup files;
    private final Installs installs;
    private final LongSupplier clock;
    private final Logger logger;
    private volatile RuleSet rules = RuleSet.EMPTY;
    private volatile CheckSettings settings;
    /** The modpack's files by project (set by the plugin once the pack is loaded). */
    private volatile java.util.function.Supplier<Map<String, de.drhadrian.oModControl.storage.PackFileRecord>> pack = Map::of;
    /** Players the check has seen, by lower-case name (read from any thread). */
    private final Map<String, PlayerRecord> known = new ConcurrentHashMap<>();
    /** Exemptions by player (read by logins on async threads, changed on the global thread). */
    private final Map<UUID, ExemptionRecord> exemptions = new ConcurrentHashMap<>();

    public CheckService(final StorageManager storage, final FileLookup files, final Installs installs, final CheckSettings settings,
                        final LongSupplier clock, final Logger logger) {
        this.storage = storage;
        this.files = files;
        this.installs = installs;
        this.settings = settings;
        this.clock = clock;
        this.logger = logger;
    }

    public RuleSet rules() {
        return this.rules;
    }

    /** Replaces the rules in memory (RuleService, on the global thread). */
    void replaceRules(final RuleSet newRules) {
        this.rules = newRules;
    }

    public CheckSettings settings() {
        return this.settings;
    }

    public FileLookup files() {
        return this.files;
    }

    public Installs installs() {
        return this.installs;
    }

    /** Takes new settings (reload) and looks the downloads up again if what they are for changed. */
    public void settings(final CheckSettings newSettings) {
        final CheckSettings old = this.settings;
        this.settings = newSettings;
        if (!old.gameVersion().equals(newSettings.gameVersion()) || !old.loader().equals(newSettings.loader())) {
            this.refreshInstalls();
        }
    }

    /** Everything {@link #load()} reads from the storage. */
    public record Stored(List<RuleRecord> rules, long version, List<FileRecord> files, List<ProjectRecord> projects,
                         List<PlayerRecord> players, List<ExemptionRecord> exemptions) {
    }

    /** The reads behind {@link Stored}, queued on the storage thread in this order. */
    private record Reads(CompletableFuture<List<RuleRecord>> rules, CompletableFuture<Long> version,
                         CompletableFuture<List<FileRecord>> files, CompletableFuture<List<ProjectRecord>> projects,
                         CompletableFuture<List<PlayerRecord>> players, CompletableFuture<List<ExemptionRecord>> exemptions) {

        private CompletableFuture<Stored> all() {
            return CompletableFuture.allOf(this.rules, this.version, this.files, this.projects, this.players, this.exemptions)
                .thenApply(v -> new Stored(this.rules.join(), this.version.join(), this.files.join(), this.projects.join(),
                    this.players.join(), this.exemptions.join()));
        }
    }

    private Reads reads() {
        return new Reads(this.storage.table(RecordType.RULES).all(),
            this.storage.table(RecordType.STATE).find(RULE_VERSION).thenApply(state -> state
                .map(StateRecord::value).map(CheckService::parseVersion).orElse(0L)),
            this.storage.table(RecordType.FILES).all(),
            this.storage.table(RecordType.PROJECTS).all(),
            this.storage.table(RecordType.PLAYERS).all(),
            this.storage.table(RecordType.EXEMPTIONS).all());
    }

    /**
     * Reads rules, known files and project names from the storage (blocking: on enable, before
     * logins are checked). Without storage nothing is checked. After a reload uses {@link #read()}
     * and {@link #apply} instead, so the global thread doesn't wait.
     */
    public void load() {
        if (this.storage.locked()) {
            this.apply(null, null);
            return;
        }
        Stored stored = null;
        Exception failure = null;
        try {
            final Reads reads = this.reads();
            stored = new Stored(reads.rules().get(30, TimeUnit.SECONDS), reads.version().get(30, TimeUnit.SECONDS),
                reads.files().get(30, TimeUnit.SECONDS), reads.projects().get(30, TimeUnit.SECONDS),
                reads.players().get(30, TimeUnit.SECONDS), reads.exemptions().get(30, TimeUnit.SECONDS));
        } catch (final Exception e) {
            failure = e;
        }
        this.apply(stored, failure);
    }

    /** Queues the reads of {@link #load()} without waiting. Only while the storage isn't locked. */
    public CompletableFuture<Stored> read() {
        return this.reads().all();
    }

    /**
     * Takes over what {@link #read()} returned (global thread). Nothing ({@code stored} and
     * {@code error} null): the storage is locked, nothing is checked. A failed read locks the storage.
     */
    public void apply(final @Nullable Stored stored, final @Nullable Throwable error) {
        this.known.clear();
        this.exemptions.clear();
        if (stored == null && error == null) {
            this.rules = RuleSet.EMPTY;
            this.files.load(List.of(), List.of());
            return;
        }
        if (stored == null) {
            this.logger.error("Could not read the rules from the storage: " + StorageException.reason(error)
                + ". Every player is let in unchecked until this is fixed and the plugin is reloaded.", error);
            this.rules = RuleSet.EMPTY;
            this.files.load(List.of(), List.of());
            this.storage.lock("the rules couldn't be read (" + StorageException.reason(error) + ")");
            return;
        }
        this.rules = RuleSet.of(stored.version(), stored.rules());
        this.files.load(stored.files(), stored.projects());
        // The newest check wins when two players had the same name.
        stored.players().stream().sorted(java.util.Comparator.comparingLong(PlayerRecord::lastCheck))
            .forEach(p -> this.known.put(p.name().toLowerCase(Locale.ROOT), p));
        stored.exemptions().forEach(e -> this.exemptions.put(e.player(), e));
        this.logger.info("Loaded " + stored.rules().size() + " mod rules (version " + stored.version() + ") and "
            + stored.files().size() + " known files.");
        this.refreshInstalls();
    }

    private static long parseVersion(final String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    /** Where the modpack's files come from, so players are offered the pack's versions. */
    public void packSource(final java.util.function.Supplier<Map<String, de.drhadrian.oModControl.storage.PackFileRecord>> source) {
        this.pack = source;
    }

    /** Looks the downloads for required, recommended and minimum-version projects up again, in the background. */
    public CompletableFuture<Void> refreshInstalls() {
        final CheckSettings now = this.settings;
        return this.installs.refresh(this.rules, now.loader(), now.gameVersion(), this.files::project, this.pack.get());
    }

    /** A player the check has seen, by name (any case). */
    public Optional<PlayerRecord> known(final String name) {
        return Optional.ofNullable(this.known.get(name.toLowerCase(Locale.ROOT)));
    }

    /** Every known player's name (for suggestions). */
    public Collection<String> knownNames() {
        return this.known.values().stream().map(PlayerRecord::name).toList();
    }

    /** The player's exemption while it lasts, otherwise null. */
    public @Nullable ExemptionRecord exemption(final UUID player) {
        final ExemptionRecord exemption = this.exemptions.get(player);
        return exemption != null && exemption.active(this.clock.getAsLong()) ? exemption : null;
    }

    /** Changes an exemption in memory (ExemptService, on the global thread); null removes it. */
    void exemption(final UUID player, final @Nullable ExemptionRecord exemption) {
        if (exemption == null) {
            this.exemptions.remove(player);
        } else {
            this.exemptions.put(player, exemption);
        }
    }

    /** Deletes sightings older than {@link Queue#SIGHTING_DAYS} (once a day), so the queue shows what players use now. */
    public void pruneSightings() {
        if (!this.storage.writable()) {
            return;
        }
        this.storage.table(RecordType.SIGHTINGS).removeOlderThan("last_seen", this.clock.getAsLong() - Queue.SIGHTING_DAYS * 86_400_000L)
            .whenComplete((removed, error) -> {
                if (error != null) {
                    this.logger.warn("Could not delete old sightings: " + StorageException.reason(error));
                } else if (removed > 0) {
                    this.logger.info("Deleted " + removed + " sightings older than " + Queue.SIGHTING_DAYS + " days.");
                }
            });
    }

    /** True when logins are checked at all (the storage is available). */
    public boolean active() {
        return !this.storage.locked();
    }

    // ------------------------------------------------------------------ checking a login

    /**
     * Checks a player's report: looks unknown files up (at most {@code lookup-seconds}, after that
     * they count as unresolved and are let in), applies the rules, saves what was seen and the
     * report. Never fails; runs its waiting off the game threads.
     */
    public CompletableFuture<Outcome> check(final UUID player, final String name, final String companion, final List<Entry> entries) {
        if (!this.active()) {
            return CompletableFuture.completedFuture(this.off());
        }
        final CheckSettings now = this.settings;
        return this.files.resolve(entries)
            .completeOnTimeout(Map.of(), now.lookupSeconds(), TimeUnit.SECONDS)
            .thenApply(known -> {
                // A timeout gives an empty map; whatever arrived in the meantime still counts.
                final Map<String, FileRecord> files = new HashMap<>(known);
                for (final Entry entry : entries) {
                    if (entry.sha512() != null && !files.containsKey(entry.sha512())) {
                        final FileRecord file = this.files.file(entry.sha512());
                        if (file != null) {
                            files.put(entry.sha512(), file);
                        }
                    }
                }
                final RuleSet ruleSet = this.rules;
                final Checker.Evaluation evaluation = Checker.evaluate(new Checker.Input(entries, files, ruleSet, this.files.modrinthVersions(),
                    this.installs.all(), this.files.names(), now.unlistedMods(), now.unlistedPacks(), this.clock.getAsLong(), now.packUrl()));
                final Protocol.Verdict verdict = new Protocol.Verdict(evaluation.result(), ruleSet.version(), evaluation.deadline(),
                    now.packUrl(), evaluation.actions());
                final Outcome outcome = new Outcome(Status.CHECKED, evaluation, verdict);
                this.save(player, name, companion, entries, outcome);
                return outcome;
            })
            .exceptionally(error -> {
                this.logger.error("Could not check the mods of " + name + " (" + player + ")", error);
                final Outcome outcome = this.failed(Status.INTERNAL);
                this.save(player, name, companion, entries, outcome);
                return outcome;
            });
    }

    /** No client mod answered: recorded, so staff see it in inspect. */
    public Outcome missing(final UUID player, final String name) {
        final Outcome outcome = this.failed(Status.MISSING);
        this.save(player, name, "", List.of(), outcome);
        return outcome;
    }

    /** Something went wrong before the rules could be applied. */
    public Outcome error(final UUID player, final String name, final String companion) {
        final Outcome outcome = this.failed(Status.ERROR);
        this.save(player, name, companion, List.of(), outcome);
        return outcome;
    }

    private Outcome off() {
        return this.failed(Status.OFF);
    }

    private Outcome failed(final Status status) {
        final CheckSettings now = this.settings;
        final Checker.Evaluation empty = new Checker.Evaluation(Protocol.Result.OK, List.of(), 0, List.of(), List.of());
        final boolean letIn = status == Status.OFF || status == Status.INTERNAL;
        return new Outcome(status, empty, new Protocol.Verdict(letIn ? Protocol.Result.OK : Protocol.Result.FIX,
            this.rules.version(), 0, now.packUrl(), List.of()));
    }

    /**
     * Saves what the player was seen with (for the queue) and their report (for inspect). Skipped
     * while writes are paused (a storage migration); the next login saves it again.
     */
    private void save(final UUID player, final String name, final String companion, final List<Entry> entries, final Outcome outcome) {
        if (!this.storage.writable()) {
            return;
        }
        final long now = this.clock.getAsLong();
        final String result = switch (outcome.status()) {
            case CHECKED -> outcome.evaluation().result().name().toLowerCase(Locale.ROOT);
            case MISSING -> "missing";
            case ERROR -> "error";
            case INTERNAL -> "internal";
            case OFF -> "off";
        };
        final ReportRecord report = new ReportRecord(player, name, now, result, this.rules.version(), companion, ReportCodec.entries(entries),
            ReportCodec.actions(outcome.verdict().actions()));
        final PlayerRecord playerRecord = new PlayerRecord(player, name, now);
        this.known.put(name.toLowerCase(Locale.ROOT), playerRecord);
        this.storage.table(RecordType.PLAYERS).put(playerRecord).exceptionally(error -> {
            this.logger.warn("Could not save the name of " + name + ": " + StorageException.reason(error));
            return null;
        });
        this.storage.table(RecordType.REPORTS).put(report).exceptionally(error -> {
            this.logger.warn("Could not save the mod check of " + name + ": " + StorageException.reason(error));
            return null;
        });
        if (entries.isEmpty()) {
            return;
        }
        this.storage.table(RecordType.SIGHTINGS).where("player", player).thenCompose(before -> {
            final Map<String, SightingRecord> old = new HashMap<>();
            before.forEach(s -> old.put(s.subject(), s));
            final Map<String, SightingRecord> seen = new HashMap<>();
            for (final Checker.Finding finding : outcome.evaluation().findings()) {
                final Entry e = finding.entry();
                if (finding.source() == Checker.Source.BUILT_IN || finding.source() == Checker.Source.NESTED) {
                    continue;
                }
                final String subject = e.sha512() != null ? RuleRecord.FILE + e.sha512() : RuleRecord.MOD + e.id();
                final SightingRecord previous = old.get(subject);
                seen.put(subject, new SightingRecord(subject, player, name, e.kind().name().toLowerCase(Locale.ROOT), e.id(), e.version(),
                    e.fileName(), previous == null ? now : previous.first(), now));
            }
            return this.storage.table(RecordType.SIGHTINGS).putAll(List.copyOf(seen.values()));
        }).exceptionally(error -> {
            this.logger.warn("Could not save the mods " + name + " was seen with: " + StorageException.reason(error));
            return null;
        });
    }
}
