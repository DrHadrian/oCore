package de.drhadrian.oModControl.storage;

/**
 * One file of the server's modpack: a Modrinth project at an exact version.
 *
 * @param project       Modrinth project id
 * @param name          the project's title
 * @param folder        where it goes in the instance: {@code mods}, {@code resourcepacks} or {@code shaderpacks}
 * @param version       Modrinth version id
 * @param versionNumber the version number shown to people
 * @param fileName      the file name
 * @param url           where it is downloaded from
 * @param sha1          lower-case hex SHA-1 (the .mrpack format needs both hashes)
 * @param sha512        lower-case hex SHA-512
 * @param size          file size in bytes
 * @param client        {@code required} or {@code optional} for players
 * @param pinned        kept at this version by {@code update all}
 * @param published     when the version was published (epoch ms)
 */
public record PackFileRecord(String project, String name, String folder, String version, String versionNumber, String fileName, String url,
                             String sha1, String sha512, long size, String client, boolean pinned, long published) {

    public static final String REQUIRED = "required";
    public static final String OPTIONAL = "optional";

    public PackFileRecord {
        if (!sha512.matches("[0-9a-f]{128}") || !sha1.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("a pack file needs its SHA-1 and SHA-512: " + project);
        }
        if (!REQUIRED.equals(client) && !OPTIONAL.equals(client)) {
            throw new IllegalArgumentException("client is required or optional: " + client);
        }
        if (!folder.equals("mods") && !folder.equals("resourcepacks") && !folder.equals("shaderpacks")) {
            throw new IllegalArgumentException("unknown pack folder " + folder);
        }
        name = name.length() > 128 ? name.substring(0, 128) : name;
    }

    public PackFileRecord withPinned(final boolean pin) {
        return new PackFileRecord(this.project, this.name, this.folder, this.version, this.versionNumber, this.fileName, this.url, this.sha1,
            this.sha512, this.size, this.client, pin, this.published);
    }

    public PackFileRecord withClient(final String side) {
        return new PackFileRecord(this.project, this.name, this.folder, this.version, this.versionNumber, this.fileName, this.url, this.sha1,
            this.sha512, this.size, side, this.pinned, this.published);
    }

    /** The folder a Modrinth project type's files go to. */
    public static String folderOf(final String projectType) {
        return switch (projectType) {
            case "resourcepack" -> "resourcepacks";
            case "shader" -> "shaderpacks";
            default -> "mods";
        };
    }
}
