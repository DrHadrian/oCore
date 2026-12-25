package de.drhadrian.oPACServerBridge.net;

import de.drhadrian.oPACServerBridge.claims.ChunkPos;
import de.drhadrian.oPACServerBridge.claims.ClaimGroup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Wire protocol v1 between this plugin and the OPAC bridge client mod.
 * The byte layout of every message is documented in docs/PROTOCOL.md.
 */
public final class Protocol {
    private Protocol() {
    }

    public static final String CHANNEL = "opacbridge:main";
    public static final int VERSION = 1;

    // server -> client
    public static final int S2C_WELCOME = 0x01;
    public static final int S2C_OWNER = 0x02;
    public static final int S2C_SNAPSHOT_BEGIN = 0x03;
    public static final int S2C_CLAIMS = 0x04;
    public static final int S2C_SNAPSHOT_END = 0x05;
    public static final int S2C_RESULT = 0x06;
    public static final int S2C_LIMITS = 0x07;
    public static final int S2C_RESET = 0x08;
    public static final int S2C_CONTEXT = 0x09;

    // client -> server
    public static final int C2S_HELLO = 0x41;
    public static final int C2S_CLAIM_REQUEST = 0x42;

    // claim request actions
    public static final int ACTION_CLAIM = 0;
    public static final int ACTION_UNCLAIM = 1;

    // result status codes
    public static final int STATUS_OK = 0;
    public static final int STATUS_PARTIAL = 1;
    public static final int STATUS_ALREADY_CLAIMED = 2;
    public static final int STATUS_LIMIT_REACHED = 3;
    public static final int STATUS_NOT_OWNER = 4;
    public static final int STATUS_TOO_LARGE = 5;
    public static final int STATUS_TOO_FAR = 6;
    public static final int STATUS_UNKNOWN_DIMENSION = 7;
    public static final int STATUS_INVALID = 8;

    /** Owner value meaning "unclaimed" inside a CLAIMS message. */
    public static final UUID NIL = new UUID(0L, 0L);

    public static final int STATUS_NO_PERMISSION = 9;

    /** Upper bound of chunk entries in one CLAIMS frame. */
    public static final int MAX_FRAME_CHUNKS = 2000;
    /**
     * Byte budget of one CLAIMS frame. Bukkit's Messenger rejects plugin messages above 32766 bytes,
     * so frames are split well below that using conservative size estimates.
     */
    public static final int MAX_FRAME_BYTES = 24_000;
    private static final int GROUP_OVERHEAD = 21; // uuid (16) + VarInt chunk count (<= 5)
    private static final int CHUNK_BYTES = 10;    // two zigzag VarInts (<= 5 bytes each)
    public static final int MAX_STRING_BYTES = 256;
    // who the player is currently claiming as (CONTEXT message)
    public static final int CONTEXT_SELF = 0;
    public static final int CONTEXT_SERVER = 1;
    public static final int CONTEXT_PLAYER = 2;

    public static final int MAX_DIMENSION_BYTES = 128;

    // ---------------------------------------------------------------- server -> client

    public static byte[] welcome(int claimLimit, int maxDistanceChunks, boolean admin) {
        return new WireWriter().writeByte(S2C_WELCOME)
                .writeVarInt(VERSION)
                .writeVarInt(claimLimit)
                .writeVarInt(maxDistanceChunks)
                .writeBoolean(admin)
                .toByteArray();
    }

    public static byte[] owner(UUID id, String name, int rgb, String claimName) {
        return new WireWriter().writeByte(S2C_OWNER)
                .writeUuid(id)
                .writeUtf(name)
                .writeInt(rgb & 0xFFFFFF)
                .writeUtf(claimName == null ? "" : claimName)
                .toByteArray();
    }

    public static byte[] snapshotBegin(int totalClaims) {
        return new WireWriter().writeByte(S2C_SNAPSHOT_BEGIN).writeVarInt(totalClaims).toByteArray();
    }

    public static byte[] snapshotEnd() {
        return new WireWriter().writeByte(S2C_SNAPSHOT_END).toByteArray();
    }

    public static byte[] result(int requestId, int status, int changed, String message) {
        return new WireWriter().writeByte(S2C_RESULT)
                .writeVarInt(requestId)
                .writeByte(status)
                .writeVarInt(changed)
                .writeUtf(message == null ? "" : message)
                .toByteArray();
    }

    public static byte[] limits(int claimLimit, int maxDistanceChunks) {
        return new WireWriter().writeByte(S2C_LIMITS)
                .writeVarInt(claimLimit)
                .writeVarInt(maxDistanceChunks)
                .toByteArray();
    }

    /** Whom the receiving player claims for: themselves, the server, or another player (target id and name). */
    public static byte[] context(int kind, UUID target, String name) {
        return new WireWriter().writeByte(S2C_CONTEXT)
                .writeByte(kind)
                .writeUuid(target == null ? NIL : target)
                .writeUtf(name == null ? "" : name)
                .toByteArray();
    }

    public static byte[] reset() {
        return new WireWriter().writeByte(S2C_RESET).toByteArray();
    }

    /**
     * Encodes claim groups of one dimension into one or more CLAIMS frames, each holding at most
     * {@link #MAX_FRAME_CHUNKS} chunks and staying within {@link #MAX_FRAME_BYTES}. Used for
     * snapshots and for live deltas alike.
     */
    public static List<byte[]> claims(String dimension, List<ClaimGroup> groups) {
        int headerBytes = dimension.length() * 4 + 16; // id + dimension string + group count, worst case
        List<byte[]> frames = new ArrayList<>();
        List<ClaimGroup> current = new ArrayList<>();
        int currentChunks = 0;
        int currentBytes = headerBytes;
        for (ClaimGroup group : groups) {
            long[] chunks = group.chunks();
            int offset = 0;
            while (offset < chunks.length) {
                int room = (MAX_FRAME_BYTES - currentBytes - GROUP_OVERHEAD) / CHUNK_BYTES;
                if (room < 1 || currentChunks >= MAX_FRAME_CHUNKS) {
                    frames.add(encodeClaims(dimension, current));
                    current = new ArrayList<>();
                    currentChunks = 0;
                    currentBytes = headerBytes;
                    continue;
                }
                int take = Math.min(Math.min(chunks.length - offset, room), MAX_FRAME_CHUNKS - currentChunks);
                current.add(new ClaimGroup(group.owner(), Arrays.copyOfRange(chunks, offset, offset + take)));
                currentChunks += take;
                currentBytes += GROUP_OVERHEAD + take * CHUNK_BYTES;
                offset += take;
            }
        }
        if (!current.isEmpty()) {
            frames.add(encodeClaims(dimension, current));
        }
        return frames;
    }

    private static byte[] encodeClaims(String dimension, List<ClaimGroup> groups) {
        WireWriter w = new WireWriter().writeByte(S2C_CLAIMS).writeUtf(dimension).writeVarInt(groups.size());
        for (ClaimGroup group : groups) {
            w.writeUuid(group.owner()).writeVarInt(group.chunks().length);
            for (long chunk : group.chunks()) {
                w.writeZigZag(ChunkPos.x(chunk)).writeZigZag(ChunkPos.z(chunk));
            }
        }
        return w.toByteArray();
    }

    // ---------------------------------------------------------------- client -> server

    public record ClientHello(int protocolVersion, String bridgeVersion) {
    }

    /** Mirrors OPAC's ClaimActionRequest: action, dimension and a rectangle of chunks (inclusive). */
    public record ClaimRequest(int requestId, int action, String dimension, int left, int top, int right, int bottom) {
    }

    /** Decodes a HELLO body (the message id byte has already been consumed). */
    public static ClientHello decodeHello(WireReader r) {
        int version = r.readVarInt();
        String bridgeVersion = r.readUtf(MAX_STRING_BYTES);
        return new ClientHello(version, bridgeVersion);
    }

    /** Decodes a CLAIM_REQUEST body (the message id byte has already been consumed). */
    public static ClaimRequest decodeClaimRequest(WireReader r) {
        int requestId = r.readVarInt();
        if (requestId < 0) {
            throw new WireException("bad request id");
        }
        int action = r.readByte();
        if (action != ACTION_CLAIM && action != ACTION_UNCLAIM) {
            throw new WireException("bad action " + action);
        }
        String dimension = r.readUtf(MAX_DIMENSION_BYTES);
        int left = r.readZigZag();
        int top = r.readZigZag();
        int right = r.readZigZag();
        int bottom = r.readZigZag();
        if (left > right || top > bottom) {
            throw new WireException("inverted rectangle");
        }
        return new ClaimRequest(requestId, action, dimension, left, top, right, bottom);
    }
}
