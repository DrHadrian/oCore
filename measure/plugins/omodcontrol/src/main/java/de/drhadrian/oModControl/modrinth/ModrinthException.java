package de.drhadrian.oModControl.modrinth;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Modrinth couldn't be asked or gave an answer that can't be used; the message says why, for admins. */
public final class ModrinthException extends Exception {

    public ModrinthException(final String message) {
        super(message);
    }

    public ModrinthException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** The admin-readable reason behind an exception from a Modrinth future. */
    public static String reason(final Throwable error) {
        Throwable e = error;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null) {
            e = e.getCause();
        }
        if (e instanceof ModrinthException) {
            return e.getMessage();
        }
        final String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message.lines().findFirst().orElse(""));
    }
}
