package de.drhadrian.oModControl.log;

import org.slf4j.Logger;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Appends log lines to {@code logs/YYYY-MM-DD.log} (server time zone, UTF-8, a new file after
 * midnight) on one background thread, never on a game thread. A write that fails is a rate-limited
 * warning; the action itself stays done.
 */
public final class LogFiles {

    private final File folder;
    private final ZoneId zone;
    private final Logger logger;
    private final ExecutorService writer;
    private volatile long lastWarning;

    public LogFiles(final File folder, final ZoneId zone, final Logger logger) {
        this.folder = folder;
        this.zone = zone;
        this.logger = logger;
        this.writer = Executors.newSingleThreadExecutor(r -> {
            final Thread thread = new Thread(r, "oModControl-Log");
            thread.setDaemon(true);
            return thread;
        });
    }

    public File folder() {
        return this.folder;
    }

    /** The file a line written at {@code at} goes to. */
    public File fileFor(final long at) {
        return new File(this.folder, LocalDate.ofInstant(Instant.ofEpochMilli(at), this.zone) + ".log");
    }

    /** Queues a line. */
    public void write(final long at, final String line) {
        try {
            this.writer.execute(() -> {
                final File file = this.fileFor(at);
                try {
                    Files.createDirectories(this.folder.toPath());
                    try (BufferedWriter out = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND)) {
                        out.write(line);
                        out.write('\n');
                    }
                } catch (final IOException | RuntimeException e) {
                    this.warn("Could not write to " + file.getPath() + ": " + e.getMessage());
                }
            });
        } catch (final RejectedExecutionException e) {
            this.warn("The log file writer is closed, a line was not written: " + line);
        }
    }

    /** Deletes log files older than {@code keepDays} days (queued like a write). */
    public void prune(final int keepDays, final long now) {
        if (keepDays <= 0) {
            return;
        }
        final LocalDate oldestKept = LocalDate.ofInstant(Instant.ofEpochMilli(now), this.zone).minusDays(keepDays);
        try {
            this.writer.execute(() -> {
                final File[] files = this.folder.listFiles((dir, name) -> name.matches("\\d{4}-\\d{2}-\\d{2}\\.log"));
                if (files == null) {
                    return;
                }
                int deleted = 0;
                for (final File file : files) {
                    try {
                        final LocalDate day = LocalDate.parse(file.getName().substring(0, 10));
                        if (day.isBefore(oldestKept) && Files.deleteIfExists(file.toPath())) {
                            deleted++;
                        }
                    } catch (final DateTimeParseException | IOException e) {
                        this.warn("Could not delete the old log file " + file.getPath() + ": " + e.getMessage());
                    }
                }
                if (deleted > 0) {
                    this.logger.info("Deleted " + deleted + " log files older than " + keepDays + " days.");
                }
            });
        } catch (final RejectedExecutionException e) {
            // closed: the next start prunes
        }
    }

    /** Completes once everything queued before is written (tests). */
    public void flush() {
        try {
            this.writer.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (final Exception e) {
            this.warn("Waiting for the log file writer failed: " + e);
        }
    }

    /** Writes what is queued (up to 10 s), then stops. */
    public void close() {
        this.writer.shutdown();
        try {
            if (!this.writer.awaitTermination(10, TimeUnit.SECONDS)) {
                this.logger.warn("The log file writer did not finish in time; some lines may be missing.");
                this.writer.shutdownNow();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void warn(final String message) {
        final long now = System.currentTimeMillis();
        if (now - this.lastWarning > 60_000) {
            this.lastWarning = now;
            this.logger.warn(message);
        }
    }
}
