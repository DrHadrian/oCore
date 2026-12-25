package de.drhadrian.oModControl.modrinth;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * The parts of Modrinth's API oModControl uses (https://docs.modrinth.com/api/):
 * <ul>
 *   <li>{@code POST /version_files}: which version a file belongs to, by SHA-512</li>
 *   <li>{@code GET /projects?ids=[...]}: project names</li>
 *   <li>{@code GET /project/{id}/version}: a project's versions, filtered by loader and game version</li>
 * </ul>
 * Lookups are split into batches of {@value #BATCH}. Futures complete on Java's HTTP threads; fields
 * Modrinth leaves out get empty defaults, answers that aren't JSON fail with a {@link ModrinthException}.
 */
public final class ModrinthClient {

    public static final int BATCH = 100;

    private final Http http;

    public ModrinthClient(final Http http) {
        this.http = http;
    }

    /** A file of a version; both hashes are lower-case hex ("" when Modrinth left one out). */
    public record VersionFile(String url, String fileName, String sha512, String sha1, boolean primary, long size) {
    }

    /**
     * A version of a project.
     *
     * @param published when it was published (epoch ms), 0 when Modrinth didn't say
     */
    public record Version(String id, String project, String versionNumber, String versionType, long published, List<String> gameVersions,
                          List<String> loaders, List<VersionFile> files) {

        public Version {
            gameVersions = List.copyOf(gameVersions);
            loaders = List.copyOf(loaders);
            files = List.copyOf(files);
        }

        /** The primary file, or the first one when none is marked (Modrinth's own rule); null without files. */
        public @Nullable VersionFile primaryFile() {
            return this.files.stream().filter(VersionFile::primary).findFirst().orElse(this.files.isEmpty() ? null : this.files.getFirst());
        }
    }

    /** A project's names. */
    public record Project(String id, String slug, String title, String type) {
    }

    // ------------------------------------------------------------------ calls

    /**
     * Which version each file belongs to. Hashes Modrinth doesn't know are simply missing from the
     * result; a request that fails fails the whole future.
     */
    public CompletableFuture<Map<String, Version>> versionsFromHashes(final Collection<String> sha512s) {
        final List<String> all = sha512s.stream().map(h -> h.toLowerCase(Locale.ROOT)).distinct().toList();
        final List<CompletableFuture<Map<String, Version>>> parts = new ArrayList<>();
        for (int i = 0; i < all.size(); i += BATCH) {
            final List<String> batch = all.subList(i, Math.min(all.size(), i + BATCH));
            final JsonObject body = new JsonObject();
            final JsonArray hashes = new JsonArray();
            batch.forEach(hashes::add);
            body.add("hashes", hashes);
            body.addProperty("algorithm", "sha512");
            parts.add(this.http.post("/version_files", body.toString()).thenApply(response -> {
                final JsonObject root = object(ok(response, "looking up files"), "looking up files");
                final Map<String, Version> out = new HashMap<>();
                for (final Map.Entry<String, JsonElement> e : root.entrySet()) {
                    if (e.getValue().isJsonObject()) {
                        out.put(e.getKey().toLowerCase(Locale.ROOT), version(e.getValue().getAsJsonObject()));
                    }
                }
                return out;
            }));
        }
        return join(parts);
    }

    /** Names of projects by id or slug; unknown ones are missing from the result (keyed by project id). */
    public CompletableFuture<Map<String, Project>> projects(final Collection<String> ids) {
        final List<String> all = ids.stream().distinct().toList();
        final List<CompletableFuture<Map<String, Project>>> parts = new ArrayList<>();
        for (int i = 0; i < all.size(); i += BATCH) {
            final JsonArray batch = new JsonArray();
            all.subList(i, Math.min(all.size(), i + BATCH)).forEach(batch::add);
            parts.add(this.http.get("/projects?ids=" + encode(batch.toString())).thenApply(response -> {
                final Map<String, Project> out = new HashMap<>();
                for (final JsonElement element : array(ok(response, "reading projects"), "reading projects")) {
                    if (element.isJsonObject()) {
                        final Project project = project(element.getAsJsonObject());
                        out.put(project.id(), project);
                    }
                }
                return out;
            }));
        }
        return join(parts);
    }

    /** One project by id or slug; empty when Modrinth doesn't know it. */
    public CompletableFuture<java.util.Optional<Project>> project(final String idOrSlug) {
        return this.http.get("/project/" + encode(idOrSlug)).thenApply(response -> {
            if (response.status() == 404) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(project(object(ok(response, "reading a project"), "reading a project")));
        });
    }

    /**
     * A project's versions, newest first, for a loader and game version (null for no filter: packs
     * don't use mod loaders).
     */
    public CompletableFuture<List<Version>> projectVersions(final String project, final @Nullable String loader, final @Nullable String gameVersion) {
        final StringBuilder path = new StringBuilder("/project/").append(encode(project)).append("/version");
        final List<String> query = new ArrayList<>();
        if (loader != null) {
            query.add("loaders=" + encode("[\"" + loader + "\"]"));
        }
        if (gameVersion != null) {
            query.add("game_versions=" + encode("[\"" + gameVersion + "\"]"));
        }
        if (!query.isEmpty()) {
            path.append('?').append(String.join("&", query));
        }
        return this.http.get(path.toString()).thenApply(response -> {
            if (response.status() == 404) {
                return List.<Version>of();
            }
            final List<Version> out = new ArrayList<>();
            for (final JsonElement element : array(ok(response, "reading versions"), "reading versions")) {
                if (element.isJsonObject()) {
                    out.add(version(element.getAsJsonObject()));
                }
            }
            out.sort((a, b) -> Long.compare(b.published(), a.published()));
            return out;
        });
    }

    /**
     * A new version of a modpack project.
     *
     * @param projectId the project's id (not its URL name)
     * @param status    {@code listed} or {@code unlisted}
     */
    public record NewVersion(String projectId, String name, String versionNumber, String changelog, String gameVersion, String loader,
                             String status) {
    }

    /**
     * Uploads a modpack version with its .mrpack file. Fails with a {@link ModrinthException} that
     * says why (a refused token, missing rights, or what Modrinth didn't accept).
     */
    public CompletableFuture<Version> createVersion(final String token, final NewVersion version, final String fileName, final byte[] file) {
        final JsonObject data = new JsonObject();
        data.addProperty("project_id", version.projectId());
        data.addProperty("name", version.name());
        data.addProperty("version_number", version.versionNumber());
        data.addProperty("changelog", version.changelog());
        data.add("dependencies", new JsonArray());
        final JsonArray games = new JsonArray();
        games.add(version.gameVersion());
        data.add("game_versions", games);
        data.addProperty("version_type", "release");
        final JsonArray loaders = new JsonArray();
        loaders.add(version.loader());
        data.add("loaders", loaders);
        data.addProperty("featured", false);
        data.addProperty("status", version.status());
        final JsonArray parts = new JsonArray();
        parts.add("file");
        data.add("file_parts", parts);
        data.addProperty("primary_file", "file");
        final List<Http.Part> form = List.of(
            new Http.Part("data", null, "application/json", data.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            new Http.Part("file", fileName, "application/x-modrinth-modpack+zip", file));
        return this.http.postForm("/version", token, form).thenApply(response -> {
            final int status = response.status();
            if (status == 401) {
                throw new CompletionException(new ModrinthException("Modrinth refused the token (pack.modrinth.token): it is wrong or expired"));
            }
            if (status == 403 || status == 404) {
                throw new CompletionException(new ModrinthException("the token may not add versions to this project; it needs the \"Create versions\""
                    + " scope and its owner must be a member of the project"));
            }
            if (status == 400) {
                throw new CompletionException(new ModrinthException("Modrinth didn't accept the version: " + description(response.body())));
            }
            return version(object(ok(response, "uploading the pack"), "uploading the pack"));
        });
    }

    /** Modrinth's own error text, cut short and without control characters. */
    static String description(final String body) {
        String text = "no reason given";
        try {
            final JsonElement element = JsonParser.parseString(body.strip());
            if (element.isJsonObject()) {
                final String found = text(element.getAsJsonObject(), "description");
                if (!found.isBlank()) {
                    text = found;
                }
            }
        } catch (final JsonParseException | IllegalStateException e) {
            // keep the default
        }
        text = text.replaceAll("\\p{Cntrl}", " ").strip();
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    // ------------------------------------------------------------------ parsing

    private static String ok(final Http.Response response, final String what) {
        if (response.status() == 429) {
            throw new CompletionException(new ModrinthException("Modrinth is limiting requests right now (HTTP 429) while " + what));
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw new CompletionException(new ModrinthException("Modrinth answered HTTP " + response.status() + " while " + what));
        }
        return response.body();
    }

    private static JsonElement parse(final String body, final String what) {
        // Gson parses leniently (a bare word is a string), so an error page must be caught before parsing.
        final String trimmed = body.strip();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            throw new CompletionException(new ModrinthException("Modrinth's answer while " + what + " isn't JSON"));
        }
        try {
            return JsonParser.parseString(trimmed);
        } catch (final JsonParseException e) {
            throw new CompletionException(new ModrinthException("Modrinth's answer while " + what + " isn't JSON", e));
        }
    }

    private static JsonObject object(final String body, final String what) {
        final JsonElement element = parse(body, what);
        if (!element.isJsonObject()) {
            throw new CompletionException(new ModrinthException("unexpected answer from Modrinth while " + what));
        }
        return element.getAsJsonObject();
    }

    private static JsonArray array(final String body, final String what) {
        final JsonElement element = parse(body, what);
        if (!element.isJsonArray()) {
            throw new CompletionException(new ModrinthException("unexpected answer from Modrinth while " + what));
        }
        return element.getAsJsonArray();
    }

    static Version version(final JsonObject o) {
        final List<VersionFile> files = new ArrayList<>();
        for (final JsonElement element : arrayOf(o, "files")) {
            if (!element.isJsonObject()) {
                continue;
            }
            final JsonObject f = element.getAsJsonObject();
            final JsonObject hashes = f.has("hashes") && f.get("hashes").isJsonObject() ? f.getAsJsonObject("hashes") : new JsonObject();
            files.add(new VersionFile(text(f, "url"), text(f, "filename"), text(hashes, "sha512").toLowerCase(Locale.ROOT),
                text(hashes, "sha1").toLowerCase(Locale.ROOT),
                f.has("primary") && f.get("primary").isJsonPrimitive() && f.get("primary").getAsBoolean(), number(f, "size")));
        }
        return new Version(text(o, "id"), text(o, "project_id"), text(o, "version_number"), text(o, "version_type"),
            time(text(o, "date_published")), texts(o, "game_versions"), texts(o, "loaders"), files);
    }

    static Project project(final JsonObject o) {
        return new Project(text(o, "id"), text(o, "slug"), text(o, "title"), text(o, "project_type"));
    }

    private static String text(final JsonObject o, final String key) {
        final JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    private static long number(final JsonObject o, final String key) {
        final JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsLong() : 0;
        } catch (final NumberFormatException ex) {
            return 0;
        }
    }

    private static JsonArray arrayOf(final JsonObject o, final String key) {
        final JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    private static List<String> texts(final JsonObject o, final String key) {
        final List<String> out = new ArrayList<>();
        for (final JsonElement e : arrayOf(o, key)) {
            if (e.isJsonPrimitive()) {
                out.add(e.getAsString());
            }
        }
        return out;
    }

    private static long time(final String iso) {
        if (iso.isEmpty()) {
            return 0;
        }
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (final DateTimeParseException e) {
            return 0;
        }
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static <K, V> CompletableFuture<Map<K, V>> join(final List<CompletableFuture<Map<K, V>>> parts) {
        return CompletableFuture.allOf(parts.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            final Map<K, V> out = new HashMap<>();
            parts.forEach(part -> out.putAll(part.join()));
            return out;
        });
    }
}
