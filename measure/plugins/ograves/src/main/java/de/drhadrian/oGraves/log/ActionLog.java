package de.drhadrian.oGraves.log;

import de.drhadrian.oGraves.grave.BlockPos;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The action log files: {@code logs/YYYY-MM-DD.log}, one line per action in the format shared by
 * all o-plugins:
 *
 * <pre>
 * 2026-10-31T23:10:04+01:00 oGraves GRAVE_LOOTED actor=Alex uuid=… world=world x=120 y=64 z=-33 grave=… owner=Steve owner-uuid=… kind=trusted items="16x minecraft:oak_log" xp=0
 * </pre>
 *
 * Actions can be logged from any thread: the line is built right away (with the time of the
 * action) and written by one background thread, in order. A failing write never stops the action.
 */
public final class ActionLog {

    /** The actor of everything no player did (console, command blocks, automatic clean-ups). */
    public static final String AUTOMATIC = "#oGraves";
    private static final String PLUGIN = "oGraves";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern FILE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.log");
    private static final Pattern PLAIN = Pattern.compile("[^\\s\"=\\\\]+");
    private static final int MAX_TEXT = 100;
    private static final long WARN_EVERY_MS = 10 * 60 * 1000L;

    private final Path folder;
    private final ZoneId zone;
    private final Logger logger;
    private final Function<UUID, @Nullable String> worldNames;
    private final ExecutorService writer;
    private final AtomicLong lastWarning = new AtomicLong();
    private volatile boolean enabled;
    // Only used on the writer thread.
    private @Nullable LocalDate openDay;
    private @Nullable BufferedWriter out;

    /**
     * @param folder     where the daily files go ({@code plugins/oGraves/logs})
     * @param worldNames world name by id; null when the world isn't loaded (the id is logged then)
     */
    public ActionLog(final Path folder, final ZoneId zone, final Logger logger, final Function<UUID, @Nullable String> worldNames) {
        this.folder = folder;
        this.zone = zone;
        this.logger = logger;
        this.worldNames = worldNames;
        this.writer = Executors.newSingleThreadExecutor(r -> {
            final Thread thread = new Thread(r, "oGraves action log");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** {@code logging.files}; turning it off stops new lines only. */
    public void enabled(final boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return this.enabled;
    }

    /** The name logged for {@code sender}: the player, or {@link #AUTOMATIC}. */
    public static String actorName(final CommandSender sender) {
        return sender instanceof final Player player ? player.getName() : AUTOMATIC;
    }

    /** Starts a line for {@code action} (upper case with underscores) done by {@code sender}. */
    public Entry entry(final String action, final CommandSender sender) {
        return sender instanceof final Player player
            ? new Entry(action, player.getName(), player.getUniqueId())
            : new Entry(action, AUTOMATIC, null);
    }

    /** Starts a line for an action nobody in particular did. */
    public Entry automatic(final String action) {
        return new Entry(action, AUTOMATIC, null);
    }

    /** One line, built with the time it was started. Call {@link #write()} once it is complete. */
    public final class Entry {

        private final Instant time = Instant.now();
        private final String action;
        private final String actor;
        private final @Nullable UUID actorId;
        private @Nullable BlockPos at;
        private final Map<String, String> fields = new LinkedHashMap<>();

        private Entry(final String action, final String actor, final @Nullable UUID actorId) {
            this.action = action;
            this.actor = actor;
            this.actorId = actorId;
        }

        /** Where it happened. */
        public Entry at(final BlockPos pos) {
            this.at = pos;
            return this;
        }

        /** A plain value (ids, numbers, names). */
        public Entry with(final String key, final @Nullable Object value) {
            if (value != null) {
                this.fields.put(key, String.valueOf(value));
            }
            return this;
        }

        /** Another player involved, e.g. {@code owner=Alex owner-uuid=…}. */
        public Entry player(final String role, final String name, final @Nullable UUID id) {
            this.fields.put(role, name);
            if (id != null) {
                this.fields.put(role + "-uuid", id.toString());
            }
            return this;
        }

        /** An item summary: {@code 16x minecraft:oak_log}. */
        public Entry items(final String key, final int amount, final @Nullable ItemStack item) {
            this.fields.put(key, item == null ? amount + "x ?" : amount + "x " + item.getType().getKey());
            return this;
        }

        /** Several stacks, added up per item: {@code 64x minecraft:oak_log, 3x minecraft:diamond}. */
        public Entry items(final String key, final List<ItemStack> stacks) {
            final Map<String, Integer> amounts = new LinkedHashMap<>();
            for (final ItemStack stack : stacks) {
                if (stack != null && !stack.isEmpty()) {
                    amounts.merge(stack.getType().getKey().toString(), stack.getAmount(), Integer::sum);
                }
            }
            final List<String> parts = new ArrayList<>();
            amounts.forEach((name, amount) -> parts.add(amount + "x " + name));
            this.fields.put(key, parts.isEmpty() ? "nothing" : String.join(", ", parts));
            return this;
        }

        /** Player-written text, cut to 100 characters. */
        public Entry text(final String key, final @Nullable String value) {
            if (value != null) {
                this.fields.put(key, value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value);
            }
            return this;
        }

        /** The finished line, without a line break. */
        public String line() {
            final StringBuilder b = new StringBuilder(160);
            b.append(TIME.format(ZonedDateTime.ofInstant(this.time.truncatedTo(ChronoUnit.SECONDS), ActionLog.this.zone)))
                .append(' ').append(PLUGIN).append(' ').append(this.action);
            append(b, "actor", this.actor);
            if (this.actorId != null) {
                append(b, "uuid", this.actorId.toString());
            }
            if (this.at != null) {
                final String world = ActionLog.this.worldNames.apply(this.at.world());
                append(b, "world", world == null ? this.at.world().toString() : world);
                append(b, "x", Integer.toString(this.at.x()));
                append(b, "y", Integer.toString(this.at.y()));
                append(b, "z", Integer.toString(this.at.z()));
            }
            this.fields.forEach((key, value) -> append(b, key, value));
            return b.toString();
        }

        /** Hands the line to the writer (nothing happens while {@code logging.files} is off). */
        public void write() {
            if (!ActionLog.this.enabled) {
                return;
            }
            final String line = this.line();
            final LocalDate day = LocalDate.ofInstant(this.time, ActionLog.this.zone);
            try {
                ActionLog.this.writer.execute(() -> ActionLog.this.append(day, line));
            } catch (final RejectedExecutionException e) {
                ActionLog.this.logger.warn("The action log is closed, not written: " + line);
            }
        }
    }

    /** {@code key=value}, quoted when the value has spaces, quotes or {@code =}; line breaks become spaces. */
    static void append(final StringBuilder b, final String key, final String value) {
        final String flat = value.replace('\r', ' ').replace('\n', ' ');
        b.append(' ').append(key).append('=');
        if (!flat.isEmpty() && PLAIN.matcher(flat).matches()) {
            b.append(flat);
            return;
        }
        b.append('"');
        for (int i = 0; i < flat.length(); i++) {
            final char c = flat.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\');
            }
            b.append(c);
        }
        b.append('"');
    }

    // ------------------------------------------------------------------ writer thread

    private void append(final LocalDate day, final String line) {
        try {
            if (this.out == null || !day.equals(this.openDay)) {
                this.closeFile();
                Files.createDirectories(this.folder);
                this.out = Files.newBufferedWriter(this.folder.resolve(day + ".log"), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
                this.openDay = day;
            }
            this.out.write(line);
            this.out.newLine();
            this.out.flush();
        } catch (final IOException | RuntimeException e) {
            this.closeFile();
            this.warn("Could not write to the action log " + this.folder.resolve(day + ".log") + ": " + e.getMessage()
                + ". The action itself was done. Lost line: " + line);
        }
    }

    private void closeFile() {
        if (this.out != null) {
            try {
                this.out.close();
            } catch (final IOException ignored) {
                // nothing more to save
            }
        }
        this.out = null;
        this.openDay = null;
    }

    private void warn(final String message) {
        final long now = System.currentTimeMillis();
        final long last = this.lastWarning.get();
        if (now - last >= WARN_EVERY_MS && this.lastWarning.compareAndSet(last, now)) {
            this.logger.warn(message + " (further warnings like this are held back for ten minutes)");
        }
    }

    /**
     * Deletes the daily files from before {@code today - keepDays} (only files named
     * {@code YYYY-MM-DD.log} in the log folder). Runs on the writer thread; returns how many.
     */
    public java.util.concurrent.CompletableFuture<Integer> deleteOlderThan(final int keepDays) {
        final java.util.concurrent.CompletableFuture<Integer> result = new java.util.concurrent.CompletableFuture<>();
        try {
            this.writer.execute(() -> {
                try {
                    result.complete(this.deleteFiles(LocalDate.now(this.zone).minusDays(keepDays)));
                } catch (final IOException | RuntimeException e) {
                    this.logger.warn("Could not delete old action log files in " + this.folder + ": " + e.getMessage());
                    result.complete(0);
                }
            });
        } catch (final RejectedExecutionException e) {
            result.complete(0);
        }
        return result;
    }

    private int deleteFiles(final LocalDate firstKept) throws IOException {
        if (!Files.isDirectory(this.folder)) {
            return 0;
        }
        int deleted = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(this.folder)) {
            for (final Path file : files) {
                final var match = FILE.matcher(file.getFileName().toString());
                if (!match.matches() || !Files.isRegularFile(file)) {
                    continue;
                }
                final LocalDate day;
                try {
                    day = LocalDate.parse(match.group(1));
                } catch (final DateTimeParseException e) {
                    continue;
                }
                if (day.isBefore(firstKept)) {
                    if (day.equals(this.openDay)) {
                        this.closeFile();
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
        } catch (final RejectedExecutionException ignored) {
            // already closed
        }
        this.writer.shutdown();
        try {
            if (!this.writer.awaitTermination(5, TimeUnit.SECONDS)) {
                this.logger.warn("The action log took too long to finish writing; some lines may be missing.");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
