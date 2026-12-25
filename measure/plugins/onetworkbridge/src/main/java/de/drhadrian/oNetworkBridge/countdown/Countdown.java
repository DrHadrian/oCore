package de.drhadrian.oNetworkBridge.countdown;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * One running countdown: pure logic, no server. The time left comes from a monotonic clock (not
 * from counting ticks), so a lagging server never stretches the countdown, and a mark that a lag
 * spike jumped over is announced once, late, instead of being lost.
 *
 * <p>Owned by the global thread (only {@link CountdownService} touches it there).
 */
public final class Countdown {

    /** Who or what started it, for messages, the console log and {@code status}. */
    public enum Source { COMMAND, PROXY }

    /** What happened in one {@link #tick}. */
    public record Tick(int remaining, boolean announce, boolean finished) {
    }

    private static final long SECOND = 1_000_000_000L;

    private final String id;
    private final CountdownAction action;
    private final int totalSeconds;
    private final @Nullable String reason;
    private final String startedBy;
    private final Source source;
    private final long startNanos;
    private final long endNanos;
    private final List<Integer> marks;
    /** The smallest "seconds left" that has been announced; marks at or above it are done. */
    private int lastAnnounced;
    private boolean finished;

    /**
     * @param id    this countdown's id: every message about it carries it, so a repeated or late message only
     *              affects its own countdown (plan review C2)
     * @param marks seconds left at which chat announces, largest first (marks at or above the total are skipped:
     *              the start itself is announced)
     */
    public Countdown(final String id, final CountdownAction action, final int totalSeconds, final @Nullable String reason, final String startedBy, final Source source,
                     final long startNanos, final List<Integer> marks) {
        if (totalSeconds <= 0) {
            throw new IllegalArgumentException("totalSeconds must be positive");
        }
        this.id = id;
        this.action = action;
        this.totalSeconds = totalSeconds;
        this.reason = reason;
        this.startedBy = startedBy;
        this.source = source;
        this.startNanos = startNanos;
        this.endNanos = startNanos + totalSeconds * SECOND;
        this.marks = List.copyOf(marks);
        this.lastAnnounced = totalSeconds; // the start is announced by whoever starts it
    }

    public String id() {
        return this.id;
    }

    public CountdownAction action() {
        return this.action;
    }

    public int totalSeconds() {
        return this.totalSeconds;
    }

    public @Nullable String reason() {
        return this.reason;
    }

    public String startedBy() {
        return this.startedBy;
    }

    public Source source() {
        return this.source;
    }

    public long startNanos() {
        return this.startNanos;
    }

    public boolean finished() {
        return this.finished;
    }

    /** Whole seconds left, rounded up (so "1" until the very end), never negative. */
    public int remaining(final long nowNanos) {
        final long left = this.endNanos - nowNanos;
        if (left <= 0) {
            return 0;
        }
        return (int) Math.min(this.totalSeconds, (left + SECOND - 1) / SECOND);
    }

    /**
     * Advances to {@code nowNanos}: says whether a mark was reached since the last tick (at most one
     * announcement per tick, even after a long lag) and whether the countdown just ended. After the
     * end every further tick reports {@code finished} without announcing.
     */
    public Tick tick(final long nowNanos) {
        final int remaining = this.remaining(nowNanos);
        if (this.finished) {
            return new Tick(0, false, false);
        }
        if (remaining == 0) {
            this.finished = true;
            return new Tick(0, false, true);
        }
        boolean announce = false;
        for (final int mark : this.marks) {
            if (mark < this.lastAnnounced && mark >= remaining) {
                announce = true;
                break;
            }
        }
        if (announce) {
            this.lastAnnounced = remaining;
        }
        return new Tick(remaining, announce, false);
    }

    /** The share of the countdown that is left, from 1 at the start to 0 at the end (for the boss bar). */
    public float progress(final long nowNanos) {
        final long left = Math.max(0, this.endNanos - nowNanos);
        return Math.clamp((float) left / (this.totalSeconds * (float) SECOND), 0f, 1f);
    }
}
