package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.DailyRecord;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.SessionRecord;
import de.drhadrian.oStats.storage.StatDelta;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * What staff can change: set or reset a stat, reset or remove a player, import players the server
 * knows, export everything as CSV. Writes go through the storage thread in order, after the
 * player's unsaved data; online players' live values follow (see {@link TrackingService}).
 *
 * <p>Before a reset or removal deletes anything, everything stored about the player is written to
 * {@code removed/<name>-<uuid>-<time>.yml}; if that fails nothing is deleted. Every change is
 * logged. Global thread only (the futures complete on the global thread); file work runs on {@code io}.
 */
public final class StaffActions {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    /** What a set changed: the stored all-time value before, and the milestones taken back. */
    public record Changed(long before, List<String> milestonesTaken) {
    }

    private final TrackingService tracking;
    private final MilestoneService milestones;
    private final Runnable changed;
    private final Executor mainThread;
    private final Executor io;
    private final File dataFolder;
    private final LongSupplier clock;
    private final Logger logger;

    /**
     * @param changed told after every change (the leaderboards drop their cache)
     */
    public StaffActions(final TrackingService tracking, final MilestoneService milestones, final Runnable changed, final Executor mainThread,
                        final Executor io, final File dataFolder, final LongSupplier clock, final Logger logger) {
        this.tracking = tracking;
        this.milestones = milestones;
        this.changed = changed;
        this.mainThread = mainThread;
        this.io = io;
        this.dataFolder = dataFolder;
        this.clock = clock;
        this.logger = logger;
    }

    /** Stats staff can set: every stat with its own definition, except the visit counts (they follow the visited biomes and dimensions). */
    public static boolean settable(final String stat) {
        // Counts that follow other data: visited biomes/dimensions, the customers, the shops oShops has now.
        return StatCatalog.get(stat) != null && !stat.equals("explore.biomes") && !stat.equals("explore.dimensions")
            && !stat.equals(StatKeys.SHOP_CUSTOMERS) && !stat.equals(StatKeys.SHOP_OWNED);
    }

    private StorageManager storage() {
        return this.tracking.storage();
    }

    /** Callers check first and tell the sender; this only guards against changes in between. */
    private void checkWritable() {
        if (!this.storage().writable()) {
            throw new CompletionException(new StorageException(this.storage().state() == StorageManager.State.MIGRATING
                ? "a migration is running" : "the storage can't be written"));
        }
    }

    /** Runs {@code then} on the global thread with the result of {@code future}; errors pass through. */
    private <T, R> CompletableFuture<R> onMain(final CompletableFuture<T> future, final java.util.function.Function<T, CompletableFuture<R>> then) {
        final CompletableFuture<R> out = new CompletableFuture<>();
        future.whenComplete((value, error) -> this.mainThread.execute(() -> {
            if (error != null) {
                out.completeExceptionally(error);
                return;
            }
            try {
                then.apply(value).whenComplete((result, failed) -> {
                    if (failed != null) {
                        out.completeExceptionally(failed);
                    } else {
                        out.complete(result);
                    }
                });
            } catch (final RuntimeException e) {
                out.completeExceptionally(e);
            }
        }));
        return out;
    }

    // ================================================================== set

    /**
     * Sets a player's stat (all-time; its week/month history is cleared) and takes back the
     * milestones of that stat the player is now below.
     *
     * @param actor who did it, for the log
     */
    public CompletableFuture<Changed> set(final UUID player, final String name, final String stat, final long value, final String actor) {
        if (!settable(stat) || value < 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("can't set " + stat + " to " + value));
        }
        this.checkWritable();
        this.tracking.flushPlayer(player); // unsaved data first, so the old value is complete and nothing lands on top of the new one
        final StorageManager storage = this.storage();
        final CompletableFuture<Map<String, Long>> before = storage.stats().totals(player);
        final CompletableFuture<Void> written = storage.stats().set(player, stat, value);
        final CompletableFuture<List<MilestoneRecord>> reached = storage.milestones().of(player);
        this.tracking.statSet(player, stat, value);
        return this.onMain(CompletableFuture.allOf(before, written, reached), v -> {
            final long old = before.join().getOrDefault(stat, 0L);
            final List<String> taken = this.milestonesAbove(stat, value, reached.join());
            final CompletableFuture<Integer> removed = taken.isEmpty() ? CompletableFuture.completedFuture(0)
                : storage.milestones().remove(player, taken);
            this.tracking.milestonesRemoved(player, taken);
            this.logger.info(actor + " set " + stat + " of " + name + " (" + player + ") to " + value + " (was " + old + ")"
                + (taken.isEmpty() ? "" : "; milestones taken back: " + String.join(", ", taken)) + ".");
            this.changed.run();
            return removed.thenApply(count -> new Changed(old, taken));
        });
    }

    /** Reached milestones of {@code stat} whose threshold is above {@code value} (from every milestone in milestones.yml). */
    private List<String> milestonesAbove(final String stat, final long value, final List<MilestoneRecord> reached) {
        final Set<String> ids = new HashSet<>();
        reached.forEach(r -> ids.add(r.milestone()));
        final List<String> out = new ArrayList<>();
        for (final Milestone milestone : this.milestones.config().milestones()) {
            if (milestone.stat().equals(stat) && milestone.threshold() > value && ids.contains(milestone.id())) {
                out.add(milestone.id());
            }
        }
        return out;
    }

    // ================================================================== reset and remove

    /**
     * Resets a player: every stat, the history, the session log and the milestones are deleted and
     * their first joined date becomes now; settings stay. Returns the file with the copy.
     */
    public CompletableFuture<Path> reset(final UUID player, final String name, final String actor) {
        this.checkWritable();
        return this.onMain(this.backup(player, name, "reset", actor), copy -> {
            this.checkWritable();
            final long now = this.clock.getAsLong();
            final StorageManager storage = this.storage();
            final CompletableFuture<Void> reset = storage.resetPlayer(player);
            final CompletableFuture<?> record;
            if (this.tracking.isOnline(player)) {
                this.tracking.playerReset(player, now);
                record = CompletableFuture.completedFuture(null);
            } else {
                record = copy.record() == null ? CompletableFuture.completedFuture(null)
                    : storage.players().save(copy.record().withFirstSeen(now).withLastDay(PlayerRecord.NO_DAY));
            }
            this.logger.info(actor + " reset " + name + " (" + player + "). A copy is in " + copy.file() + ".");
            this.changed.run();
            return CompletableFuture.allOf(reset, record).thenApply(v -> copy.file());
        });
    }

    /** Removes everything about a player; an online player is tracked fresh from now. Returns the file with the copy. */
    public CompletableFuture<Path> remove(final UUID player, final String name, final String actor) {
        this.checkWritable();
        return this.onMain(this.backup(player, name, "remove", actor), copy -> {
            this.checkWritable();
            final CompletableFuture<Void> removed = this.storage().removePlayer(player);
            this.tracking.playerRemoved(player, this.clock.getAsLong());
            this.logger.info(actor + " removed " + name + " (" + player + "). A copy is in " + copy.file() + ".");
            this.changed.run();
            return removed.thenApply(v -> copy.file());
        });
    }

    /** The copy written before a reset or removal. */
    private record Copy(Path file, @Nullable PlayerRecord record) {
    }

    /** Reads everything stored about the player and writes it to a file in {@code removed/}. */
    private CompletableFuture<Copy> backup(final UUID player, final String name, final String action, final String actor) {
        this.tracking.flushPlayer(player);
        final StorageManager storage = this.storage();
        final CompletableFuture<Optional<PlayerRecord>> record = storage.players().find(player);
        final CompletableFuture<Map<String, Long>> totals = storage.stats().totals(player);
        final CompletableFuture<List<DailyRecord>> daily = storage.stats().dailyOf(player);
        final CompletableFuture<List<SessionRecord>> sessions = storage.sessions().ofPlayer(player, 1, Integer.MAX_VALUE);
        final CompletableFuture<Map<String, String>> settings = storage.playerSettings().of(player);
        final CompletableFuture<List<MilestoneRecord>> reached = storage.milestones().of(player);
        final CompletableFuture<Map<String, Long>> vanilla = storage.vanilla().of(player);
        final long now = this.clock.getAsLong();
        return CompletableFuture.allOf(record, totals, daily, sessions, settings, reached, vanilla).thenApplyAsync(v -> {
            final YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().pathSeparator('/');
            yaml.set("player", player.toString());
            yaml.set("name", name);
            yaml.set("action", action);
            yaml.set("by", actor);
            yaml.set("time", Instant.ofEpochMilli(now).toString());
            record.join().ifPresent(r -> {
                yaml.set("record/name", r.name());
                yaml.set("record/first-seen", r.firstSeen());
                yaml.set("record/last-seen", r.lastSeen());
                yaml.set("record/last-day", r.lastDay());
            });
            totals.join().forEach((stat, value) -> yaml.set("stats/" + stat, value));
            for (final DailyRecord r : daily.join()) {
                yaml.set("daily/" + LocalDate.ofEpochDay(r.day()) + "/" + r.stat(), r.value());
            }
            for (final SessionRecord r : sessions.join()) {
                final String path = "sessions/" + r.id() + "/";
                yaml.set(path + "started", r.started());
                yaml.set(path + "ended", r.ended());
                yaml.set(path + "active-ms", r.activeMillis());
                yaml.set(path + "afk-ms", r.afkMillis());
            }
            settings.join().forEach((key, value) -> yaml.set("settings/" + key, value));
            reached.join().forEach(r -> yaml.set("milestones/" + r.milestone(), r.reached()));
            vanilla.join().forEach((stat, value) -> yaml.set("vanilla/" + stat, value));
            final String safeName = name.replaceAll("[^A-Za-z0-9_-]", "_");
            final Path file = new File(this.dataFolder, "removed/" + safeName + "-" + player + "-" + STAMP.format(Instant.ofEpochMilli(now)) + ".yml")
                .toPath();
            try {
                writeAtomically(file, yaml.saveToString());
            } catch (final IOException e) {
                throw new CompletionException(new StorageException("could not write " + file + ": " + e.getMessage(), e));
            }
            return new Copy(file, record.join().orElse(null));
        }, this.io);
    }

    private static void writeAtomically(final Path file, final String text) throws IOException {
        Files.createDirectories(file.getParent());
        final Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, text, StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ================================================================== import

    /** A player the server knows, for the import. */
    public record ServerPlayer(UUID id, String name, long firstSeen, long lastSeen, long playMillis) {
    }

    /**
     * Adds the players the server knows but oStats doesn't, with their vanilla playtime (as all-time
     * active time); never changes players oStats has. Returns how many were added.
     */
    public CompletableFuture<Integer> importMissing(final List<ServerPlayer> serverPlayers, final String actor) {
        this.checkWritable();
        final List<PlayerRecord> records = new ArrayList<>();
        final List<StatDelta> playtime = new ArrayList<>();
        for (final ServerPlayer p : serverPlayers) {
            if (this.tracking.known().name(p.id()).isPresent() || this.tracking.isOnline(p.id())) {
                continue;
            }
            records.add(new PlayerRecord(p.id(), p.name(), p.firstSeen(), Math.max(p.firstSeen(), p.lastSeen()), PlayerRecord.NO_DAY));
            if (p.playMillis() > 0) {
                playtime.add(new StatDelta(p.id(), StatKeys.PLAYTIME_ACTIVE, 0, p.playMillis(), false));
            }
        }
        if (records.isEmpty()) {
            return CompletableFuture.completedFuture(0);
        }
        final StorageManager storage = this.storage();
        final CompletableFuture<Integer> inserted = storage.players().insertMissing(records);
        final CompletableFuture<Void> added = playtime.isEmpty() ? CompletableFuture.completedFuture(null) : storage.stats().add(playtime);
        return this.onMain(CompletableFuture.allOf(inserted, added), v -> {
            records.forEach(r -> this.tracking.known().update(r.id(), r.name()));
            this.logger.info(actor + " imported " + inserted.join() + " players the server knew.");
            this.changed.run();
            return CompletableFuture.completedFuture(inserted.join());
        });
    }

    // ================================================================== export

    /** The stats a CSV export has columns for: every stat with a definition (only those with history for week and month). */
    public static List<StatCatalog.Definition> exportColumns(final Period period) {
        return StatCatalog.all().stream().filter(d -> period == Period.ALL_TIME || d.daily()).toList();
    }

    /** The unit a column is in, for the CSV header. */
    static String unitOf(final StatUnit unit) {
        return switch (unit) {
            case COUNT -> "";
            case DURATION -> " (ms)";
            case DISTANCE -> " (cm)";
            case DAMAGE -> " (1/10 half hearts)";
        };
    }

    /**
     * Writes every player with one column per stat to {@code exports/stats-<period>-<time>.csv}
     * (stored units, named in the header). Returns the file and the number of players.
     */
    public CompletableFuture<Map.Entry<Path, Integer>> export(final Period period, final String actor) {
        if (!this.storage().locked() && this.storage().writable()) {
            this.tracking.flushAll(); // what was counted so far is in the file too
        }
        final StorageManager storage = this.storage();
        final int today = this.tracking.days().dayOf(this.clock.getAsLong());
        final List<StatCatalog.Definition> columns = exportColumns(period);
        final CompletableFuture<List<PlayerRecord>> players = storage.players().findAll();
        final Map<String, CompletableFuture<Map<UUID, Long>>> values = new LinkedHashMap<>();
        for (final StatCatalog.Definition column : columns) {
            values.put(column.key(), period == Period.ALL_TIME ? storage.stats().valuesOf(column.key())
                : storage.stats().sumsOf(column.key(), period.firstDay(today)));
        }
        final List<CompletableFuture<?>> all = new ArrayList<>(values.values());
        all.add(players);
        final long now = this.clock.getAsLong();
        return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApplyAsync(v -> {
            final StringBuilder csv = new StringBuilder();
            csv.append(cell("uuid")).append(',').append(cell("name")).append(',').append(cell("first_seen")).append(',').append(cell("last_seen"));
            for (final StatCatalog.Definition column : columns) {
                csv.append(',').append(cell(column.key() + unitOf(column.unit())));
            }
            csv.append('\n');
            final List<PlayerRecord> sorted = new ArrayList<>(players.join());
            sorted.sort(java.util.Comparator.comparing((PlayerRecord r) -> r.name().toLowerCase(java.util.Locale.ROOT)).thenComparing(PlayerRecord::id));
            for (final PlayerRecord r : sorted) {
                csv.append(cell(r.id().toString())).append(',').append(cell(r.name())).append(',')
                    .append(cell(Instant.ofEpochMilli(r.firstSeen()).toString())).append(',').append(cell(Instant.ofEpochMilli(r.lastSeen()).toString()));
                for (final StatCatalog.Definition column : columns) {
                    long value = values.get(column.key()).join().getOrDefault(r.id(), 0L);
                    if (column.key().equals(StatKeys.STREAK) && r.lastDay() < today - 1) {
                        value = 0; // the stored streak ended when a whole day was missed
                    }
                    csv.append(',').append(value);
                }
                csv.append('\n');
            }
            final Path file = new File(this.dataFolder, "exports/stats-" + period.id() + "-" + STAMP.format(Instant.ofEpochMilli(now)) + ".csv")
                .toPath();
            try {
                writeAtomically(file, csv.toString());
            } catch (final IOException e) {
                throw new CompletionException(new StorageException("could not write " + file + ": " + e.getMessage(), e));
            }
            this.logger.info(actor + " exported " + sorted.size() + " players to " + file + ".");
            return Map.entry(file, sorted.size());
        }, this.io);
    }

    /**
     * A CSV cell: always quoted, quotes doubled. Cells that a spreadsheet would read as a formula
     * get a leading apostrophe.
     */
    static String cell(final String value) {
        String text = value;
        if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }
}
