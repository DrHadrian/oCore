package de.drhadrian.oModControl.log;

import de.drhadrian.oModControl.storage.HistoryRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.ZoneId;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Logs staff actions once, after they succeeded: one line in today's log file and one entry in the
 * history, each switchable in config.yml. Failures never undo the action.
 */
public final class ActionLog {

    private final LogFiles files;
    private final StorageManager storage;
    private final ZoneId zone;
    private final LongSupplier clock;
    private final Logger logger;
    private volatile LogSettings settings;

    public ActionLog(final LogFiles files, final StorageManager storage, final LogSettings settings, final ZoneId zone, final LongSupplier clock,
                     final Logger logger) {
        this.files = files;
        this.storage = storage;
        this.settings = settings;
        this.zone = zone;
        this.clock = clock;
        this.logger = logger;
    }

    public LogSettings settings() {
        return this.settings;
    }

    public void settings(final LogSettings newSettings) {
        this.settings = newSettings;
    }

    public LogFiles files() {
        return this.files;
    }

    /**
     * Logs an action.
     *
     * @param action  upper case with underscores, listed in the README
     * @param actor   who did it
     * @param target  the player it was about, or null
     * @param details the rest, see {@link LogLine#details}
     */
    public void log(final String action, final Actor actor, final @Nullable Actor target, final Map<String, String> details) {
        final long now = this.clock.getAsLong();
        final LogSettings current = this.settings;
        if (current.files()) {
            this.files.write(now, LogLine.format(now, this.zone, action, actor, target, details));
        }
        if (current.history() && this.storage.writable()) {
            final HistoryRecord record = new HistoryRecord(LogLine.newId(), now, action, actor.name(), actor.id(),
                target == null ? "" : target.name(), target == null ? null : target.id(), LogLine.detailsText(details));
            this.storage.table(RecordType.HISTORY).put(record).exceptionally(error -> {
                this.logger.warn("Could not save " + action + " to the history: " + StorageException.reason(error));
                return null;
            });
        }
    }

    /** Deletes log files and history entries older than {@code keep-days} (startup and once a day). */
    public void prune() {
        final int keepDays = this.settings.keepDays();
        if (keepDays <= 0) {
            return;
        }
        final long now = this.clock.getAsLong();
        this.files.prune(keepDays, now);
        if (this.storage.writable()) {
            this.storage.table(RecordType.HISTORY).removeOlderThan("at", now - keepDays * 86_400_000L).whenComplete((removed, error) -> {
                if (error != null) {
                    this.logger.warn("Could not delete old history entries: " + StorageException.reason(error));
                } else if (removed > 0) {
                    this.logger.info("Deleted " + removed + " history entries older than " + keepDays + " days.");
                }
            });
        }
    }
}
