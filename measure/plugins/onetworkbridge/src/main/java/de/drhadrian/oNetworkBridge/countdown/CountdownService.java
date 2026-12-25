package de.drhadrian.oNetworkBridge.countdown;

import de.drhadrian.oNetworkBridge.Threads;
import de.drhadrian.oNetworkBridge.config.BridgeConfig;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The restart countdown of this server: start, replace, cancel, tick, end. At most one runs at a
 * time; a new one replaces it.
 *
 * <p><b>Threads:</b> every method except {@link #snapshot()} and {@link #serverStopping()} runs on
 * the global thread, which owns the countdown (commands and proxy requests are handed over to it
 * first). {@link #snapshot()} may be read from any thread. {@link #serverStopping()} runs on the
 * thread that stops the server (Paper: main thread; Folia: the region shutdown thread, after the
 * regions stopped ticking) and only reads the snapshot and notifies the proxy.
 */
public final class CountdownService {

    /** Starts a repeating task on the global thread: {@code Threads#timer} in the plugin, a hand-run one in tests. */
    @FunctionalInterface
    public interface Timers {
        Threads.Repeating every(Runnable task, long delayTicks, long periodTicks);
    }

    public enum Phase {
        IDLE,
        RUNNING,
        /** Reached zero; the proxy was told the server is stopping; waiting for the restart (or the shutdown delay). */
        FINISHED
    }

    /** What {@link #start} did. */
    public enum Started {
        STARTED,
        REPLACED,
        /** A request with an id this server already had (repeated or late): nothing changed. */
        DUPLICATE
    }

    /** What a cancel from this server ({@code /bridge restart cancel}) did. */
    public enum Cancelled {
        CANCELLED,
        /** Nothing to cancel. */
        NONE_RUNNING,
        /**
         * A countdown oNetwork asked for can't be cancelled here while the proxy can't hear about it
         * (nobody online): it would still call Pelican at the end (PROTOCOL.md §6). Use /network ... cancel.
         */
        NEEDS_PROXY
    }

    /** How long after the end of a countdown oNetwork asked for the server may still run before a warning. */
    static final long OVERDUE_SECONDS = 120;

    /** How many past countdown ids are remembered, so a repeated or late request with one of them changes nothing. */
    static final int REMEMBERED_IDS = 64;

    /** An immutable picture for {@code status} and other threads. */
    public record Snapshot(Phase phase, @Nullable String id, int totalSeconds, @Nullable String reason, String startedBy, Countdown.@Nullable Source source,
                           long startNanos, long finishedAtMillis) {

        static final Snapshot IDLE = new Snapshot(Phase.IDLE, null, 0, null, "", null, 0, 0);
    }

    private static final long TICKS_PER_SECOND = 20;

    private final Logger logger;
    private final LongSupplier nanoClock;
    private final LongSupplier millisClock;
    private final Timers timers;
    private final Runnable shutdown;
    private final Supplier<BridgeConfig> config;
    private final CountdownView view;
    private final ProxyNotifier proxy;
    private final Supplier<String> ids;
    /** Ids of countdowns this server ran or was asked for, newest last (global thread). */
    private final java.util.LinkedHashSet<String> seenIds = new java.util.LinkedHashSet<>();

    private @Nullable Countdown current;
    private Threads.@Nullable Repeating ticker;
    private Threads.@Nullable Repeating pendingShutdown;
    private Threads.@Nullable Repeating overdueCheck;
    private volatile Snapshot snapshot = Snapshot.IDLE;
    /** Set once the proxy was told the server stops, so the stop hook doesn't say it twice. */
    private volatile boolean stoppingSent;

    public CountdownService(final Logger logger, final LongSupplier nanoClock, final LongSupplier millisClock, final Timers timers,
                            final Runnable shutdown, final Supplier<BridgeConfig> config, final CountdownView view, final ProxyNotifier proxy,
                            final Supplier<String> ids) {
        this.logger = logger;
        this.nanoClock = nanoClock;
        this.millisClock = millisClock;
        this.timers = timers;
        this.shutdown = shutdown;
        this.config = config;
        this.view = view;
        this.proxy = proxy;
        this.ids = ids;
    }

    /** A new countdown id for countdowns started on this server (a random UUID). */
    public static String newId() {
        return UUID.randomUUID().toString();
    }

    public Snapshot snapshot() {
        return this.snapshot;
    }

    /** Seconds left of the running countdown (0 when none runs). Any thread. */
    public int remaining() {
        final Snapshot now = this.snapshot;
        if (now.phase() != Phase.RUNNING) {
            return 0;
        }
        final long left = now.startNanos() + now.totalSeconds() * 1_000_000_000L - this.nanoClock.getAsLong();
        return left <= 0 ? 0 : (int) Math.min(now.totalSeconds(), (left + 999_999_999L) / 1_000_000_000L);
    }

    /**
     * Starts a countdown of {@code seconds}, replacing one that runs (or one that finished and is
     * still waiting for the restart). The caller has checked permissions and the values.
     *
     * @param actor  who started it, for the console log and {@code status} (a player name, "CONSOLE", "#proxy")
     */
    public Started start(final int seconds, final @Nullable String reason, final String actor, final Countdown.Source source) {
        return this.start(this.ids.get(), CountdownAction.RESTART, seconds, reason, actor, source);
    }

    /**
     * Starts the countdown {@code id} (a request from the proxy brings its own id). An id this server
     * already had, running, finished or cancelled, changes nothing: {@link Started#DUPLICATE}.
     */
    public Started start(final String id, final CountdownAction action, final int seconds, final @Nullable String reason, final String actor,
                         final Countdown.Source source) {
        if (this.seenIds.contains(id)) {
            final Countdown running = this.current;
            if (running != null && running.id().equals(id) && !running.finished()) {
                // the same request again: answer with the time left (PROTOCOL.md: a repeated restart-scheduled updates it)
                this.proxy.countdownScheduled(id, running.action(), Math.max(1, running.remaining(this.nanoClock.getAsLong())), running.reason());
            } else {
                this.logger.info("Ignored a restart request for countdown " + id + " from " + actor + ": this server already had it.");
            }
            return Started.DUPLICATE;
        }
        if (seconds <= 0 || seconds > Durations.MAX_SECONDS) {
            throw new IllegalArgumentException("seconds out of range: " + seconds);
        }
        if (reason != null && !Reasons.valid(reason)) {
            throw new IllegalArgumentException("invalid reason");
        }
        final boolean replaced = this.current != null;
        this.stopTasks();
        final long now = this.nanoClock.getAsLong();
        final Countdown countdown = new Countdown(id, action, seconds, reason, actor, source, now, this.config.get().announceAt());
        this.remember(id);
        this.current = countdown;
        this.snapshot = new Snapshot(Phase.RUNNING, id, seconds, reason, actor, source, now, 0);
        this.logger.info((action == CountdownAction.STOP ? "Stop" : "Restart") + " countdown " + id + " "
            + (replaced ? "replaced the running one" : "started") + " by " + actor + ": "
            + Durations.format(seconds)
            + (reason == null ? "" : ", reason " + reason) + ".");
        this.view.started(action, seconds, reason, replaced);
        this.proxy.countdownScheduled(id, action, seconds, reason);
        this.view.second(action, seconds, seconds, 1f, reason);
        this.ticker = this.timers.every(this::tick, TICKS_PER_SECOND, TICKS_PER_SECOND);
        return replaced ? Started.REPLACED : Started.STARTED;
    }

    /** Cancels the running countdown (or a shutdown that is still waiting). False when there is nothing to cancel. */
    public Cancelled cancel(final String actor) {
        final Countdown countdown = this.current;
        if (countdown == null) {
            return Cancelled.NONE_RUNNING;
        }
        if (countdown.source() == Countdown.Source.PROXY && !this.proxy.reachable()) {
            return Cancelled.NEEDS_PROXY;
        }
        this.cancelCurrent(countdown, actor);
        return Cancelled.CANCELLED;
    }

    /**
     * Cancels the countdown {@code id} only: a request for another (older, finished or unknown)
     * countdown changes nothing and returns false.
     */
    public boolean cancel(final String id, final String actor) {
        final Countdown countdown = this.current;
        if (countdown == null || !countdown.id().equals(id)) {
            this.logger.info("Ignored a cancel request for countdown " + id + " from " + actor + ": it isn't the one running here.");
            return false;
        }
        return this.cancelCurrent(countdown, actor);
    }

    private boolean cancelCurrent(final Countdown countdown, final String actor) {
        this.stopTasks();
        this.current = null;
        this.snapshot = Snapshot.IDLE;
        this.logger.info("Restart countdown " + countdown.id() + " cancelled by " + actor + ".");
        this.view.cancelled(countdown.action());
        this.proxy.countdownCancelled(countdown.id());
        return true;
    }

    /** Once per second on the global thread while a countdown runs. */
    void tick() {
        final Countdown countdown = this.current;
        if (countdown == null || countdown.finished()) {
            return;
        }
        final long now = this.nanoClock.getAsLong();
        final Countdown.Tick tick = countdown.tick(now);
        if (tick.finished()) {
            this.finish(countdown);
            return;
        }
        if (tick.announce()) {
            this.view.announce(countdown.action(), tick.remaining(), countdown.reason());
        }
        this.view.second(countdown.action(), tick.remaining(), countdown.totalSeconds(), countdown.progress(now), countdown.reason());
    }

    private void finish(final Countdown countdown) {
        this.stopTicker();
        this.snapshot = new Snapshot(Phase.FINISHED, countdown.id(), countdown.totalSeconds(), countdown.reason(), countdown.startedBy(),
            countdown.source(), countdown.startNanos(), this.millisClock.getAsLong());
        final BridgeConfig config = this.config.get();
        this.view.finished(countdown.action());
        this.proxy.countdownEnded(countdown.id());
        // A countdown requested by oNetwork never stops the server here: oNetwork restarts or stops it through Pelican.
        final boolean shutdown = config.endAction() == EndAction.SHUTDOWN && countdown.source() == Countdown.Source.COMMAND;
        if (shutdown) {
            this.logger.info("Restart countdown " + countdown.id() + " finished; stopping the server" + (config.shutdownDelaySeconds() > 0
                ? " in " + Durations.format(config.shutdownDelaySeconds()) : "") + " (countdown.at-end: shutdown).");
            if (config.shutdownDelaySeconds() == 0) {
                this.shutdown.run();
            } else {
                final Threads.Repeating[] handle = new Threads.Repeating[1];
                handle[0] = this.timers.every(() -> {
                    handle[0].cancel();
                    this.pendingShutdown = null;
                    this.shutdown.run();
                }, config.shutdownDelaySeconds() * TICKS_PER_SECOND, config.shutdownDelaySeconds() * TICKS_PER_SECOND); // cancelled in its first run
                this.pendingShutdown = handle[0];
            }
        } else if (countdown.source() == Countdown.Source.PROXY) {
            this.logger.info("Countdown " + countdown.id() + " finished; oNetwork " + (countdown.action() == CountdownAction.STOP
                ? "stops" : "restarts") + " the server through Pelican now.");
            // PROTOCOL.md §5: still running 120 s after the end -> a warning, nothing else.
            final Threads.Repeating[] handle = new Threads.Repeating[1];
            handle[0] = this.timers.every(() -> {
                handle[0].cancel();
                this.overdueCheck = null;
                this.logger.warn("Countdown " + countdown.id() + " ended " + OVERDUE_SECONDS + " s ago and the server still runs: oNetwork "
                    + "should have " + (countdown.action() == CountdownAction.STOP ? "stopped" : "restarted") + " it through Pelican. "
                    + "Check oNetwork's Pelican setup (/network status); this server does nothing else.");
            }, OVERDUE_SECONDS * TICKS_PER_SECOND, OVERDUE_SECONDS * TICKS_PER_SECOND);
            this.overdueCheck = handle[0];
        } else {
            this.logger.info("Restart countdown " + countdown.id() + " finished; waiting for the restart (countdown.at-end: none, the next "
                + "step of the Pelican schedule restarts the server).");
        }
    }

    /**
     * The proxy link came up (the first player who carries the channel): repeats the running countdown,
     * so the proxy learns about one started while nobody was online. Same id, the time left.
     */
    public void announceToProxy() {
        final Countdown running = this.current;
        if (running != null && !running.finished()) {
            this.proxy.countdownScheduled(running.id(), running.action(), Math.max(1, running.remaining(this.nanoClock.getAsLong())),
                running.reason());
        }
    }

    /** A player joined: show them a running countdown. */
    public void playerJoined(final UUID player) {
        final Countdown countdown = this.current;
        if (countdown == null || countdown.finished()) {
            return;
        }
        final long now = this.nanoClock.getAsLong();
        this.view.joined(player, countdown.action(), Math.max(1, countdown.remaining(now)), countdown.totalSeconds(), countdown.progress(now),
            countdown.reason());
    }

    public void playerLeft(final UUID player) {
        this.view.left(player);
    }

    /**
     * The server is stopping (its own disable event, before the plugin is disabled and before players
     * are kicked): tell the proxy, once per stop, with the id of the countdown that led to it. Runs on
     * the stopping thread.
     */
    public void serverStopping() {
        if (this.stoppingSent) {
            return;
        }
        this.stoppingSent = true;
        final Snapshot now = this.snapshot;
        this.logger.info("The server is stopping; telling the proxy.");
        this.proxy.stopping(now.phase() == Phase.FINISHED ? now.id() : null);
    }

    /** On disable: stops the timers and removes what players see. The countdown ends with the plugin. */
    public void shutdown() {
        this.stopTasks();
        this.current = null;
        this.snapshot = Snapshot.IDLE;
        this.view.clear();
    }

    private void remember(final String id) {
        this.seenIds.add(id);
        while (this.seenIds.size() > REMEMBERED_IDS) {
            this.seenIds.removeFirst();
        }
    }

    private void stopTicker() {
        if (this.ticker != null) {
            this.ticker.cancel();
            this.ticker = null;
        }
    }

    private void stopTasks() {
        this.stopTicker();
        if (this.pendingShutdown != null) {
            this.pendingShutdown.cancel();
            this.pendingShutdown = null;
        }
        if (this.overdueCheck != null) {
            this.overdueCheck.cancel();
            this.overdueCheck = null;
        }
    }
}
