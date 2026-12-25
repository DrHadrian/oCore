package de.drhadrian.oNetworkBridge.countdown;

/**
 * What a countdown leads to, so players read the right text. Countdowns started on the server are
 * always {@link #RESTART}; oNetwork can request either and does the power action itself through
 * Pelican once the countdown has ended.
 */
public enum CountdownAction {
    RESTART,
    STOP;

    /** The name on the wire ({@code PROTOCOL.md}): {@code restart} or {@code stop}. */
    public String wire() {
        return this == STOP ? "stop" : "restart";
    }

    /** The action named {@code wire} exactly, or null. */
    public static @org.jspecify.annotations.Nullable CountdownAction parse(final @org.jspecify.annotations.Nullable String wire) {
        return "restart".equals(wire) ? RESTART : "stop".equals(wire) ? STOP : null;
    }

    /** The lang key of a countdown text for this action: {@code countdown.<name>} or {@code countdown.stop-<name>}. */
    public String key(final String name) {
        return "onetworkbridge.countdown." + (this == STOP ? "stop-" : "") + name;
    }
}
