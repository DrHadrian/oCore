package de.drhadrian.oStats.web;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/**
 * The real transport: HTTPS with Java's own client, outbound only (the Minecraft server opens no
 * port). Redirects are not followed (a signed body never goes anywhere else), answers are read up to
 * {@value #MAX_REPLY} bytes, and every answer must carry the website's signature.
 */
public final class HttpTransport implements Transport {

    static final int MAX_REPLY = 1024 * 1024;
    private static final Duration CONNECT = Duration.ofSeconds(10);
    private static final Duration REQUEST = Duration.ofSeconds(30);

    private final HttpClient client;
    private final URI base;
    private final Signer signer;
    private final LongSupplier clock;
    private final String userAgent;

    public HttpTransport(final URI base, final Signer signer, final LongSupplier clock, final String pluginVersion) {
        this.client = HttpClient.newBuilder()
            .connectTimeout(CONNECT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        this.base = base;
        this.signer = signer;
        this.clock = clock;
        this.userAgent = "oStats/" + pluginVersion;
    }

    @Override
    public CompletableFuture<Reply> post(final String endpoint, final byte[] body) {
        final long timestamp = this.clock.getAsLong();
        final String nonce = Signer.nonce();
        final HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/api/server/" + endpoint))
            .timeout(REQUEST)
            .header("Content-Type", "application/json")
            .header("User-Agent", this.userAgent)
            .header("X-OStats-Timestamp", Long.toString(timestamp))
            .header("X-OStats-Nonce", nonce)
            .header("X-OStats-Signature", this.signer.request(endpoint, timestamp, nonce, body))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
        return this.client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .handle((response, error) -> {
                if (error != null) {
                    throw new CompletionException(new WebsiteException(describe(error), error));
                }
                return this.check(response, nonce);
            });
    }

    private Reply check(final HttpResponse<InputStream> response, final String nonce) {
        final byte[] body;
        try (InputStream in = response.body()) {
            body = in.readNBytes(MAX_REPLY + 1);
        } catch (final IOException e) {
            throw new CompletionException(new WebsiteException("the website's answer broke off: " + e.getMessage(), e));
        }
        final int status = response.statusCode();
        if (status == 401) {
            throw new CompletionException(new WebsiteException(
                "the website refused the signature: website.secret in config.yml must be the same as OSTATS_SECRET on the website, and both clocks must be right"));
        }
        if (body.length > MAX_REPLY) {
            throw new CompletionException(new WebsiteException("the website's answer is too large"));
        }
        final String signature = response.headers().firstValue("X-OStats-Signature").orElse("");
        if (!this.signer.response(nonce, status, body, signature)) {
            throw new CompletionException(new WebsiteException("the answer from " + this.base + " (HTTP " + status
                + ") isn't signed by the oStats website: is website.url right?"));
        }
        return new Reply(status, body);
    }

    private static String describe(final Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof HttpConnectTimeoutException) {
            return "the website didn't answer the connection in time";
        }
        if (cause instanceof HttpTimeoutException) {
            return "the website didn't answer in time";
        }
        if (cause instanceof ConnectException) {
            return "the website can't be reached";
        }
        if (cause instanceof javax.net.ssl.SSLException) {
            return "the secure connection failed (" + cause.getMessage() + ")";
        }
        return WebsiteException.reason(cause);
    }

    @Override
    public void close() {
        this.client.shutdownNow();
    }
}
