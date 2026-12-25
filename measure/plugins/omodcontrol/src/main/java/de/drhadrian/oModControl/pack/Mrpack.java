package de.drhadrian.oModControl.pack;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import de.drhadrian.oModControl.storage.PackFileRecord;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Writes and reads Modrinth modpacks (https://docs.modrinth.com/modpacks/format): a zip with
 * {@value #INDEX} at its root. Files are only downloads (no overrides); every one carries both
 * hashes, its size and an https link to a host Modrinth accepts in uploaded packs.
 */
public final class Mrpack {

    public static final String INDEX = "modrinth.index.json";
    /** Hosts Modrinth accepts downloads from in uploaded packs. */
    public static final Set<String> HOSTS = Set.of("cdn.modrinth.com", "github.com", "raw.githubusercontent.com", "gitlab.com");
    /** The largest index that is read (an import is refused above it). */
    static final int MAX_INDEX = 8 * 1024 * 1024;
    static final int MAX_FILES = 2_000;

    private Mrpack() {
    }

    /** A pack that can't be written, or a file that isn't a usable pack; the message says why. */
    public static final class PackException extends Exception {
        public PackException(final String message) {
            super(message);
        }

        public PackException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /** What a pack says about itself. */
    public record Header(String name, String summary, String versionId, String minecraft, String fabricLoader) {
    }

    /**
     * One file in a pack's index.
     *
     * @param client {@code required}, {@code optional} or {@code unsupported} (missing counts as required)
     */
    public record IndexFile(String path, String sha1, String sha512, List<String> downloads, long size, String client) {
    }

    /** A pack read from a file: its header, its files, and the names of overrides it carries (which aren't imported). */
    public record Read(Header header, List<IndexFile> files, List<String> overrides) {
    }

    // ================================================================== writing

    /** The pack as a zip. Throws when a file can't be part of a pack uploaded to Modrinth. */
    public static byte[] write(final Header header, final List<PackFileRecord> files) throws PackException {
        if (header.fabricLoader().isEmpty()) {
            throw new PackException("pack.fabric-loader isn't set in config.yml");
        }
        if (header.minecraft().isEmpty() || header.versionId().isEmpty() || header.name().isEmpty()) {
            throw new PackException("the pack needs a name, a version and a Minecraft version");
        }
        final List<String> problems = new ArrayList<>();
        final JsonArray list = new JsonArray();
        for (final PackFileRecord file : files.stream().sorted((a, b) -> pathOf(a).compareTo(pathOf(b))).toList()) {
            final String path = pathOf(file);
            final String why = problem(path, file.url());
            if (why != null) {
                problems.add(file.name() + ": " + why);
                continue;
            }
            final JsonObject entry = new JsonObject();
            entry.addProperty("path", path);
            final JsonObject hashes = new JsonObject();
            hashes.addProperty("sha1", file.sha1());
            hashes.addProperty("sha512", file.sha512());
            entry.add("hashes", hashes);
            final JsonObject env = new JsonObject();
            env.addProperty("client", file.client());
            // The pack is for players; a dedicated server doesn't load client mods from it.
            env.addProperty("server", "unsupported");
            entry.add("env", env);
            final JsonArray downloads = new JsonArray();
            downloads.add(file.url());
            entry.add("downloads", downloads);
            entry.addProperty("fileSize", file.size());
            list.add(entry);
        }
        if (!problems.isEmpty()) {
            throw new PackException(String.join("; ", problems));
        }
        final JsonObject index = new JsonObject();
        index.addProperty("formatVersion", 1);
        index.addProperty("game", "minecraft");
        index.addProperty("versionId", header.versionId());
        index.addProperty("name", header.name());
        if (!header.summary().isEmpty()) {
            index.addProperty("summary", header.summary());
        }
        index.add("files", list);
        final JsonObject dependencies = new JsonObject();
        dependencies.addProperty("minecraft", header.minecraft());
        dependencies.addProperty("fabric-loader", header.fabricLoader());
        index.add("dependencies", dependencies);
        final byte[] json = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(index).getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            final ZipEntry entry = new ZipEntry(INDEX);
            entry.setTime(0); // the same contents give the same bytes
            zip.putNextEntry(entry);
            zip.write(json);
            zip.closeEntry();
        } catch (final IOException e) {
            throw new PackException("could not write the pack: " + e.getMessage(), e);
        }
        return out.toByteArray();
    }

    /** Where a file goes in the instance. */
    public static String pathOf(final PackFileRecord file) {
        return file.folder() + "/" + file.fileName();
    }

    /** Why a path or download link can't be in a pack, or null when it can. */
    static @Nullable String problem(final String path, final String url) {
        if (!safePath(path)) {
            return "the path " + path + " isn't allowed";
        }
        final URI uri;
        try {
            uri = new URI(url);
        } catch (final URISyntaxException e) {
            return "the download link isn't a valid URL";
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || !HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
            return "the download isn't on " + String.join(", ", HOSTS.stream().sorted().toList());
        }
        return null;
    }

    /** Relative, no {@code ..}, no drive or root, only ordinary characters (the format's security rules). */
    static boolean safePath(final String path) {
        if (path.isEmpty() || path.length() > 255 || path.startsWith("/") || path.startsWith("\\") || path.matches("^[A-Za-z]:.*")) {
            return false;
        }
        for (final String part : path.split("[/\\\\]", -1)) {
            if (part.isEmpty() || part.equals("..") || part.equals(".")) {
                return false;
            }
        }
        return path.chars().noneMatch(c -> c < 0x20 || c == 0x7f || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|');
    }

    // ================================================================== reading

    /** Reads a pack's index from the zip. Throws when it isn't a usable Minecraft modpack. */
    public static Read read(final InputStream in) throws PackException {
        byte[] index = null;
        final List<String> overrides = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(in, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.getName().equals(INDEX)) {
                    final byte[] data = zip.readNBytes(MAX_INDEX + 1);
                    if (data.length > MAX_INDEX) {
                        throw new PackException(INDEX + " is too large");
                    }
                    index = data;
                } else if (!entry.isDirectory() && (entry.getName().startsWith("overrides/") || entry.getName().startsWith("client-overrides/"))) {
                    if (overrides.size() < 1_000) {
                        overrides.add(entry.getName());
                    }
                }
            }
        } catch (final IOException | IllegalArgumentException e) {
            throw new PackException("the file isn't a readable zip: " + e.getMessage(), e);
        }
        if (index == null) {
            throw new PackException("the file has no " + INDEX + ", it isn't a Modrinth modpack");
        }
        return parse(new String(index, StandardCharsets.UTF_8), overrides);
    }

    static Read parse(final String json, final List<String> overrides) throws PackException {
        final JsonObject root;
        try {
            final JsonElement element = JsonParser.parseString(json);
            if (!element.isJsonObject()) {
                throw new PackException(INDEX + " isn't a JSON object");
            }
            root = element.getAsJsonObject();
        } catch (final JsonParseException e) {
            throw new PackException(INDEX + " isn't valid JSON", e);
        }
        if (number(root, "formatVersion") != 1) {
            throw new PackException("format version " + text(root, "formatVersion") + " isn't supported, only 1");
        }
        if (!"minecraft".equals(text(root, "game"))) {
            throw new PackException("the pack isn't for Minecraft");
        }
        final JsonObject deps = root.has("dependencies") && root.get("dependencies").isJsonObject() ? root.getAsJsonObject("dependencies")
            : new JsonObject();
        final Header header = new Header(text(root, "name"), text(root, "summary"), text(root, "versionId"), text(deps, "minecraft"),
            text(deps, "fabric-loader"));
        final List<IndexFile> files = new ArrayList<>();
        final JsonElement list = root.get("files");
        if (list == null || !list.isJsonArray()) {
            throw new PackException(INDEX + " has no file list");
        }
        if (list.getAsJsonArray().size() > MAX_FILES) {
            throw new PackException("the pack has more than " + MAX_FILES + " files");
        }
        for (final JsonElement element : list.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            final JsonObject f = element.getAsJsonObject();
            final String path = text(f, "path");
            final JsonObject hashes = f.has("hashes") && f.get("hashes").isJsonObject() ? f.getAsJsonObject("hashes") : new JsonObject();
            final String sha1 = text(hashes, "sha1").toLowerCase(Locale.ROOT);
            final String sha512 = text(hashes, "sha512").toLowerCase(Locale.ROOT);
            if (!safePath(path) || !sha512.matches("[0-9a-f]{128}")) {
                continue; // unsafe or unusable entries are left out
            }
            final List<String> downloads = new ArrayList<>();
            if (f.has("downloads") && f.get("downloads").isJsonArray()) {
                for (final JsonElement d : f.getAsJsonArray("downloads")) {
                    if (d.isJsonPrimitive()) {
                        downloads.add(d.getAsString());
                    }
                }
            }
            final JsonObject env = f.has("env") && f.get("env").isJsonObject() ? f.getAsJsonObject("env") : new JsonObject();
            final String client = text(env, "client");
            files.add(new IndexFile(path, sha1, sha512, downloads, Math.max(0, number(f, "fileSize")),
                client.equals("optional") || client.equals("unsupported") ? client : "required"));
        }
        return new Read(header, files, List.copyOf(overrides));
    }

    private static String text(final JsonObject o, final String key) {
        final JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    private static long number(final JsonObject o, final String key) {
        final JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsLong() : -1;
        } catch (final NumberFormatException ex) {
            return -1;
        }
    }

    /** The pack file name for a pack name and version: {@code server-modpack-1.0.3.mrpack}. */
    public static String fileName(final String name, final String version) {
        final String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        return (slug.isEmpty() ? "modpack" : slug) + "-" + version.replaceAll("[^0-9A-Za-z.+-]", "") + ".mrpack";
    }

}
