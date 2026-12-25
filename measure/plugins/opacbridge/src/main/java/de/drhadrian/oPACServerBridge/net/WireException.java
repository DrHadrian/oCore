package de.drhadrian.oPACServerBridge.net;

/** Thrown when a message cannot be decoded (truncated, oversized, out-of-range values). */
public final class WireException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public WireException(String message) {
        super(message);
    }
}
