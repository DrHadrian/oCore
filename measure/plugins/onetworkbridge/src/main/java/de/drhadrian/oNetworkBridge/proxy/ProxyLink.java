package de.drhadrian.oNetworkBridge.proxy;

import de.drhadrian.oNetworkBridge.config.BridgeConfig;
import de.drhadrian.oNetworkBridge.countdown.Countdown;
import de.drhadrian.oNetworkBridge.countdown.CountdownAction;
import de.drhadrian.oNetworkBridge.countdown.CountdownService;
import de.drhadrian.oNetworkBridge.countdown.ProxyNotifier;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The link to oNetwork on {@code onetwork:bridge} ({@code PROTOCOL.md}, version 2).
 *
 * <p><b>Out:</b> messages ride on the connection of any online player whose connection has the
 * channel registered (the proxy registers it); with nobody like that online nothing is sent, and the
 * next player who brings the channel triggers {@code hello} (once per start, and again after a reload that changed the secret or the server name) and a repeat of a running
 * countdown.
 *
 * <p><b>In:</b> {@code countdown-request} and {@code cancel-request} are acted on only when they pass
 * {@link RequestAuth}: signed with the network's secret, for this server, fresh and not seen before.
 * Every refused request is answered with {@code request-rejected} (when it can be sent). A request can
 * only start or cancel a countdown, never run a command, and never makes the bridge stop the server:
 * the power action is oNetwork's, through Pelican.
 *
 * <p><b>Threads:</b> sending is safe from any thread (it only queues a packet). Incoming messages
 * arrive on the carrying player's thread; they are decoded and checked there, and the countdown part
 * is handed to the global thread. Counters are atomic, snapshots volatile.
 */
public final class ProxyLink implements ProxyNotifier {

    /** Sends one plugin message on one player's connection ({@code player.sendPluginMessage} in the plugin). */
    @FunctionalInterface
    public interface Outbox {
        void send(Player carrier, byte[] message);
    }

    /** What the status line shows. {@code lastRejected}: the {@code why} of the last refused request. */
    public record Stats(@Nullable String lastSent, long lastSentMillis, long sent, long unsent, long received, long rejected,
                        @Nullable String lastRejected, Map<Codec.Error, Long> dropped, long rateLimited) {
    }

    /** At most this many incoming messages per {@link #RATE_WINDOW_MILLIS}; more are dropped and counted. */
    static final int RATE_LIMIT = 20;
    static final long RATE_WINDOW_MILLIS = 10_000;
    /** A refused or dropped message is logged at most once per this time (counted always). */
    static final long LOG_EVERY_MILLIS = 60_000;

    private final Logger logger;
    private final String bridgeVersion;
    private final Supplier<BridgeConfig> config;
    private final Supplier<RequestAuth> auth;
    private final Supplier<Collection<? extends Player>> online;
    private final Outbox outbox;
    private final Executor global;
    private final LongSupplier millisClock;
    private volatile @Nullable CountdownService countdowns;

    private final AtomicBoolean helloSent = new AtomicBoolean();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong unsent = new AtomicLong();
    private final AtomicLong received = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong rateLimited = new AtomicLong();
    private final Map<Codec.Error, AtomicLong> dropped = new EnumMap<>(Codec.Error.class);
    private final Object rateLock = new Object();
    private long windowStart;
    private int windowCount;
    private final AtomicLong lastLog = new AtomicLong(Long.MIN_VALUE / 2);
    private final Set<Integer> loggedVersions = ConcurrentHashMap.newKeySet();
    private volatile @Nullable String lastRejected;
    private volatile @Nullable String lastSent;
    private volatile long lastSentMillis;

    /** @param global runs a task on the global thread (which owns the countdown) */
    public ProxyLink(final Logger logger, final String bridgeVersion, final Supplier<BridgeConfig> config, final Supplier<RequestAuth> auth,
                     final Supplier<Collection<? extends Player>> online, final Outbox outbox, final Executor global,
                     final LongSupplier millisClock) {
        this.logger = logger;
        this.bridgeVersion = bridgeVersion.length() > Codec.MAX_BRIDGE ? bridgeVersion.substring(0, Codec.MAX_BRIDGE) : bridgeVersion;
        this.config = config;
        this.auth = auth;
        this.online = online;
        this.outbox = outbox;
        this.global = global;
        this.millisClock = millisClock;
        for (final Codec.Error error : Codec.Error.values()) {
            this.dropped.put(error, new AtomicLong());
        }
    }

    /** The countdown requests act on (set once the service exists; the service and the link need each other). */
    public void countdowns(final CountdownService service) {
        this.countdowns = service;
    }

    // ------------------------------------------------------------------ out (ProxyNotifier)

    @Override
    public void countdownScheduled(final String id, final CountdownAction action, final int seconds, final @Nullable String reason) {
        this.send(new Message.CountdownScheduled(id, action, seconds, reason));
    }

    @Override
    public void countdownCancelled(final String id) {
        this.send(new Message.CountdownCancelled(id));
    }

    @Override
    public void countdownEnded(final String id) {
        this.send(new Message.CountdownEnded(id));
    }

    @Override
    public void stopping(final @Nullable String id) {
        this.send(new Message.Stopping(id));
    }

    @Override
    public boolean reachable() {
        return this.carrier() != null;
    }

    /** Sends on the connection of one online player who carries the channel; false (and counted) when there is none. */
    boolean send(final Message message) {
        final Player carrier = this.carrier();
        if (carrier == null) {
            this.unsent.incrementAndGet();
            return false;
        }
        final byte[] bytes = Codec.encode(message);
        try {
            this.outbox.send(carrier, bytes);
        } catch (final RuntimeException e) {
            // e.g. the player left in this moment, or the plugin is being disabled: the proxy's other sources cover it
            this.unsent.incrementAndGet();
            this.logRateLimited("Could not send " + message.type() + " to the proxy: " + e);
            return false;
        }
        this.sent.incrementAndGet();
        this.lastSent = message.type();
        this.lastSentMillis = this.millisClock.getAsLong();
        return true;
    }

    private @Nullable Player carrier() {
        for (final Player player : List.copyOf(this.online.get())) {
            if (player.isOnline() && player.getListeningPluginChannels().contains(Codec.CHANNEL)) {
                return player;
            }
        }
        return null;
    }

    /** How many online players carry the channel (status). Any thread. */
    public int carriers() {
        int count = 0;
        for (final Player player : List.copyOf(this.online.get())) {
            if (player.getListeningPluginChannels().contains(Codec.CHANNEL)) {
                count++;
            }
        }
        return count;
    }

    /**
     * A player's connection registered the channel (the proxy did, for this player): the first time
     * after a start, {@code hello}; whenever this player is the only carrier (the link just came up),
     * a repeat of a running countdown, handed to the global thread.
     */
    public void channelRegistered(final Player player) {
        if (this.helloSent.compareAndSet(false, true)) {
            this.sendHello();
        }
        if (this.carriers() <= 1) {
            final CountdownService service = this.countdowns;
            if (service != null) {
                this.global.execute(service::announceToProxy);
            }
        }
    }

    /**
     * A reload changed the secret or the server name: oNetwork goes by the last {@code hello}, so it is
     * sent again now, or by the next player who brings the channel when nobody online carries it.
     * Before the first {@code hello} there is nothing to correct.
     */
    public void settingsChanged() {
        if (this.helloSent.get()) {
            this.sendHello();
        }
    }

    private void sendHello() {
        final String server = this.config.get().serverName();
        final RequestAuth.Off off = this.auth.get().off();
        if (!this.send(new Message.Hello(this.bridgeVersion, server.isEmpty() ? null : server, off == null,
            off == null ? null : off.hello()))) {
            this.helloSent.set(false); // try again with the next player
        }
    }

    // ------------------------------------------------------------------ in

    /** A message arrived on the channel (on the carrying player's thread). */
    public void received(final byte @Nullable [] bytes) {
        if (!this.withinRate()) {
            this.rateLimited.incrementAndGet();
            this.logRateLimited("Dropped messages on " + Codec.CHANNEL + ": more than " + RATE_LIMIT + " in "
                + RATE_WINDOW_MILLIS / 1000 + " s");
            return;
        }
        final Codec.Result result = Codec.decode(bytes);
        if (result.error() != null) {
            this.dropped.get(result.error()).incrementAndGet();
            if (result.error() == Codec.Error.VERSION) {
                if (this.loggedVersions.add(result.version())) {
                    this.logger.warn("The proxy speaks bridge protocol version " + result.version() + ", this bridge version "
                        + Codec.VERSION + ": its messages are ignored. Update the older side.");
                }
            } else {
                this.logRateLimited("Dropped a message on " + Codec.CHANNEL + " (" + result.error().name().toLowerCase(Locale.ROOT)
                    + ", " + (bytes == null ? 0 : bytes.length) + " bytes)");
            }
            return;
        }
        this.received.incrementAndGet();
        final Message message = result.message();
        switch (message) {
            case Message.InvalidRequest request -> this.reject(request.type(), request.id(),
                this.auth.get().off() != null ? "disabled" : "invalid");
            case Message.Request request -> this.request(request);
            default -> { } // states (not subscribed) and backend -> proxy types: nothing to do here
        }
    }

    private void request(final Message.Request request) {
        final String why = this.auth.get().check(request, Math.floorDiv(this.millisClock.getAsLong(), 1000));
        if (why != null) {
            this.reject(request.type(), request.id(), why);
            return;
        }
        switch (request) {
            case Message.CountdownRequest r -> this.global.execute(() -> {
                final CountdownService service = this.countdowns;
                if (service != null) {
                    service.start(r.id(), r.action(), r.seconds(), r.reason(), "#proxy", Countdown.Source.PROXY);
                }
            });
            case Message.CancelRequest r -> this.global.execute(() -> {
                final CountdownService service = this.countdowns;
                if (service != null && !service.cancel(r.countdown(), "#proxy")) {
                    this.reject(r.type(), r.id(), "unknown-countdown");
                }
            });
        }
    }

    /** Counts and logs a refused request and answers it with {@code request-rejected} (when it can be sent). */
    private void reject(final String type, final String id, final String why) {
        this.rejected.incrementAndGet();
        this.lastRejected = why;
        this.logRateLimited("Refused a " + type + (id.isEmpty() ? "" : " (" + id + ")") + " from the proxy: " + why);
        this.send(new Message.RequestRejected(id, why));
    }

    private boolean withinRate() {
        final long now = this.millisClock.getAsLong();
        synchronized (this.rateLock) {
            if (now - this.windowStart >= RATE_WINDOW_MILLIS) {
                this.windowStart = now;
                this.windowCount = 0;
            }
            return ++this.windowCount <= RATE_LIMIT;
        }
    }

    private void logRateLimited(final String message) {
        final long now = this.millisClock.getAsLong();
        final long last = this.lastLog.get();
        if (now - last >= LOG_EVERY_MILLIS && this.lastLog.compareAndSet(last, now)) {
            this.logger.warn(message + " (further ones are only counted for a minute; see /bridge status).");
        }
    }

    public Stats stats() {
        final Map<Codec.Error, Long> drops = new EnumMap<>(Codec.Error.class);
        this.dropped.forEach((error, count) -> drops.put(error, count.get()));
        return new Stats(this.lastSent, this.lastSentMillis, this.sent.get(), this.unsent.get(), this.received.get(), this.rejected.get(),
            this.lastRejected, drops, this.rateLimited.get());
    }
}
