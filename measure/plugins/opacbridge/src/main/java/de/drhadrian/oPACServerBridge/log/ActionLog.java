package de.drhadrian.oPACServerBridge.log;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * The action log files: {@code logs/YYYY-MM-DD.log}, one line per action in the format shared by all o-plugins
 * (o-plugin-logging):
 *
 * <pre>
 * 2026-12-12T13:52:04+01:00 OPACServerBridge CLAIM actor=Steve uuid=… owner=Steve owner-uuid=… dimension=minecraft:overworld from=10,-4 to=12,-2 chunks=9
 * </pre>
 *
 * Lines can be handed in from any thread: they are built right away (with the time of the action) and written by one
 * background thread, in order. A failing write never stops the action.
 */
public final class ActionLog {

    /** The actor of everything no player did (console, RCON, command blocks). */
    public static final String AUTOMATIC = "#OPACServerBridge";
    private static final String PLUGIN = "OPACServerBridge";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern FILE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.log");
    private static final Pattern PLAIN = Pattern.compile("[^\\s\"=\\\\]+");
    private static final long WARN_EVERY_MS = 10 * 60 * 1000L;

    private final Path folder;
    private final ZoneId zone;
    private final Logger logger;
    private final ExecutorService writer;
    private final AtomicLong lastWarning = new AtomicLong();
    private volatile boolean enabled;
    // Only used on the writer thread.
    private @Nullable LocalDate openDay;
    private @Nullable BufferedWriter out;

    /** @param folder where the daily files go ({@code plugins/OPACServerBridge/logs}) */
    public ActionLog(Path folder, ZoneId zone, Logger logger) {
        this.folder = folder;
        this.zone = zone;
        this.logger = logger;
        this.writer = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "OPACServerBridge action log");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** {@code logging.files}; turning it off stops new lines only. */
    public void enabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return this.enabled;
    }

    /** Hands the entry's line to the writer (nothing happens while {@code logging.files} is off). */
    public void write(HistoryEntry entry) {
        if (!this.enabled) {
            return;
        }
        String line = line(entry, this.zone);
        LocalDate day = LocalDate.ofInstant(Instant.ofEpochMilli(entry.time()), this.zone);
        try {
            this.writer.execute(() -> append(day, line));
        } catch (RejectedExecutionException e) {
            this.logger.warn("The action log is closed, not written: " + line);
        }
    }

    /** The line for one entry, without a line break. */
    public static String line(HistoryEntry e, ZoneId zone) {
        StringBuilder b = new StringBuilder(160);
        b.append(TIME.format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(e.time()).truncatedTo(ChronoUnit.SECONDS), zone)))
                .append(' ').append(PLUGIN).append(' ').append(e.action());
        append(b, "actor", e.actor());
        if (e.actorId() != null) {
            append(b, "uuid", e.actorId().toString());
        }
        if (e.ownerId() != null) {
            append(b, "owner", e.ownerName() == null ? "?" : e.ownerName());
            append(b, "owner-uuid", e.ownerId().toString());
        }
        if (e.dimension() != null) {
            append(b, "dimension", e.dimension());
            if (e.hasArea()) {
                append(b, "from", e.minX() + "," + e.minZ());
                append(b, "to", e.maxX() + "," + e.maxZ());
            }
        }
        if (e.chunks() > 0) {
            append(b, "chunks", Integer.toString(e.chunks()));
        }
        if (e.detail() != null) {
            append(b, detailKey(e.action()), e.detail());
        }
        return b.toString();
    }

    private static String detailKey(String action) {
        return switch (action) {
            case HistoryEntry.COLOR_CHANGED -> "color";
            case HistoryEntry.TITLE_CHANGED -> "title";
            case HistoryEntry.ACTING_AS -> "now-for";
            case HistoryEntry.STORAGE_MIGRATED, HistoryEntry.STORAGE_SWITCHED -> "storage";
            default -> "detail";
        };
    }

    /** {@code key=value}, quoted when the value is empty or has spaces, quotes or {@code =}; line breaks become spaces. */
    static void append(StringBuilder b, String key, String value) {
        String flat = value.replace('\r', ' ').replace('\n', ' ');
        b.append(' ').append(key).append('=');
        if (!flat.isEmpty() && PLAIN.matcher(flat).matches()) {
            b.append(flat);
            return;
        }
        b.append('"');
        for (int i = 0; i < flat.length(); i++) {
            char c = flat.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\');
            }
            b.append(c);
        }
        b.append('"');
    }

    // ------------------------------------------------------------------ writer thread

    private void append(LocalDate day, String line) {
        try {
            if (this.out == null || !day.equals(this.openDay)) {
                closeFile();
                Files.createDirectories(this.folder);
                this.out = Files.newBufferedWriter(this.folder.resolve(day + ".log"), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
                this.openDay = day;
            }
            this.out.write(line);
            this.out.newLine();
            this.out.flush();
        } catch (IOException | RuntimeException e) {
            closeFile();
            warn("Could not write to the action log " + this.folder.resolve(day + ".log") + ": " + e.getMessage()
                    + ". The action itself was done. Lost line: " + line);
        }
    }

    private void closeFile() {
        if (this.out != null) {
            try {
                this.out.close();
            } catch (IOException ignored) {
                // nothing more to save
            }
        }
        this.out = null;
        this.openDay = null;
    }

    private void warn(String message) {
        long now = System.currentTimeMillis();
        long last = this.lastWarning.get();
        if (now - last >= WARN_EVERY_MS && this.lastWarning.compareAndSet(last, now)) {
            this.logger.warn(message + " (further warnings like this are held back for ten minutes)");
        }
    }

    /**
     * Deletes the daily files from before {@code today - keepDays} (only files named {@code YYYY-MM-DD.log} in the
     * log folder). Runs on the writer thread; completes with how many.
     */
    public CompletableFuture<Integer> deleteOlderThan(int keepDays) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        try {
            this.writer.execute(() -> {
                try {
                    result.complete(deleteFiles(LocalDate.now(this.zone).minusDays(keepDays)));
                } catch (IOException | RuntimeException e) {
                    this.logger.warn("Could not delete old action log files in " + this.folder + ": " + e.getMessage());
                    result.complete(0);
                }
            });
        } catch (RejectedExecutionException e) {
            result.complete(0);
        }
        return result;
    }

    private int deleteFiles(LocalDate firstKept) throws IOException {
        if (!Files.isDirectory(this.folder)) {
            return 0;
        }
        int deleted = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(this.folder)) {
            for (Path file : files) {
                var match = FILE.matcher(file.getFileName().toString());
                if (!match.matches() || !Files.isRegularFile(file)) {
                    continue;
                }
                LocalDate day;
                try {
                    day = LocalDate.parse(match.group(1));
                } catch (DateTimeParseException e) {
                    continue;
                }
                if (day.isBefore(firstKept)) {
                    if (day.equals(this.openDay)) {
                        closeFile();
                    }
                    Files.delete(file);
                    deleted++;
                }
            }
        }
        return deleted;
    }

    /** Writes what is queued and closes the file; on disable. */
    public void close() {
        try {
            this.writer.execute(this::closeFile); // after every queued line
        } catch (RejectedExecutionException ignored) {
            // already closed
        }
        this.writer.shutdown();
        try {
            if (!this.writer.awaitTermination(5, TimeUnit.SECONDS)) {
                this.logger.warn("The action log took too long to finish writing; some lines may be missing.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
