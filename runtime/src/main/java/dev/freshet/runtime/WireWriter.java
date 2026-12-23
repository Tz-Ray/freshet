package dev.freshet.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Grows a big-endian byte buffer. The counterpart of {@link WireReader}. */
public final class WireWriter {
    private byte[] buf = new byte[128];
    private int size;

    private ByteBuffer reserve(int n) {
        int needed = Math.addExact(size, n);
        if (needed > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, needed));
        }
        ByteBuffer slot = ByteBuffer.wrap(buf, size, n);
        size += n;
        return slot;
    }

    public WireWriter u8(int v) {
        reserve(1).put((byte) v);
        return this;
    }

    public WireWriter bool(boolean v) {
        return u8(v ? 1 : 0);
    }

    public WireWriter i32(int v) {
        reserve(4).putInt(v);
        return this;
    }

    public WireWriter i64(long v) {
        reserve(8).putLong(v);
        return this;
    }

    public WireWriter f64(double v) {
        return i64(Double.doubleToRawLongBits(v));
    }

    public WireWriter bytes(byte[] v) {
        i32(v.length);
        reserve(v.length).put(v);
        return this;
    }

    public WireWriter str(String v) {
        return bytes(v.getBytes(StandardCharsets.UTF_8));
    }

    public WireWriter doubles(double[] v) {
        i32(v.length);
        ByteBuffer slot = reserve(Math.multiplyExact(v.length, 8));
        for (double d : v) {
            slot.putDouble(d);
        }
        return this;
    }

    public byte[] toBytes() {
        return Arrays.copyOf(buf, size);
    }
}
