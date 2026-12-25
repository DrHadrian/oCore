package de.drhadrian.oNetworkBridge.proxy;

import de.drhadrian.oNetworkBridge.countdown.CountdownAction;
import org.jspecify.annotations.Nullable;

/**
 * The messages of the bridge protocol, version {@value Codec#VERSION} ({@code PROTOCOL.md}). Every
 * record holds already-validated values ({@link Codec} checks them both ways).
 */
public sealed interface Message {

    /** The {@code "type"} on the wire. */
    String type();

    // ---- backend -> proxy (PROTOCOL.md §4)

    /** {@code server} null when {@code server-name} isn't set; {@code why} only when {@code requests} is false. */
    record Hello(String bridge, @Nullable String server, boolean requests, @Nullable String why) implements Message {
        @Override public String type() { return "hello"; }
    }

    record CountdownScheduled(String id, CountdownAction action, int seconds, @Nullable String reason) implements Message {
        @Override public String type() { return "countdown-scheduled"; }
    }

    record CountdownCancelled(String id) implements Message {
        @Override public String type() { return "countdown-cancelled"; }
    }

    record CountdownEnded(String id) implements Message {
        @Override public String type() { return "countdown-ended"; }
    }

    record Stopping(@Nullable String id) implements Message {
        @Override public String type() { return "stopping"; }
    }

    /** {@code id} is "" when the refused request had no valid id. */
    record RequestRejected(String id, String why) implements Message {
        @Override public String type() { return "request-rejected"; }
    }

    /** Not sent by this bridge (it has no lobby UI); decoded so the codec covers the whole protocol. */
    record SubscribeStates() implements Message {
        @Override public String type() { return "subscribe-states"; }
    }

    // ---- proxy -> backend (PROTOCOL.md §5)

    /** A signed request; {@link Codec#canonical} gives the string its {@code sig} covers. */
    sealed interface Request extends Message {
        String server();

        String id();

        long ts();

        String sig();
    }

    record CountdownRequest(String server, String id, CountdownAction action, int seconds, @Nullable String reason, long ts, String sig)
        implements Request {
        @Override public String type() { return "countdown-request"; }
    }

    record CancelRequest(String server, String id, String countdown, long ts, String sig) implements Request {
        @Override public String type() { return "cancel-request"; }
    }

    /**
     * A {@code countdown-request} or {@code cancel-request} whose fields don't follow the protocol: answered with
     * {@code request-rejected} ({@code invalid}, or {@code disabled} when this server takes no requests).
     * {@code id} is the request's id if it was a valid one, otherwise "".
     */
    record InvalidRequest(String requestType, String id) implements Message {
        @Override public String type() { return this.requestType; }
    }

    /** Only for servers that subscribed; this bridge doesn't, so it is decoded (size-checked) and ignored. */
    record States(int groups) implements Message {
        @Override public String type() { return "states"; }
    }
}
