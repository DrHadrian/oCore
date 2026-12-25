package de.drhadrian.oModControl.storage;

import org.jspecify.annotations.Nullable;

/**
 * What Modrinth said about a file, by its SHA-512. Looked up once per file, ever.
 *
 * @param sha512        lower-case hex SHA-512
 * @param onModrinth    false: Modrinth doesn't know this file
 * @param project       Modrinth project id, or null when not on Modrinth
 * @param version       Modrinth version id, or null
 * @param versionNumber the version number shown to people, or ""
 * @param versionType   {@code release}, {@code beta}, {@code alpha}, or ""
 * @param published     when the version was published (epoch ms), 0 when unknown
 * @param modId         the mod id the first player reported for this file, or "" for packs
 * @param modVersion    the version that player's mod loader reported for it, or ""
 * @param fileName      the file name the first player reported
 * @param checked       when Modrinth was asked (epoch ms)
 */
public record FileRecord(String sha512, boolean onModrinth, @Nullable String project, @Nullable String version, String versionNumber,
                         String versionType, long published, String modId, String modVersion, String fileName, long checked) {

    /** Longest version number, mod id or file name that is stored (longer ones are cut). */
    public static final int MAX_TEXT = 128;

    public FileRecord {
        if (!sha512.matches("[0-9a-f]{128}")) {
            throw new IllegalArgumentException("not a SHA-512: " + sha512);
        }
        if (onModrinth && (project == null || version == null)) {
            throw new IllegalArgumentException("a Modrinth file needs its project and version");
        }
        versionNumber = cut(versionNumber);
        modId = cut(modId);
        modVersion = cut(modVersion);
        fileName = cut(fileName);
    }

    private static String cut(final String text) {
        return text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    }
}
