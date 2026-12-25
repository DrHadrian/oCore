package de.drhadrian.oNetworkBridge.proxy;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import de.drhadrian.oNetworkBridge.countdown.CountdownAction;
import de.drhadrian.oNetworkBridge.countdown.Durations;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Encodes and decodes the bridge protocol ({@code PROTOCOL.md}, version 2): one UTF-8 JSON object per
 * plugin message, at most 4096 bytes, with {@code "v"} and {@code "type"}. Decoding never throws:
 * anything that doesn't follow the protocol comes back as a {@link Result} with the reason, so the
 * caller can count it and drop it; a malformed request comes back as {@link Message.InvalidRequest} so
 * it can be answered. Pure (no server), so any thread may use it.
 */
public final class Codec {

    public static final int VERSION = 2;
    public static final String CHANNEL = "onetwork:bridge";
    public static final int MAX_BYTES = 4096;
    /** Ids: 1 to 36 characters A-Z a-z 0-9 and '-'. */
    public static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,36}");
    /** A signature: 43 base64url characters (HMAC-SHA256 without padding). */
    public static final Pattern SIG = Pattern.compile("[A-Za-z0-9_-]{43}");
    static final int MAX_BRIDGE = 32;
    static final int MAX_SERVER = 64;
    static final int MAX_REASON = 64;
    static final int MAX_GROUPS = 32;
    static final List<String> HELLO_WHY = List.of("no-secret", "no-server-name", "no-secret-no-server-name");
    static final List<String> REJECTED_WHY = List.of("disabled", "server", "expired", "replay", "signature", "invalid", "unknown-countdown");
    private static final TypeAdapter<JsonElement> ELEMENTS = new Gson().getAdapter(JsonElement.class);

    /** Why a message was dropped (each counted on its own in {@code /bridge status}). */
    public enum Error { TOO_BIG, NOT_JSON, VERSION, UNKNOWN_TYPE, INVALID }

    /** Either a message or why there is none; {@code version} is the {@code "v"} found (for logging a newer peer once). */
    public record Result(@Nullable Message message, @Nullable Error error, int version) {

        static Result ok(final Message message) {
            return new Result(message, null, VERSION);
        }

        static Result error(final Error error) {
            return new Result(null, error, VERSION);
        }
    }

    private Codec() {
    }

    // ------------------------------------------------------------------ text rules (PROTOCOL.md §3)

    /** 1 to {@code max} code points, no control characters (U+0000–U+001F, U+007F–U+009F). */
    public static boolean text(final @Nullable String value, final int max) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return value.codePointCount(0, value.length()) <= max && value.codePoints().noneMatch(Character::isISOControl);
    }

    // ------------------------------------------------------------------ the canonical string (PROTOCOL.md §5)

    /** The string a request's {@code sig} covers: ten parts joined with line feeds, absent fields empty. */
    public static String canonical(final Message.Request request) {
        final String countdown;
        final String action;
        final String seconds;
        final String reason;
        switch (request) {
            case Message.CountdownRequest r -> {
                countdown = "";
                action = r.action().wire();
                seconds = Integer.toString(r.seconds());
                reason = r.reason() == null ? "" : r.reason();
            }
            case Message.CancelRequest r -> {
                countdown = r.countdown();
                action = "";
                seconds = "";
                reason = "";
            }
        }
        return String.join("\n", "onetwork-bridge", Integer.toString(VERSION), request.type(), request.server(), request.id(), countdown,
            action, seconds, reason, Long.toString(request.ts()));
    }

    // ------------------------------------------------------------------ encoding

    /** The message as sent: compact JSON in the field order of PROTOCOL.md, UTF-8. Invalid values throw. */
    public static byte[] encode(final Message message) {
        final StringBuilder json = new StringBuilder(128).append("{\"v\":").append(VERSION).append(",\"type\":");
        string(json, message.type());
        switch (message) {
            case Message.Hello m -> {
                field(json, "bridge", require(m.bridge(), MAX_BRIDGE, "bridge"));
                if (m.server() != null) {
                    field(json, "server", require(m.server(), MAX_SERVER, "server"));
                }
                json.append(",\"requests\":").append(m.requests());
                if (!m.requests()) {
                    if (m.why() == null || !HELLO_WHY.contains(m.why())) {
                        throw new IllegalArgumentException("hello without requests needs a why");
                    }
                    field(json, "why", m.why());
                }
            }
            case Message.CountdownScheduled m -> {
                field(json, "id", id(m.id()));
                field(json, "action", m.action().wire());
                json.append(",\"seconds\":").append(seconds(m.seconds()));
                if (m.reason() != null) {
                    field(json, "reason", require(m.reason(), MAX_REASON, "reason"));
                }
            }
            case Message.CountdownCancelled m -> field(json, "id", id(m.id()));
            case Message.CountdownEnded m -> field(json, "id", id(m.id()));
            case Message.Stopping m -> {
                if (m.id() != null) {
                    field(json, "id", id(m.id()));
                }
            }
            case Message.RequestRejected m -> {
                field(json, "id", m.id().isEmpty() ? "" : id(m.id()));
                if (!REJECTED_WHY.contains(m.why())) {
                    throw new IllegalArgumentException("unknown why");
                }
                field(json, "why", m.why());
            }
            case Message.SubscribeStates m -> { }
            case Message.CountdownRequest m -> {
                field(json, "server", require(m.server(), MAX_SERVER, "server"));
                field(json, "id", id(m.id()));
                field(json, "action", m.action().wire());
                json.append(",\"seconds\":").append(seconds(m.seconds()));
                if (m.reason() != null) {
                    field(json, "reason", require(m.reason(), MAX_REASON, "reason"));
                }
                json.append(",\"ts\":").append(m.ts());
                field(json, "sig", m.sig());
            }
            case Message.CancelRequest m -> {
                field(json, "server", require(m.server(), MAX_SERVER, "server"));
                field(json, "id", id(m.id()));
                field(json, "countdown", id(m.countdown()));
                json.append(",\"ts\":").append(m.ts());
                field(json, "sig", m.sig());
            }
            case Message.InvalidRequest m -> throw new IllegalArgumentException("an invalid request isn't sent");
            case Message.States m -> throw new IllegalArgumentException("the bridge never sends states");
        }
        final byte[] bytes = json.append('}').toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("message too big: " + bytes.length + " bytes");
        }
        return bytes;
    }

    private static String id(final String id) {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid id");
        }
        return id;
    }

    private static int seconds(final int seconds) {
        if (seconds < 1 || seconds > Durations.MAX_SECONDS) {
            throw new IllegalArgumentException("seconds out of range: " + seconds);
        }
        return seconds;
    }

    private static String require(final String value, final int max, final String what) {
        if (!text(value, max)) {
            throw new IllegalArgumentException("invalid " + what);
        }
        return value;
    }

    private static void field(final StringBuilder json, final String name, final String value) {
        json.append(",\"").append(name).append("\":");
        string(json, value);
    }

    /** A JSON string: quotes, backslashes and control characters escaped; everything else as is (UTF-8). */
    private static void string(final StringBuilder json, final String value) {
        json.append('"');
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        json.append(String.format("\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        json.append('"');
    }

    // ------------------------------------------------------------------ decoding

    public static Result decode(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length > MAX_BYTES) {
            return Result.error(Error.TOO_BIG);
        }
        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (final CharacterCodingException e) {
            return Result.error(Error.NOT_JSON);
        }
        final JsonObject object;
        try {
            // A TypeAdapter reads with the reader's own (non-lenient) default; JsonParser.parseReader would turn leniency on.
            final JsonReader reader = new JsonReader(new StringReader(text));
            final JsonElement element = ELEMENTS.read(reader);
            if (element == null || !element.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT) {
                return Result.error(Error.NOT_JSON);
            }
            object = element.getAsJsonObject();
        } catch (final JsonParseException | IOException | IllegalStateException | StackOverflowError e) {
            return Result.error(Error.NOT_JSON);
        }
        final Long version = integer(object, "v");
        if (version == null) {
            return Result.error(Error.INVALID);
        }
        if (version != VERSION) {
            return new Result(null, Error.VERSION, (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, version)));
        }
        final String type = string(object, "type");
        if (type == null) {
            return Result.error(Error.INVALID);
        }
        try {
            final Message message = switch (type) {
                case "hello" -> hello(object);
                case "countdown-scheduled" -> new Message.CountdownScheduled(id(object, "id"), action(object), seconds(object), reason(object));
                case "countdown-cancelled" -> new Message.CountdownCancelled(id(object, "id"));
                case "countdown-ended" -> new Message.CountdownEnded(id(object, "id"));
                case "stopping" -> new Message.Stopping(object.has("id") ? id(object, "id") : null);
                case "request-rejected" -> rejected(object);
                case "subscribe-states" -> new Message.SubscribeStates();
                case "countdown-request", "cancel-request" -> request(type, object);
                case "states" -> states(object);
                default -> null;
            };
            return message == null ? Result.error(Error.UNKNOWN_TYPE) : Result.ok(message);
        } catch (final IllegalArgumentException e) {
            return Result.error(Error.INVALID);
        }
    }

    /** A request, or {@link Message.InvalidRequest} (with its id when that one is valid) so it can be answered. */
    private static Message request(final String type, final JsonObject object) {
        final String rawId = string(object, "id");
        final String id = rawId != null && ID.matcher(rawId).matches() ? rawId : "";
        try {
            final String server = text(object, "server", MAX_SERVER);
            final long ts = timestamp(object);
            final String sig = string(object, "sig");
            if (sig == null || !SIG.matcher(sig).matches() || id.isEmpty()) {
                throw new IllegalArgumentException("sig or id");
            }
            if (type.equals("countdown-request")) {
                return new Message.CountdownRequest(server, id, action(object), seconds(object), reason(object), ts, sig);
            }
            return new Message.CancelRequest(server, id, id(object, "countdown"), ts, sig);
        } catch (final IllegalArgumentException e) {
            return new Message.InvalidRequest(type, id);
        }
    }

    private static Message.Hello hello(final JsonObject object) {
        final String bridge = text(object, "bridge", MAX_BRIDGE);
        String server = null;
        if (object.has("server")) {
            final String raw = string(object, "server");
            if (raw == null || (!raw.isEmpty() && !text(raw, MAX_SERVER))) {
                throw new IllegalArgumentException("server");
            }
            server = raw.isEmpty() ? null : raw;
        }
        final JsonElement requests = object.get("requests");
        if (!(requests instanceof final JsonPrimitive primitive) || !primitive.isBoolean()) {
            throw new IllegalArgumentException("requests");
        }
        String why = null;
        if (!primitive.getAsBoolean()) {
            why = string(object, "why");
            if (!HELLO_WHY.contains(why)) {
                throw new IllegalArgumentException("why");
            }
        }
        return new Message.Hello(bridge, server, primitive.getAsBoolean(), why);
    }

    private static Message.RequestRejected rejected(final JsonObject object) {
        final String id = string(object, "id");
        final String why = string(object, "why");
        if (id == null || (!id.isEmpty() && !ID.matcher(id).matches()) || !REJECTED_WHY.contains(why)) {
            throw new IllegalArgumentException("request-rejected");
        }
        return new Message.RequestRejected(id, why);
    }

    private static Message.States states(final JsonObject object) {
        final JsonElement groups = object.get("groups");
        if (groups == null || !groups.isJsonArray() || groups.getAsJsonArray().size() > MAX_GROUPS
            || !(object.get("at") instanceof final JsonPrimitive at && at.isNumber())) {
            throw new IllegalArgumentException("states");
        }
        return new Message.States(groups.getAsJsonArray().size());
    }

    private static String id(final JsonObject object, final String name) {
        final String id = string(object, name);
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException(name);
        }
        return id;
    }

    private static CountdownAction action(final JsonObject object) {
        final CountdownAction action = CountdownAction.parse(string(object, "action"));
        if (action == null) {
            throw new IllegalArgumentException("action");
        }
        return action;
    }

    private static int seconds(final JsonObject object) {
        final Long seconds = integer(object, "seconds");
        if (seconds == null || seconds < 1 || seconds > Durations.MAX_SECONDS) {
            throw new IllegalArgumentException("seconds");
        }
        return seconds.intValue();
    }

    private static long timestamp(final JsonObject object) {
        final Long ts = integer(object, "ts");
        if (ts == null || ts < 0) {
            throw new IllegalArgumentException("ts");
        }
        return ts;
    }

    private static @Nullable String reason(final JsonObject object) {
        return object.has("reason") ? text(object, "reason", MAX_REASON) : null;
    }

    private static String text(final JsonObject object, final String name, final int max) {
        final String value = string(object, name);
        if (!text(value, max)) {
            throw new IllegalArgumentException(name);
        }
        return value;
    }

    private static @Nullable String string(final JsonObject object, final String name) {
        final JsonElement element = object.get(name);
        return element instanceof final JsonPrimitive primitive && primitive.isString() ? primitive.getAsString() : null;
    }

    /** A whole JSON number ({@code 5}, also {@code 5.0}) in long range; anything else is null. */
    private static @Nullable Long integer(final JsonObject object, final String name) {
        final JsonElement element = object.get(name);
        if (!(element instanceof final JsonPrimitive primitive) || !primitive.isNumber()) {
            return null;
        }
        try {
            return new BigDecimal(primitive.getAsString()).longValueExact();
        } catch (final ArithmeticException | NumberFormatException e) {
            return null;
        }
    }
}
