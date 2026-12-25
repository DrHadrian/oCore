package de.drhadrian.oStats.web;

import java.util.concurrent.CompletableFuture;

/** Sends signed requests to the website (HTTPS in the plugin, a fake in tests). */
public interface Transport extends AutoCloseable {

    /** The website's answer; its signature was checked. */
    record Reply(int status, byte[] body) {
    }

    /**
     * Posts {@code body} (JSON) to {@code /api/server/<endpoint>}. Completes with the website's
     * answer, or fails with a {@link WebsiteException} saying what went wrong (unreachable, refused,
     * an answer that isn't the website's).
     */
    CompletableFuture<Reply> post(String endpoint, byte[] body);

    @Override
    void close();
}
