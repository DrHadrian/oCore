package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.StatDelta;
import de.drhadrian.oStats.storage.StorageBackend;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Imports what the server already knows about its players, once, on the first start: name, first
 * join, last seen and the vanilla playtime (as active time, since vanilla doesn't know AFK time).
 * Runs only when the storage is still empty, and records that it ran (meta {@value #META_KEY}), so
 * it never runs again, also not after players were removed.
 *
 * <p>Blocking: runs during enable, before anyone can join, so it can't race with tracking.
 */
public final class VanillaImport {

    public static final String META_KEY = "vanilla-import";
    /** One vanilla play-time tick in milliseconds. */
    static final long MILLIS_PER_TICK = 50;

    /** What is imported for one player. */
    public record Entry(PlayerRecord record, long playMillis) {
    }

    private final Logger logger;

    public VanillaImport(final Logger logger) {
        this.logger = logger;
    }

    /** Reads the players' vanilla data. One player that can't be read doesn't stop the rest. */
    public List<Entry> collect(final OfflinePlayer[] players, final long now) {
        final List<Entry> out = new ArrayList<>();
        for (final OfflinePlayer player : players) {
            try {
                if (!player.hasPlayedBefore() && !player.isOnline()) {
                    continue;
                }
                final String name = player.getName() == null ? player.getUniqueId().toString().substring(0, 8) : player.getName();
                long lastSeen = player.getLastSeen();
                long firstSeen = player.getFirstPlayed();
                if (firstSeen <= 0 || firstSeen > now) {
                    firstSeen = lastSeen > 0 && lastSeen <= now ? lastSeen : now;
                }
                if (lastSeen <= 0 || lastSeen > now) {
                    lastSeen = firstSeen;
                }
                long ticks;
                try {
                    ticks = Math.max(0, player.getStatistic(Statistic.PLAY_ONE_MINUTE));
                } catch (final RuntimeException e) {
                    // Their stats file can't be read: still import who they are, just without playtime.
                    this.logger.warn("Could not read the vanilla playtime of " + name + " (" + player.getUniqueId() + "): " + e.getMessage());
                    ticks = 0;
                }
                final PlayerRecord record = new PlayerRecord(player.getUniqueId(), name, firstSeen, Math.max(firstSeen, lastSeen),
                    PlayerRecord.NO_DAY);
                out.add(new Entry(record, ticks * MILLIS_PER_TICK));
            } catch (final RuntimeException e) {
                this.logger.warn("Skipping " + player.getUniqueId() + " in the vanilla import: " + e.getMessage());
            }
        }
        return out;
    }

    /**
     * Imports if it never ran and the storage is empty. Returns how many players were imported
     * (0 when nothing was done).
     */
    public int runIfNeeded(final StorageManager storage, final boolean enabled, final OfflinePlayer[] players, final long now) {
        if (!enabled || !storage.writable()) {
            return 0;
        }
        final StorageBackend backend = storage.backend();
        try {
            final Optional<String> done = backend.meta(META_KEY).join();
            if (done.isPresent()) {
                return 0;
            }
            if (backend.players().count().join() > 0) {
                backend.setMeta(META_KEY, "skipped " + Instant.ofEpochMilli(now) + ": the storage already had players").join();
                return 0;
            }
            final List<Entry> entries = this.collect(players, now);
            final List<PlayerRecord> records = new ArrayList<>();
            final List<StatDelta> deltas = new ArrayList<>();
            for (final Entry entry : entries) {
                records.add(entry.record());
                if (entry.playMillis() > 0) {
                    deltas.add(new StatDelta(entry.record().id(), StatKeys.PLAYTIME_ACTIVE, 0, entry.playMillis(), false));
                }
            }
            final int inserted = records.isEmpty() ? 0 : backend.players().insertMissing(records).join();
            if (!deltas.isEmpty()) {
                backend.stats().add(deltas).join();
            }
            backend.setMeta(META_KEY, Instant.ofEpochMilli(now) + ": " + inserted + " players").join();
            if (inserted > 0) {
                this.logger.info("Imported the vanilla playtime of " + inserted + " players.");
            }
            return inserted;
        } catch (final RuntimeException e) {
            // Players are written first: if they were, the next start sees a non-empty storage and never imports twice.
            this.logger.error("The vanilla import failed: " + StorageException.reason(e) + ". If no player was imported yet, it runs"
                + " again on the next start; otherwise it doesn't (it never imports twice).", e);
            return 0;
        }
    }
}
