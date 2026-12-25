package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.config.MilestonesConfig;
import de.drhadrian.oStats.storage.GoalRecord;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Milestones and community goals: decides when one is reached, stores it and has it announced.
 *
 * <p>Personal milestones are checked whenever a player's values are written (about once per save
 * interval, see {@link TrackingService.Progress}): a milestone is announced when the value crossed
 * its threshold with this save. A milestone the player was already past (just loaded, newly
 * added or switched on, or values caught up from vanilla) is granted silently.
 *
 * <p>Community goals are checked every {@code community-check-minutes} from the stored totals of
 * every player. The first check after a start or reload only grants silently; later ones announce.
 * Global thread only; storage work runs on the storage thread.
 */
public final class MilestoneService {

    /** Shows what was reached; implemented with the server's players. Global thread. */
    public interface Announcer {
        /**
         * A player reached milestones (several when one save crossed more than one).
         *
         * @param everyone the ones that every online player sees (never for players who hid their profile)
         */
        void reached(UUID player, String name, List<Milestone> reached, List<Milestone> everyone);

        /** The server reached community goals: shown to everyone. */
        void community(List<Milestone> goals);
    }

    private final TrackingService tracking;
    private final Announcer announcer;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Logger logger;
    private MilestonesConfig config;
    /** Reached community goals, by id; null until read from the storage. */
    private @Nullable Map<String, Long> goalsReached;
    /** The server totals of the last check, by goal id (for the GUI); empty before the first check. */
    private Map<String, Long> goalProgress = Map.of();
    /** Whether a community check ran since the start or the last reload (the first one is silent). */
    private boolean checkedOnce;
    private boolean checking;
    private int generation;

    public MilestoneService(final TrackingService tracking, final MilestonesConfig config, final Announcer announcer, final Executor mainThread,
                            final LongSupplier clock, final Logger logger) {
        this.tracking = tracking;
        this.config = config;
        this.announcer = announcer;
        this.mainThread = mainThread;
        this.clock = clock;
        this.logger = logger;
        tracking.onProgress(this::progress);
    }

    public MilestonesConfig config() {
        return this.config;
    }

    /** New milestones.yml (or config.yml switches): personal ones are checked with the next save, community goals start silent again. */
    public void reload(final MilestonesConfig newConfig) {
        this.config = newConfig;
        this.checkedOnce = false;
    }

    /** The storage was reopened: the reached goals are read again from the new one. */
    public void storageChanged() {
        this.generation++;
        this.goalsReached = null;
        this.goalProgress = Map.of();
        this.checkedOnce = false;
        this.checking = false;
    }

    /** The personal milestones that count now. */
    public List<Milestone> active() {
        return this.config.active(this.tracking.config());
    }

    /** The community goals that count now. */
    public List<Milestone> activeGoals() {
        return this.config.activeGoals(this.tracking.config());
    }

    /** Reached community goals by id (epoch millis, 0 = reached before it was added); empty until read. */
    public Map<String, Long> goalsReached() {
        return this.goalsReached == null ? Map.of() : Map.copyOf(this.goalsReached);
    }

    /** The server totals of the community goals' stats as of the last check. */
    public Map<String, Long> goalProgress() {
        return this.goalProgress;
    }

    // ================================================================== personal milestones

    private void progress(final UUID player, final String name, final Map<String, Long> totals, final Map<String, Long> grown,
                          final Set<String> silent, final Set<String> reached) {
        final List<Milestone> now = new ArrayList<>();
        final List<Milestone> quietly = new ArrayList<>();
        for (final Milestone milestone : this.active()) {
            if (reached.contains(milestone.id())) {
                continue;
            }
            final long value = totals.getOrDefault(milestone.stat(), 0L);
            if (value < milestone.threshold()) {
                continue;
            }
            final long before = value - grown.getOrDefault(milestone.stat(), 0L);
            if (before < milestone.threshold() && !silent.contains(milestone.stat())) {
                now.add(milestone);
            } else {
                quietly.add(milestone);
            }
        }
        if (now.isEmpty() && quietly.isEmpty()) {
            return;
        }
        final StorageManager storage = this.tracking.storage();
        if (!storage.writable()) {
            return; // checked again with the next save
        }
        final long time = this.clock.getAsLong();
        final List<MilestoneRecord> records = new ArrayList<>();
        for (final Milestone milestone : now) {
            reached.add(milestone.id());
            records.add(new MilestoneRecord(player, milestone.id(), time));
        }
        for (final Milestone milestone : quietly) {
            reached.add(milestone.id());
            records.add(new MilestoneRecord(player, milestone.id(), MilestoneRecord.BEFORE));
        }
        storage.milestones().add(records).exceptionally(error -> {
            this.logger.error("Could not save the milestones of " + name + " (" + player + "): " + StorageException.reason(error), error);
            return 0;
        });
        if (!now.isEmpty()) {
            final boolean hidden = this.tracking.config().privacy(Privacy.HIDE_PROFILE, this.tracking.settings(player));
            final List<Milestone> everyone = hidden ? List.of() : now.stream().filter(Milestone::everyone).toList();
            this.logger.info(name + " reached " + String.join(", ", now.stream().map(Milestone::id).toList()) + ".");
            this.announcer.reached(player, name, now, everyone);
        }
    }

    // ================================================================== community goals

    /**
     * Checks the community goals (the regular task). Everything counted so far is written first,
     * then every player's total of each goal's stat is read and added up.
     */
    public void checkCommunity() {
        final List<Milestone> goals = this.activeGoals();
        final StorageManager storage = this.tracking.storage();
        if (goals.isEmpty() || this.checking || !storage.writable()) {
            return;
        }
        this.checking = true;
        final int gen = this.generation;
        this.tracking.flushAll();
        final CompletableFuture<List<GoalRecord>> stored = this.goalsReached == null ? storage.goals().all()
            : CompletableFuture.completedFuture(null);
        final Set<String> stats = new HashSet<>();
        goals.forEach(goal -> stats.add(goal.stat()));
        final Map<String, CompletableFuture<Map<UUID, Long>>> sums = new HashMap<>();
        for (final String stat : stats) {
            sums.put(stat, storage.stats().valuesOf(stat));
        }
        final List<CompletableFuture<?>> all = new ArrayList<>(sums.values());
        all.add(stored);
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).whenComplete((v, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                return;
            }
            this.checking = false;
            if (error != null) {
                this.logger.error("Could not check the community goals: " + StorageException.reason(error), error);
                return;
            }
            if (this.goalsReached == null) {
                final Map<String, Long> reached = new HashMap<>();
                final List<GoalRecord> records = stored.join();
                if (records != null) {
                    records.forEach(r -> reached.put(r.goal(), r.reached()));
                }
                this.goalsReached = reached;
            }
            final Map<String, Long> totals = new HashMap<>();
            sums.forEach((stat, values) -> totals.put(stat, values.join().values().stream().mapToLong(Long::longValue).sum()));
            this.reachGoals(goals, totals);
        }));
    }

    private void reachGoals(final List<Milestone> goals, final Map<String, Long> totals) {
        final Map<String, Long> reached = this.goalsReached;
        if (reached == null) {
            return;
        }
        final boolean announce = this.checkedOnce;
        this.checkedOnce = true;
        final Map<String, Long> progress = new HashMap<>();
        final List<Milestone> now = new ArrayList<>();
        final long time = this.clock.getAsLong();
        for (final Milestone goal : goals) {
            final long total = totals.getOrDefault(goal.stat(), 0L);
            progress.put(goal.id(), total);
            if (reached.containsKey(goal.id()) || total < goal.threshold()) {
                continue;
            }
            if (!this.tracking.storage().writable()) {
                continue; // checked again next time
            }
            final long when = announce ? time : MilestoneRecord.BEFORE;
            reached.put(goal.id(), when);
            this.tracking.storage().goals().add(new GoalRecord(goal.id(), when)).exceptionally(error -> {
                this.logger.error("Could not save community goal " + goal.id() + ": " + StorageException.reason(error), error);
                return false;
            });
            if (announce) {
                now.add(goal);
            }
        }
        this.goalProgress = Map.copyOf(progress);
        if (!now.isEmpty()) {
            this.logger.info("The server reached the community goals " + String.join(", ", now.stream().map(Milestone::id).toList()) + ".");
            this.announcer.community(now);
        }
    }
}
