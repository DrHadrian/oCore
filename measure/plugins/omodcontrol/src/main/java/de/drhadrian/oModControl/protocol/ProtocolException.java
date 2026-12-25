package de.drhadrian.oModControl.protocol;

/** A message from a client that can't be read: wrong version, truncated, too large or with invalid values. */
public final class ProtocolException extends Exception {

    public ProtocolException(final String message) {
        super(message);
    }

    public ProtocolException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
