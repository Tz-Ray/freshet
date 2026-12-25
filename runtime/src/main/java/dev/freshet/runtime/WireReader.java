package dev.freshet.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Reads what {@link WireWriter} wrote. Malformed input raises {@link MalformedException}, never a huge allocation. */
public final class WireReader {
    /** The bytes do not decode to a valid message. */
    public static final class MalformedException extends RuntimeException {
        public MalformedException(String message) {
            super(message);
        }
    }

    private final ByteBuffer in;

    public WireReader(byte[] data) {
        this.in = ByteBuffer.wrap(data);
    }

    public int u8() {
        need(1);
        return in.get() & 0xff;
    }

    public boolean bool() {
        return u8() != 0;
    }

    public int i32() {
        need(4);
        return in.getInt();
    }

    public long i64() {
        need(8);
        return in.getLong();
    }

    public double f64() {
        return Double.longBitsToDouble(i64());
    }

    public byte[] bytes() {
        byte[] out = new byte[count(1)];
        in.get(out);
        return out;
    }

    public String str() {
        return new String(bytes(), StandardCharsets.UTF_8);
    }

    public double[] doubles() {
        double[] out = new double[count(8)];
        for (int i = 0; i < out.length; i++) {
            out[i] = in.getDouble();
        }
        return out;
    }

    /** Reads an element count and checks that many elements of at least {@code minBytes} can still follow. */
    public int count(int minBytes) {
        int n = i32();
        if (n < 0 || (long) n * minBytes > in.remaining()) {
            throw new MalformedException("count " + n + " exceeds the " + in.remaining() + " bytes left");
        }
        return n;
    }

    public boolean atEnd() {
        return !in.hasRemaining();
    }

    public void end() {
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " trailing bytes");
        }
    }

    private void need(int n) {
        if (in.remaining() < n) {
            throw new MalformedException("needed " + n + " bytes, " + in.remaining() + " left");
        }
    }
}
