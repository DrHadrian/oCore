package de.drhadrian.oModControl.storage;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * A storage problem with a message an admin can act on ("can't connect to MySQL/MariaDB at
 * localhost:3306: Access denied"). Never contains credentials.
 */
public final class StorageException extends Exception {

    public StorageException(final String message) {
        super(message);
    }

    public StorageException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** The admin-readable reason behind an exception from a storage future. */
    public static String reason(final Throwable error) {
        Throwable e = error;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null) {
            e = e.getCause();
        }
        if (e instanceof StorageException) {
            return e.getMessage();
        }
        final String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message.lines().findFirst().orElse(""));
    }
}
