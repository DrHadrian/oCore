package de.drhadrian.oNetworkBridge.proxy;

import org.jspecify.annotations.Nullable;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bridge's checks of a signed request ({@code PROTOCOL.md} §5), in the protocol's order:
 * {@code disabled}, ({@code invalid}: the codec), {@code server}, {@code expired}, {@code signature},
 * {@code replay}. The first that fails is the {@code why} of {@code request-rejected}.
 *
 * <p>The secret is the network's one shared secret (Adrian, 20 Dec 2026): the environment variable
 * {@value #ENV} (a hidden Pelican variable), else {@code proxy.secret} in config.yml; taken as
 * configured after removing leading and trailing whitespace; at least {@value #MIN_SECRET} characters.
 * Neither it nor a signature is ever logged or shown. Any thread may call {@link #check}.
 */
public final class RequestAuth {

    public static final String ENV = "ONETWORK_BRIDGE_SECRET";
    public static final int MIN_SECRET = 32;
    /** A request is fresh while its {@code ts} is at most this far from this server's clock, either way. */
    public static final long WINDOW_SECONDS = 30;
    /** Ids of accepted requests are kept at least this long (more than the window both ways). */
    public static final long REMEMBER_SECONDS = 120;

    /** Why this server takes no requests at all (status, {@code hello}'s {@code why}). */
    public enum Off {
        NO_SECRET("no-secret"),
        SHORT_SECRET("no-secret"),
        NO_SERVER_NAME("no-server-name"),
        NO_SECRET_NO_SERVER_NAME("no-secret-no-server-name");

        private final String hello;

        Off(final String hello) {
            this.hello = hello;
        }

        /** The {@code why} in {@code hello}: a too-short secret counts as no secret. */
        public String hello() {
            return this.hello;
        }
    }

    private final @Nullable SecretKeySpec key;
    private final String serverName;
    private final @Nullable Off off;
    /** Accepted request ids with the second they were accepted. */
    private final Map<String, Long> accepted = new ConcurrentHashMap<>();

    private RequestAuth(final @Nullable SecretKeySpec key, final String serverName, final @Nullable Off off) {
        this.key = key;
        this.serverName = serverName;
        this.off = off;
    }

    /**
     * @param environment the value of {@value #ENV} (null when not set)
     * @param configured  {@code proxy.secret} from config.yml ("" when not set)
     */
    public static RequestAuth of(final @Nullable String environment, final String configured, final String serverName) {
        final String secret = environment != null && !environment.isBlank() ? environment.strip() : configured.strip();
        final boolean noSecret = secret.isEmpty();
        final boolean noName = serverName.isEmpty();
        if (noSecret && noName) {
            return new RequestAuth(null, serverName, Off.NO_SECRET_NO_SERVER_NAME);
        }
        if (noSecret) {
            return new RequestAuth(null, serverName, Off.NO_SECRET);
        }
        if (secret.length() < MIN_SECRET) {
            return new RequestAuth(null, serverName, noName ? Off.NO_SECRET_NO_SERVER_NAME : Off.SHORT_SECRET);
        }
        if (noName) {
            return new RequestAuth(null, serverName, Off.NO_SERVER_NAME);
        }
        return new RequestAuth(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), serverName, null);
    }

    /** Where the secret came from, for status ("environment", "config.yml" or "none"); never the secret itself. */
    public static String source(final @Nullable String environment, final String configured) {
        return environment != null && !environment.isBlank() ? "environment" : configured.isBlank() ? "none" : "config.yml";
    }

    /**
     * Whether {@code other} was made from the same secret and server name. A reload that changes
     * neither keeps the old checks, and with them the ids of accepted requests (a new one would take
     * a repeat again).
     */
    public boolean sameSettings(final RequestAuth other) {
        return this.off == other.off && this.serverName.equals(other.serverName)
            && (this.key == null ? other.key == null
                : other.key != null && MessageDigest.isEqual(this.key.getEncoded(), other.key.getEncoded()));
    }

    /** Null when this server acts on signed requests, otherwise why not. */
    public @Nullable Off off() {
        return this.off;
    }

    /**
     * Runs checks 1 and 3-6 on a well-formed request (the codec did check 2) at {@code nowSeconds}:
     * null when it is accepted (and its id is then remembered), otherwise the protocol's {@code why}.
     */
    public @Nullable String check(final Message.Request request, final long nowSeconds) {
        if (this.off != null || this.key == null) {
            return "disabled";
        }
        if (!this.serverName.equals(request.server())) {
            return "server";
        }
        if (Math.abs(nowSeconds - request.ts()) > WINDOW_SECONDS) {
            return "expired";
        }
        final String expected = this.sign(Codec.canonical(request));
        if (expected == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
            request.sig().getBytes(StandardCharsets.US_ASCII))) {
            return "signature";
        }
        this.accepted.values().removeIf(at -> nowSeconds - at > REMEMBER_SECONDS);
        if (this.accepted.putIfAbsent(request.id(), nowSeconds) != null) {
            return "replay";
        }
        return null;
    }

    /**
     * The {@code sig} text for a canonical string: base64url without padding of HMAC-SHA256. Compared
     * with the received text as text: decoding the received one would accept a changed last character
     * (its two unused bits; PROTOCOL.md §5, vector 24).
     */
    @Nullable String sign(final String canonical) {
        if (this.key == null) {
            return null;
        }
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(this.key);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (final GeneralSecurityException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return "RequestAuth[" + (this.off == null ? "on" : "off: " + this.off) + "]"; // never the secret
    }
}
