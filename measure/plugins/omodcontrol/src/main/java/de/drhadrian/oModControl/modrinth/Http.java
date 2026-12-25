package de.drhadrian.oModControl.modrinth;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Talks to Modrinth's API (HTTPS in the plugin, a fake in tests). */
public interface Http extends AutoCloseable {

    /** An answer: its HTTP status and its body as text. */
    record Response(int status, String body) {
    }

    /** GET {@code path} (below the API base, with its query). Fails with a {@link ModrinthException} when Modrinth can't be reached. */
    CompletableFuture<Response> get(String path);

    /** POST {@code json} to {@code path}. */
    CompletableFuture<Response> post(String path, String json);

    /**
     * One part of a multipart form.
     *
     * @param fileName the file name for a file part, null for a plain field
     */
    record Part(String name, @Nullable String fileName, String contentType, byte[] body) {
    }

    /**
     * POST a multipart form to {@code path}, signed in with {@code token} (sent as Modrinth wants
     * it: the bare token in {@code Authorization}). The token never appears in errors.
     */
    CompletableFuture<Response> postForm(String path, String token, List<Part> parts);

    @Override
    void close();
}
