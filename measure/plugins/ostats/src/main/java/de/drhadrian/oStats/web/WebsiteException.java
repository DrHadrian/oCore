package de.drhadrian.oStats.web;

/** Talking to the website failed; the message says why in plain English (for the log and the status). */
public final class WebsiteException extends RuntimeException {

    public WebsiteException(final String message) {
        super(message);
    }

    public WebsiteException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** The reason behind a failed future: the website's message, or the error's. */
    public static String reason(final Throwable error) {
        Throwable cause = error;
        while ((cause instanceof java.util.concurrent.CompletionException || cause instanceof java.util.concurrent.ExecutionException)
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof WebsiteException) {
            return cause.getMessage();
        }
        final String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }
}
