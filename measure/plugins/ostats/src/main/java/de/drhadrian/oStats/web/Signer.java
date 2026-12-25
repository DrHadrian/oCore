package de.drhadrian.oStats.web;

import com.google.gson.JsonObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Everything the plugin and the website prove to each other with the shared secret (HMAC-SHA256).
 * Each use has its own key derived from the secret, so a signature for one can't be replayed as
 * another:
 * <ul>
 *   <li><b>Requests</b> to the website: {@code ostats-v1\n<endpoint>\n<timestamp>\n<nonce>\n<sha256 of body>}.
 *       The website refuses old timestamps (more than 5 minutes off) and nonces it has seen.</li>
 *   <li><b>Responses</b> from the website: {@code <request nonce>\n<status>\n<sha256 of body>}, so
 *       nobody else can answer in its name (e.g. hand the plugin settings changes).</li>
 *   <li><b>Login links</b> ({@code /profile link}): the token {@code <payload>.<signature>} in base64url;
 *       valid for {@link #LINK_MINUTES} minutes and used once (the website remembers the nonce).</li>
 * </ul>
 * The website (website/src/lib/server/signing.ts) does exactly the same.
 */
public final class Signer {

    public static final String PROTOCOL = "ostats-v1";
    public static final int LINK_MINUTES = 5;
    /** Shortest secret accepted (characters). */
    public static final int MIN_SECRET = 32;
    private static final String HMAC = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] requestKey;
    private final byte[] responseKey;
    private final byte[] linkKey;

    public Signer(final String secret) {
        if (secret.length() < MIN_SECRET) {
            throw new IllegalArgumentException("the secret needs at least " + MIN_SECRET + " characters");
        }
        final byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        this.requestKey = hmac(key, "ostats-request-v1".getBytes(StandardCharsets.UTF_8));
        this.responseKey = hmac(key, "ostats-response-v1".getBytes(StandardCharsets.UTF_8));
        this.linkKey = hmac(key, "ostats-link-v1".getBytes(StandardCharsets.UTF_8));
    }

    /** A new random secret for config.yml (64 characters). */
    public static String newSecret() {
        final byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return B64.encodeToString(bytes);
    }

    /** A new random nonce (32 hex characters). */
    public static String nonce() {
        final byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /** The signature of a request (64 hex characters). */
    public String request(final String endpoint, final long timestamp, final String nonce, final byte[] body) {
        final String text = PROTOCOL + "\n" + endpoint + "\n" + timestamp + "\n" + nonce + "\n" + sha256(body);
        return HEX.formatHex(hmac(this.requestKey, text.getBytes(StandardCharsets.UTF_8)));
    }

    /** Whether {@code signature} is the website's signature of its response to the request with {@code nonce}. */
    public boolean response(final String nonce, final int status, final byte[] body, final String signature) {
        final String text = nonce + "\n" + status + "\n" + sha256(body);
        final byte[] expected = HEX.formatHex(hmac(this.responseKey, text.getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A one-time login token for the player, valid until {@code expires} (epoch millis):
     * {@code base64url({"u":uuid,"n":name,"i":issued,"e":expires,"k":nonce}).base64url(hmac)}.
     */
    public String linkToken(final UUID player, final String name, final long issued, final long expires) {
        return this.linkToken(player, name, issued, expires, nonce());
    }

    /** {@link #linkToken(UUID, String, long, long)} with a given nonce (tests). */
    String linkToken(final UUID player, final String name, final long issued, final long expires, final String nonce) {
        final JsonObject payload = new JsonObject();
        payload.addProperty("u", player.toString());
        payload.addProperty("n", name);
        payload.addProperty("i", issued);
        payload.addProperty("e", expires);
        payload.addProperty("k", nonce);
        final String encoded = B64.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
        return encoded + "." + B64.encodeToString(hmac(this.linkKey, encoded.getBytes(StandardCharsets.US_ASCII)));
    }

    /** Lowercase hex SHA-256. */
    public static String sha256(final byte[] data) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java", e);
        }
    }

    private static byte[] hmac(final byte[] key, final byte[] data) {
        try {
            final Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(data);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is missing from this Java", e);
        }
    }
}
