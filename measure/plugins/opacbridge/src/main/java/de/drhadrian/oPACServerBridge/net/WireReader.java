package de.drhadrian.oPACServerBridge.net;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Counterpart of {@link WireWriter}. Every read is bounds-checked and throws {@link WireException}. */
public final class WireReader {
    private final byte[] data;
    private int pos;

    public WireReader(byte[] data) {
        this.data = data;
    }

    public int remaining() {
        return data.length - pos;
    }

    private void need(int n) {
        if (n < 0 || pos + n > data.length) {
            throw new WireException("truncated message");
        }
    }

    public int readByte() {
        need(1);
        return data[pos++] & 0xFF;
    }

    public boolean readBoolean() {
        return readByte() != 0;
    }

    public int readInt() {
        need(4);
        int v = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
        pos += 4;
        return v;
    }

    public long readLong() {
        need(8);
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (data[pos + i] & 0xFF);
        }
        pos += 8;
        return v;
    }

    public int readVarInt() {
        int result = 0;
        for (int i = 0; i < 5; i++) {
            int b = readByte();
            result |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new WireException("VarInt too long");
    }

    public int readZigZag() {
        int n = readVarInt();
        return (n >>> 1) ^ -(n & 1);
    }

    public UUID readUuid() {
        long msb = readLong();
        long lsb = readLong();
        return new UUID(msb, lsb);
    }

    public String readUtf(int maxBytes) {
        int n = readVarInt();
        if (n < 0 || n > maxBytes) {
            throw new WireException("string too long: " + n);
        }
        need(n);
        String s = new String(data, pos, n, StandardCharsets.UTF_8);
        pos += n;
        return s;
    }
}
