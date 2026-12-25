package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

/**
 * Tells oNetwork on the proxy what this server is about to do ({@code PROTOCOL.md} §4). The real
 * implementation sends the messages on {@code onetwork:bridge}; with nobody online nothing can travel.
 */
public interface ProxyNotifier {

    /** A countdown started, replaced the one that ran (the new one has its own id), or is still running (same id, time left). */
    void countdownScheduled(String id, CountdownAction action, int seconds, @Nullable String reason);

    /** The countdown {@code id} was cancelled. */
    void countdownCancelled(String id);

    /** The countdown {@code id} reached zero. */
    void countdownEnded(String id);

    /** A clean stop starts now (Pelican stop or restart, {@code stop} in the console); {@code id}: the countdown that led to it. */
    void stopping(@Nullable String id);

    /** Whether a message can reach the proxy right now (a player who carries the channel is online). */
    default boolean reachable() {
        return true;
    }

    ProxyNotifier NONE = new ProxyNotifier() {
        @Override public void countdownScheduled(final String id, final CountdownAction action, final int seconds, final @Nullable String reason) { }
        @Override public void countdownCancelled(final String id) { }
        @Override public void countdownEnded(final String id) { }
        @Override public void stopping(final @Nullable String id) { }
    };
}
