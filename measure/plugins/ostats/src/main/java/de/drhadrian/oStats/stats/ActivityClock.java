package de.drhadrian.oStats.stats;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * When each player last did something themselves (looked around, pressed a movement key, chatted,
 * clicked, ...). Thread-safe: chat events arrive off the game threads.
 */
public final class ActivityClock {

    private final Map<UUID, Long> last = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public ActivityClock(final LongSupplier clock) {
        this.clock = clock;
    }

    public void active(final UUID player) {
        this.last.put(player, this.clock.getAsLong());
    }

    /** Epoch millis of the player's last activity, or {@code fallback} if none was seen. */
    public long last(final UUID player, final long fallback) {
        final Long value = this.last.get(player);
        return value == null ? fallback : value;
    }

    public void forget(final UUID player) {
        this.last.remove(player);
    }
}
