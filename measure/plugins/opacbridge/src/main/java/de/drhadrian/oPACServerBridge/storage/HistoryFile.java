package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.claims.ClaimStorage;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.log.HistoryQuery;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * The claim history of the YAML storage: {@code history.tsv} next to {@code claims.yml}, one entry per line, appended
 * (never rewritten for new entries, so it stays cheap however long it gets). Columns, separated by tabs:
 *
 * <pre>
 * created action actor actor_uuid owner_uuid owner_name dimension has_area min_x min_z max_x max_z chunks detail
 * </pre>
 *
 * A missing value is {@code \N}; a backslash in text is written as {@code \\} (entries never contain tabs or line
 * breaks). Lines that can't be read (e.g. the last one after a crash in the middle of a write) are skipped.
 * Not thread-safe on its own: {@link YamlBackend} calls it from its synchronized methods.
 */
final class HistoryFile {
    static final String HEADER = "# OPACServerBridge claim history v1";
    private static final String NULL = "\\N";
    private static final int COLUMNS = 14;

    private final Path file;

    HistoryFile(Path file) {
        this.file = file;
    }

    Path path() {
        return this.file;
    }

    void append(List<HistoryEntry> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }
        Path parent = this.file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        boolean fresh = !Files.exists(this.file) || Files.size(this.file) == 0;
        StringBuilder text = new StringBuilder();
        if (fresh) {
            text.append(HEADER).append('\n');
        }
        for (HistoryEntry entry : entries) {
            text.append(format(entry)).append('\n');
        }
        if (!fresh && !endsWithNewline(this.file)) {
            text.insert(0, '\n'); // a write cut off by a crash: never glue the next entry onto it
        }
        try (FileChannel channel = FileChannel.open(this.file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
             OutputStream out = Channels.newOutputStream(channel)) {
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            channel.force(true);
        }
    }

    private static boolean endsWithNewline(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return endsWithNewline(channel);
        }
    }

    private static boolean endsWithNewline(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size == 0) {
            return true;
        }
        java.nio.ByteBuffer last = java.nio.ByteBuffer.allocate(1);
        channel.read(last, size - 1);
        return last.get(0) == '\n';
    }

    /** Every readable entry, oldest first. */
    List<HistoryEntry> readAll() throws IOException {
        if (!Files.exists(this.file)) {
            return new ArrayList<>();
        }
        List<HistoryEntry> entries = new ArrayList<>();
        for (String line : Files.readAllLines(this.file, StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            HistoryEntry entry = parse(line);
            if (entry != null) {
                entries.add(entry);
            }
        }
        return entries;
    }

    List<HistoryEntry> find(HistoryQuery query, int offset, int limit) throws IOException {
        List<HistoryEntry> all = readAll();
        // newest first; entries with the same time keep their file order reversed (like ORDER BY created, id DESC)
        List<HistoryEntry> matching = new ArrayList<>();
        for (HistoryEntry entry : all) {
            if (query.matches(entry)) {
                matching.add(entry);
            }
        }
        Collections.reverse(matching);
        matching.sort((a, b) -> Long.compare(b.time(), a.time())); // stable: keeps the reversed file order on ties
        int from = Math.min(Math.max(0, offset), matching.size());
        int to = Math.min(from + Math.max(0, limit), matching.size());
        return new ArrayList<>(matching.subList(from, to));
    }

    /** Replaces the file with exactly these entries (atomically). */
    void replace(List<HistoryEntry> entries) throws IOException {
        StringBuilder text = new StringBuilder(HEADER).append('\n');
        for (HistoryEntry entry : entries) {
            text.append(format(entry)).append('\n');
        }
        ClaimStorage.write(this.file, text.toString());
    }

    int deleteBefore(long epochMillis) throws IOException {
        if (!Files.exists(this.file)) {
            return 0;
        }
        List<HistoryEntry> all = readAll();
        List<HistoryEntry> kept = new ArrayList<>(all.size());
        for (HistoryEntry entry : all) {
            if (entry.time() >= epochMillis) {
                kept.add(entry);
            }
        }
        int deleted = all.size() - kept.size();
        if (deleted > 0) {
            replace(kept);
        }
        return deleted;
    }

    // ------------------------------------------------------------------ one line

    static String format(HistoryEntry e) {
        return String.join("\t",
                Long.toString(e.time()), text(e.action()), text(e.actor()), uuid(e.actorId()), uuid(e.ownerId()),
                text(e.ownerName()), text(e.dimension()), e.hasArea() ? "1" : "0",
                Integer.toString(e.minX()), Integer.toString(e.minZ()), Integer.toString(e.maxX()),
                Integer.toString(e.maxZ()), Integer.toString(e.chunks()), text(e.detail()));
    }

    /** The entry of one line, or null if the line can't be read. */
    static HistoryEntry parse(String line) {
        String[] f = line.split("\t", -1);
        if (f.length != COLUMNS) {
            return null;
        }
        try {
            String action = untext(f[1]);
            String actor = untext(f[2]);
            if (action == null || actor == null) {
                return null;
            }
            return new HistoryEntry(Long.parseLong(f[0]), action, actor, unuuid(f[3]), unuuid(f[4]), untext(f[5]),
                    untext(f[6]), "1".equals(f[7]), Integer.parseInt(f[8]), Integer.parseInt(f[9]),
                    Integer.parseInt(f[10]), Integer.parseInt(f[11]), Integer.parseInt(f[12]), untext(f[13]));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(String value) {
        return value == null ? NULL : value.replace("\\", "\\\\");
    }

    private static String untext(String value) {
        if (NULL.equals(value)) {
            return null;
        }
        StringBuilder b = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length() && value.charAt(i + 1) == '\\') {
                i++;
            }
            b.append(c);
        }
        return b.toString();
    }

    private static String uuid(UUID id) {
        return id == null ? NULL : id.toString();
    }

    private static UUID unuuid(String value) {
        return NULL.equals(value) ? null : UUID.fromString(value);
    }
}
