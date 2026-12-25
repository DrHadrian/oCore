package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * What players see of a countdown (chat, boss bar, title, sound). Called on the global thread; the
 * implementation hands everything that touches a player to that player's thread.
 */
public interface CountdownView {

    /** A countdown started (or replaced a running one): announce it with its full length. */
    void started(CountdownAction action, int totalSeconds, @Nullable String reason, boolean replaced);

    /** A mark was reached: announce the time left in chat. */
    void announce(CountdownAction action, int remaining, @Nullable String reason);

    /** Once per second while it runs: boss bar, title and sound. */
    void second(CountdownAction action, int remaining, int totalSeconds, float progress, @Nullable String reason);

    /** A player joined while a countdown runs: show them the boss bar and the time left. */
    void joined(UUID player, CountdownAction action, int remaining, int totalSeconds, float progress, @Nullable String reason);

    /** The player left: forget anything kept for them. */
    void left(UUID player);

    void cancelled(CountdownAction action);

    /** Zero: the server restarts (or stops) now. */
    void finished(CountdownAction action);

    /** Remove everything shown (reload, disable). */
    void clear();

    /** For tests and the parts of the plugin that show nothing. */
    CountdownView NONE = new CountdownView() {
        @Override public void started(final CountdownAction action, final int totalSeconds, final @Nullable String reason, final boolean replaced) { }
        @Override public void announce(final CountdownAction action, final int remaining, final @Nullable String reason) { }
        @Override public void second(final CountdownAction action, final int remaining, final int totalSeconds, final float progress, final @Nullable String reason) { }
        @Override public void joined(final UUID player, final CountdownAction action, final int remaining, final int totalSeconds, final float progress,
                                     final @Nullable String reason) { }
        @Override public void left(final UUID player) { }
        @Override public void cancelled(final CountdownAction action) { }
        @Override public void finished(final CountdownAction action) { }
        @Override public void clear() { }
    };
}
