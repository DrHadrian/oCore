package de.drhadrian.oModControl.protocol;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * The messages between the oModControl client mod and this plugin on the channel
 * {@value #CHANNEL}, during the login's configuration phase.
 *
 * <pre>
 * client                                  server
 *   HELLO (companion, loader, game)  -->
 *                                    <--  CHALLENGE (nonce, rule version)
 *   REPORT part 1..n (nonce, entries) -->
 *                                    <--  VERDICT (result, actions)
 * </pre>
 *
 * Every message starts with its type (one byte) and {@link #VERSION} (short). Texts are UTF-8 with a
 * length (unsigned short) and a maximum per field; numbers are big-endian. A message with another
 * version, an unknown type, a value over its limit, or bytes left over is rejected with a
 * {@link ProtocolException}: the caller drops it, nothing else happens.
 *
 * <p>A client message must stay below {@link #MAX_CLIENT_MESSAGE} bytes (Minecraft's limit for
 * serverbound custom payloads), so the report is split into parts of at most
 * {@link #MAX_ENTRIES_PER_PART} entries.
 */
public final class Protocol {

    public static final String CHANNEL = "omodcontrol:check";
    /** Raised whenever the message format changes; both sides send it in every message. */
    public static final short VERSION = 1;

    /** Minecraft drops serverbound custom payloads above 32767 bytes. */
    public static final int MAX_CLIENT_MESSAGE = 32_767;
    public static final int MAX_ENTRIES_PER_PART = 150;
    public static final int MAX_PARTS = 20;
    public static final int NONCE_BYTES = 16;

    static final int MAX_ID = 128;
    static final int MAX_VERSION = 128;
    static final int MAX_FILE_NAME = 255;
    static final int MAX_NAME = 128;
    static final int MAX_URL = 512;
    static final int MAX_ACTIONS = 500;

    // message types
    static final byte HELLO = 1;
    static final byte CHALLENGE = 2;
    static final byte REPORT = 3;
    static final byte VERDICT = 4;

    private Protocol() {
    }

    // ================================================================== messages

    /** Any message on the channel. */
    public sealed interface Message permits Hello, Challenge, Report, Verdict {
    }

    /**
     * Client: the first message, as soon as the configuration phase starts.
     *
     * @param companion     the client mod's version
     * @param loader        the mod loader ({@code fabric})
     * @param loaderVersion the loader's version
     * @param gameVersion   the client's Minecraft version
     */
    public record Hello(String companion, String loader, String loaderVersion, String gameVersion) implements Message {
    }

    /**
     * Server: the answer to {@link Hello}.
     *
     * @param nonce       16 random bytes the report must carry
     * @param ruleVersion the rules' version (the client can cache them by it)
     */
    public record Challenge(byte[] nonce, long ruleVersion) implements Message {
        public Challenge {
            if (nonce.length != NONCE_BYTES) {
                throw new IllegalArgumentException("the nonce has " + NONCE_BYTES + " bytes");
            }
            nonce = nonce.clone();
        }

        @Override
        public byte[] nonce() {
            return this.nonce.clone();
        }
    }

    /**
     * Client: one part of the report.
     *
     * @param nonce   the challenge's nonce
     * @param part    which part this is, from 0
     * @param parts   how many parts there are
     * @param entries this part's entries
     */
    public record Report(byte[] nonce, int part, int parts, List<Entry> entries) implements Message {
        public Report {
            if (nonce.length != NONCE_BYTES) {
                throw new IllegalArgumentException("the nonce has " + NONCE_BYTES + " bytes");
            }
            nonce = nonce.clone();
            entries = List.copyOf(entries);
        }

        @Override
        public byte[] nonce() {
            return this.nonce.clone();
        }
    }

    /** What the server decided. */
    public enum Result {
        /** Everything fits; recommended mods or updates may still be listed. */
        OK,
        /** Something must change; the actions say what, the player is disconnected. */
        FIX,
        /** Not allowed to join (e.g. a modified file); the player is disconnected. */
        BLOCKED;

        static Result of(final int code) throws ProtocolException {
            final Result[] all = values();
            if (code < 0 || code >= all.length) {
                throw new ProtocolException("unknown result " + code);
            }
            return all[code];
        }
    }

    /** What the client mod should offer the player for one mod or pack. */
    public enum ActionType {
        /** A required mod is missing: download it. */
        INSTALL,
        /** A mod is older than allowed, or an update is available: download the newer file. */
        UPDATE,
        /** A mod or pack isn't allowed: move it out of the way. */
        DISABLE,
        /** A recommended mod that isn't installed (optional). */
        RECOMMEND;

        static ActionType of(final int code) throws ProtocolException {
            final ActionType[] all = values();
            if (code < 0 || code >= all.length) {
                throw new ProtocolException("unknown action " + code);
            }
            return all[code];
        }
    }

    /**
     * One thing the player should do.
     *
     * @param type      what
     * @param required  false for things that are only suggested
     * @param name      the mod's or pack's name to show
     * @param project   the Modrinth project id, or ""
     * @param version   the Modrinth version id to download, or ""
     * @param url       where the file is downloaded from, or ""
     * @param sha512    the expected hash of a download (hex), or of the file to disable, or ""
     * @param fileName  the file name of the download or of the file to disable
     */
    public record Action(ActionType type, boolean required, String name, String project, String version, String url, String sha512,
                         String fileName) {
    }

    /**
     * Server: the decision, sent before the player enters the world (or is disconnected).
     *
     * @param result      the decision
     * @param ruleVersion the rules it was made with
     * @param deadline    for required updates with a grace period: when they become mandatory (epoch ms), 0 for none
     * @param packUrl     where the server's modpack can be downloaded, or ""
     * @param actions     what the player should do
     */
    public record Verdict(Result result, long ruleVersion, long deadline, String packUrl, List<Action> actions) implements Message {
        public Verdict {
            actions = List.copyOf(actions);
        }
    }

    // ================================================================== writing

    public static byte[] encode(final Message message) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            switch (message) {
                case Hello h -> {
                    header(out, HELLO);
                    text(out, h.companion(), MAX_VERSION);
                    text(out, h.loader(), MAX_ID);
                    text(out, h.loaderVersion(), MAX_VERSION);
                    text(out, h.gameVersion(), MAX_VERSION);
                }
                case Challenge c -> {
                    header(out, CHALLENGE);
                    out.write(c.nonce());
                    out.writeLong(c.ruleVersion());
                }
                case Report r -> {
                    header(out, REPORT);
                    out.write(r.nonce());
                    out.writeByte(r.part());
                    out.writeByte(r.parts());
                    out.writeShort(r.entries().size());
                    for (final Entry e : r.entries()) {
                        out.writeByte(e.kind().ordinal());
                        text(out, e.id(), e.kind() == Entry.Kind.MOD ? MAX_ID : MAX_FILE_NAME);
                        text(out, e.version(), MAX_VERSION);
                        text(out, e.fileName(), MAX_FILE_NAME);
                        final byte[] hash = e.hashBytes();
                        out.writeBoolean(hash != null);
                        if (hash != null) {
                            out.write(hash);
                        }
                        text(out, e.parent(), MAX_ID);
                    }
                }
                case Verdict v -> {
                    header(out, VERDICT);
                    out.writeByte(v.result().ordinal());
                    out.writeLong(v.ruleVersion());
                    out.writeLong(v.deadline());
                    text(out, v.packUrl(), MAX_URL);
                    out.writeShort(v.actions().size());
                    for (final Action a : v.actions()) {
                        out.writeByte(a.type().ordinal());
                        out.writeBoolean(a.required());
                        text(out, a.name(), MAX_NAME);
                        text(out, a.project(), MAX_ID);
                        text(out, a.version(), MAX_ID);
                        text(out, a.url(), MAX_URL);
                        text(out, a.sha512(), 128);
                        text(out, a.fileName(), MAX_FILE_NAME);
                    }
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("writing to memory can't fail", e);
        }
        return bytes.toByteArray();
    }

    private static void header(final DataOutputStream out, final byte type) throws IOException {
        out.writeByte(type);
        out.writeShort(VERSION);
    }

    /** Writes a text; longer than its limit is a bug on this side and throws. */
    private static void text(final DataOutputStream out, final String value, final int maxChars) throws IOException {
        if (value.length() > maxChars) {
            throw new IllegalArgumentException("text longer than " + maxChars + " characters: " + value.substring(0, 40) + "…");
        }
        final byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        out.writeShort(utf8.length);
        out.write(utf8);
    }

    // ================================================================== reading

    /**
     * Reads a message. Client messages ({@link Hello}, {@link Report}) larger than
     * {@link #MAX_CLIENT_MESSAGE} are refused before anything is read.
     */
    public static Message decode(final byte[] data) throws ProtocolException {
        if (data.length < 3) {
            throw new ProtocolException("message too short (" + data.length + " bytes)");
        }
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        try {
            final byte type = in.readByte();
            final short version = in.readShort();
            if (version != VERSION) {
                throw new ProtocolException("protocol version " + version + ", this server speaks " + VERSION);
            }
            if ((type == HELLO || type == REPORT) && data.length > MAX_CLIENT_MESSAGE) {
                throw new ProtocolException("message too large (" + data.length + " bytes)");
            }
            final Message message = switch (type) {
                case HELLO -> new Hello(readText(in, MAX_VERSION), readText(in, MAX_ID), readText(in, MAX_VERSION), readText(in, MAX_VERSION));
                case CHALLENGE -> new Challenge(readBytes(in, NONCE_BYTES), in.readLong());
                case REPORT -> readReport(in);
                case VERDICT -> readVerdict(in);
                default -> throw new ProtocolException("unknown message type " + type);
            };
            if (in.available() > 0) {
                throw new ProtocolException(in.available() + " bytes left over");
            }
            return message;
        } catch (final EOFException e) {
            throw new ProtocolException("message cut off", e);
        } catch (final IOException e) {
            throw new ProtocolException("message unreadable: " + e.getMessage(), e);
        } catch (final IllegalArgumentException e) {
            throw new ProtocolException("invalid value: " + e.getMessage(), e);
        }
    }

    private static Report readReport(final DataInputStream in) throws IOException, ProtocolException {
        final byte[] nonce = readBytes(in, NONCE_BYTES);
        final int part = in.readUnsignedByte();
        final int parts = in.readUnsignedByte();
        if (parts < 1 || parts > MAX_PARTS || part >= parts) {
            throw new ProtocolException("part " + part + " of " + parts);
        }
        final int count = in.readUnsignedShort();
        if (count > MAX_ENTRIES_PER_PART) {
            throw new ProtocolException(count + " entries in one part, at most " + MAX_ENTRIES_PER_PART);
        }
        final List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final Entry.Kind kind = Entry.Kind.of(in.readUnsignedByte());
            final String id = readText(in, kind == Entry.Kind.MOD ? MAX_ID : MAX_FILE_NAME);
            final String version = readText(in, MAX_VERSION);
            final String fileName = readText(in, MAX_FILE_NAME);
            final @Nullable String hash = in.readBoolean() ? HexFormat.of().formatHex(readBytes(in, Entry.HASH_BYTES)) : null;
            final String parent = readText(in, MAX_ID);
            if (id.isEmpty()) {
                throw new ProtocolException("an entry without id");
            }
            if (kind != Entry.Kind.MOD && hash == null) {
                throw new ProtocolException("a pack without hash: " + id);
            }
            entries.add(new Entry(kind, id, version, fileName, hash, parent));
        }
        return new Report(nonce, part, parts, entries);
    }

    private static Verdict readVerdict(final DataInputStream in) throws IOException, ProtocolException {
        final Result result = Result.of(in.readUnsignedByte());
        final long ruleVersion = in.readLong();
        final long deadline = in.readLong();
        final String packUrl = readText(in, MAX_URL);
        final int count = in.readUnsignedShort();
        if (count > MAX_ACTIONS) {
            throw new ProtocolException(count + " actions");
        }
        final List<Action> actions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            actions.add(new Action(ActionType.of(in.readUnsignedByte()), in.readBoolean(), readText(in, MAX_NAME), readText(in, MAX_ID),
                readText(in, MAX_ID), readText(in, MAX_URL), readText(in, 128), readText(in, MAX_FILE_NAME)));
        }
        return new Verdict(result, ruleVersion, deadline, packUrl, actions);
    }

    private static byte[] readBytes(final DataInputStream in, final int length) throws IOException {
        final byte[] out = new byte[length];
        in.readFully(out);
        return out;
    }

    /** Reads a text and checks its limit (in characters, after decoding). */
    private static String readText(final DataInputStream in, final int maxChars) throws IOException, ProtocolException {
        final int length = in.readUnsignedShort();
        if (length > maxChars * 4) {
            throw new ProtocolException("text of " + length + " bytes, at most " + maxChars + " characters allowed");
        }
        final String value = new String(readBytes(in, length), StandardCharsets.UTF_8);
        if (value.length() > maxChars) {
            throw new ProtocolException("text of " + value.length() + " characters, at most " + maxChars + " allowed");
        }
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '�') {
                throw new ProtocolException("control or invalid characters in a text");
            }
        }
        return value;
    }
}
