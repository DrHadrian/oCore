package de.drhadrian.oModControl.modrinth;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * The real connection: HTTPS to {@value #BASE} with Java's own client. Modrinth asks every
 * application for a User-Agent that names it and a way to reach its maker. Answers are read up to
 * {@value #MAX_REPLY} bytes.
 */
public final class HttpsModrinth implements Http {

    public static final String BASE = "https://api.modrinth.com/v2";
    static final int MAX_REPLY = 8 * 1024 * 1024;
    private static final Duration CONNECT = Duration.ofSeconds(5);
    private static final Duration REQUEST = Duration.ofSeconds(15);
    /** Uploading a pack version can take longer. */
    private static final Duration UPLOAD = Duration.ofSeconds(120);

    private final HttpClient client;
    private final String pluginVersion;
    private volatile String userAgent;

    /** @param contact how Modrinth can reach the server's admins (config modrinth.contact), may be empty */
    public HttpsModrinth(final String pluginVersion, final String contact) {
        this.client = HttpClient.newBuilder().connectTimeout(CONNECT).followRedirects(HttpClient.Redirect.NORMAL).build();
        this.pluginVersion = pluginVersion;
        this.userAgent = userAgent(pluginVersion, contact);
    }

    /** Takes a new contact (after a reload). */
    public void contact(final String contact) {
        this.userAgent = userAgent(this.pluginVersion, contact);
    }

    /** {@code DrHadrian/oModControl/<version> (<contact>)}, without characters a header can't carry. */
    static String userAgent(final String pluginVersion, final String contact) {
        final String clean = contact.replaceAll("[^\\x20-\\x7e]", "").trim();
        return "DrHadrian/oModControl/" + pluginVersion.replaceAll("[^\\x21-\\x7e]", "") + (clean.isEmpty() ? "" : " (" + clean + ")");
    }

    @Override
    public CompletableFuture<Response> get(final String path) {
        return this.send(HttpRequest.newBuilder(URI.create(BASE + path)).GET());
    }

    @Override
    public CompletableFuture<Response> post(final String path, final String json) {
        return this.send(HttpRequest.newBuilder(URI.create(BASE + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)));
    }

    @Override
    public CompletableFuture<Response> postForm(final String path, final String token, final List<Part> parts) {
        final String boundary = "oModControl-" + java.util.UUID.randomUUID();
        return this.send(HttpRequest.newBuilder(URI.create(BASE + path))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header("Authorization", token)
            .POST(HttpRequest.BodyPublishers.ofByteArray(form(boundary, parts))), UPLOAD);
    }

    /** The multipart/form-data body (RFC 7578). Names and file names are ours and plain, quotes are dropped anyway. */
    static byte[] form(final String boundary, final List<Part> parts) {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (final Part part : parts) {
            final StringBuilder head = new StringBuilder("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(plain(part.name())).append('"');
            if (part.fileName() != null) {
                head.append("; filename=\"").append(plain(part.fileName())).append('"');
            }
            head.append("\r\nContent-Type: ").append(plain(part.contentType())).append("\r\n\r\n");
            out.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
            out.writeBytes(part.body());
            out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static String plain(final String text) {
        return text.replaceAll("[\"\\\\\\r\\n]", "");
    }

    private CompletableFuture<Response> send(final HttpRequest.Builder builder) {
        return this.send(builder, REQUEST);
    }

    private CompletableFuture<Response> send(final HttpRequest.Builder builder, final Duration timeout) {
        final HttpRequest request = builder.timeout(timeout).header("User-Agent", this.userAgent).header("Accept", "application/json").build();
        return this.client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).handle((response, error) -> {
            if (error != null) {
                throw new CompletionException(new ModrinthException(describe(error), error));
            }
            final byte[] body;
            try (InputStream in = response.body()) {
                body = in.readNBytes(MAX_REPLY + 1);
            } catch (final IOException e) {
                throw new CompletionException(new ModrinthException("Modrinth's answer broke off: " + e.getMessage(), e));
            }
            if (body.length > MAX_REPLY) {
                throw new CompletionException(new ModrinthException("Modrinth's answer is too large"));
            }
            return new Response(response.statusCode(), new String(body, StandardCharsets.UTF_8));
        });
    }

    private static String describe(final Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof HttpConnectTimeoutException) {
            return "Modrinth didn't answer the connection in time";
        }
        if (cause instanceof HttpTimeoutException) {
            return "Modrinth didn't answer in time";
        }
        if (cause instanceof ConnectException) {
            return "Modrinth can't be reached";
        }
        if (cause instanceof javax.net.ssl.SSLException) {
            return "the secure connection to Modrinth failed (" + cause.getMessage() + ")";
        }
        return ModrinthException.reason(cause);
    }

    @Override
    public void close() {
        this.client.shutdownNow();
    }
}
