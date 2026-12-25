package de.drhadrian.oPACServerBridge.claims;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Plain-text persistence for {@link ClaimStore} (no external libraries). Format, tab separated:
 * <pre>
 * OPACBRIDGE-CLAIMS	1
 * O	&lt;uuid&gt;	&lt;RRGGBB&gt;	&lt;name&gt;	&lt;claim name&gt;
 * C	&lt;dimension&gt;	&lt;owner uuid&gt;	&lt;x:z,x:z,...&gt;
 * </pre>
 */
public final class ClaimStorage {
    private static final String HEADER = "OPACBRIDGE-CLAIMS";
    private static final int CHUNKS_PER_LINE = 1000;
    public static final int MAX_NAME = 32;
    public static final int MAX_CLAIM_NAME = 48;

    private ClaimStorage() {
    }

    /** Removes control characters (incl. tabs/newlines, which would break the format) and caps the length. */
    public static String sanitize(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length() && sb.length() < maxLength; i++) {
            char c = text.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        return sb.toString().strip();
    }

    public static String serialize(ClaimStore store) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER).append('\t').append(1).append('\n');
        for (UUID id : store.allOwnerIds()) {
            ClaimStore.Owner owner = store.owner(id);
            sb.append("O\t").append(id).append('\t')
                    .append(String.format("%06X", owner.color & 0xFFFFFF)).append('\t')
                    .append(sanitize(owner.name, MAX_NAME)).append('\t')
                    .append(sanitize(owner.claimName, MAX_CLAIM_NAME)).append('\n');
        }
        for (String dimension : store.dimensions()) {
            for (ClaimGroup group : store.groupsFor(dimension)) {
                long[] chunks = group.chunks();
                for (int start = 0; start < chunks.length; start += CHUNKS_PER_LINE) {
                    int end = Math.min(chunks.length, start + CHUNKS_PER_LINE);
                    sb.append("C\t").append(dimension).append('\t').append(group.owner()).append('\t');
                    for (int i = start; i < end; i++) {
                        if (i > start) {
                            sb.append(',');
                        }
                        sb.append(ChunkPos.x(chunks[i])).append(':').append(ChunkPos.z(chunks[i]));
                    }
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    /**
     * Loads text produced by {@link #serialize} into an (empty) store. Malformed lines are reported
     * through {@code warn} and skipped; everything else still loads. The store is clean afterwards.
     */
    public static void parse(String text, ClaimStore into, Consumer<String> warn) {
        String[] lines = text.split("\n", -1);
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            try {
                String[] p = line.split("\t", -1);
                switch (p[0]) {
                    case HEADER -> {
                        if (!"1".equals(p[1])) {
                            warn.accept("line " + lineNo + ": unsupported file version " + p[1]);
                        }
                    }
                    case "O" -> {
                        ClaimStore.Owner owner = new ClaimStore.Owner(p[3], Integer.parseInt(p[2], 16) & 0xFFFFFF);
                        owner.claimName = p.length > 4 ? p[4] : "";
                        into.putOwner(UUID.fromString(p[1]), owner);
                    }
                    case "C" -> {
                        String dimension = p[1];
                        UUID owner = UUID.fromString(p[2]);
                        if (!p[3].isEmpty()) {
                            for (String pair : p[3].split(",")) {
                                int colon = pair.indexOf(':');
                                into.claim(dimension, Integer.parseInt(pair.substring(0, colon)),
                                        Integer.parseInt(pair.substring(colon + 1)), owner);
                            }
                        }
                    }
                    default -> warn.accept("line " + lineNo + ": unknown record '" + p[0] + "'");
                }
            } catch (RuntimeException e) {
                warn.accept("line " + lineNo + ": skipped malformed line (" + e.getClass().getSimpleName() + ")");
            }
        }
        into.ensureOwnersForClaims();
        into.clearDirty();
    }

    public static void write(Path file, String text) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** Convenience for tests and tools. */
    public static List<String> parseWarnings(String text, ClaimStore into) {
        List<String> warnings = new java.util.ArrayList<>();
        parse(text, into, warnings::add);
        return warnings;
    }
}
