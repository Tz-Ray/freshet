package dev.freshet.raft;

import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.Map;
import java.util.TreeMap;

/** Named registers with write and compare-and-set. */
final class RegisterMachine implements StateMachine {
    final Map<Integer, Long> registers = new TreeMap<>();

    static byte[] write(int key, long value) {
        return new WireWriter().u8(1).i32(key).i64(value).toBytes();
    }

    static byte[] cas(int key, long expect, long value) {
        return new WireWriter().u8(2).i32(key).i64(expect).i64(value).toBytes();
    }

    long get(int key) {
        return registers.getOrDefault(key, 0L);
    }

    @Override
    public byte[] apply(long index, byte[] command) {
        WireReader r = new WireReader(command);
        int kind = r.u8();
        int key = r.i32();
        boolean ok = kind == 1 || get(key) == r.i64();
        if (ok) {
            registers.put(key, r.i64());
        }
        return new byte[] {(byte) (ok ? 1 : 0)};
    }

    @Override
    public byte[] snapshot() {
        WireWriter w = new WireWriter().i32(registers.size());
        registers.forEach((k, v) -> w.i32(k).i64(v));
        return w.toBytes();
    }

    @Override
    public void restore(byte[] snapshot) {
        registers.clear();
        WireReader r = new WireReader(snapshot);
        for (int n = r.count(12); n > 0; n--) {
            registers.put(r.i32(), r.i64());
        }
    }
}
