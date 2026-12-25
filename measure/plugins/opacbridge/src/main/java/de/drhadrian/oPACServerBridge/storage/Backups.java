package de.drhadrian.oPACServerBridge.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Names and places for the backups a migration makes of its target before overwriting it (as in oStats). */
final class Backups {
    /** For files and folders: {@code 20261213-224500}. */
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** For table names (letters, digits and _ only): {@code 20261213224500}. */
    private static final DateTimeFormatter TABLE_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private Backups() {
    }

    /** {@code backups/} in the data folder (the folder of {@code dataFile}), created if needed. */
    static Path folder(Path dataFile) throws IOException {
        Path parent = dataFile.toAbsolutePath().getParent();
        Path folder = (parent == null ? Path.of(".") : parent).resolve("backups");
        Files.createDirectories(folder);
        return folder;
    }

    /** A name in {@code folder} that doesn't exist yet: {@code <base>-<time><ext>}, with -2, -3 … if taken. */
    static Path freshName(Path folder, String base, String ext) {
        String stamp = LocalDateTime.now().format(FILE_STAMP);
        Path candidate = folder.resolve(base + "-" + stamp + ext);
        for (int n = 2; Files.exists(candidate); n++) {
            candidate = folder.resolve(base + "-" + stamp + "-" + n + ext);
        }
        return candidate;
    }

    /** The suffix for backup tables: {@code _bak_<time>}. */
    static String tableSuffix() {
        return "_bak_" + LocalDateTime.now().format(TABLE_STAMP);
    }
}
