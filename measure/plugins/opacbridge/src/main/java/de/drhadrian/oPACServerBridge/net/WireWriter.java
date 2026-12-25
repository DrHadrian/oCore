package de.drhadrian.oPACServerBridge.net;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/**
 * Minimal writer that follows Minecraft's FriendlyByteBuf conventions so the client mod can read
 * the same bytes with FriendlyByteBuf: VarInt, UTF-8 strings prefixed by a VarInt byte length,
 * big-endian int/long, UUID as two longs. "ZigZag" is a VarInt of the zigzag-encoded value,
 * used for signed numbers (chunk coordinates are often negative).
 */
public final class WireWriter {
    private byte[] buf = new byte[128];
    private int len;

    private void ensure(int extra) {
        if (len + extra > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + extra));
        }
    }

    public WireWriter writeByte(int v) {
        ensure(1);
        buf[len++] = (byte) v;
        return this;
    }

    public WireWriter writeBoolean(boolean v) {
        return writeByte(v ? 1 : 0);
    }

    public WireWriter writeInt(int v) {
        ensure(4);
        buf[len++] = (byte) (v >>> 24);
        buf[len++] = (byte) (v >>> 16);
        buf[len++] = (byte) (v >>> 8);
        buf[len++] = (byte) v;
        return this;
    }

    public WireWriter writeLong(long v) {
        ensure(8);
        for (int shift = 56; shift >= 0; shift -= 8) {
            buf[len++] = (byte) (v >>> shift);
        }
        return this;
    }

    /** Unsigned-style VarInt, 1 to 5 bytes (same as FriendlyByteBuf.writeVarInt). */
    public WireWriter writeVarInt(int v) {
        while ((v & ~0x7F) != 0) {
            writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        return writeByte(v);
    }

    /** Signed VarInt using zigzag encoding: 0, -1, 1, -2, ... map to 0, 1, 2, 3, ... */
    public WireWriter writeZigZag(int v) {
        return writeVarInt((v << 1) ^ (v >> 31));
    }

    public WireWriter writeUuid(UUID id) {
        return writeLong(id.getMostSignificantBits()).writeLong(id.getLeastSignificantBits());
    }

    public WireWriter writeUtf(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(bytes.length);
        ensure(bytes.length);
        System.arraycopy(bytes, 0, buf, len, bytes.length);
        len += bytes.length;
        return this;
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(buf, len);
    }
}
