package dev.freshet.raft;

import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.ArrayList;
import java.util.List;

/** What Raft nodes say to each other. */
sealed interface Message {
    long term();

    /** @param trial asks whether the vote would be granted, without starting an election */
    record VoteRequest(long term, long lastIndex, long lastTerm, boolean trial) implements Message {}

    record VoteReply(long term, boolean granted, boolean trial) implements Message {}

    /** @param round echoed by the reply, which proves the sender still led when the round began */
    record Append(long term, long prevIndex, long prevTerm, List<Entry> entries, long commit, long round) implements Message {}

    /** @param index on success the last entry known to match, otherwise where the leader should retry from */
    record AppendReply(long term, boolean success, long index, long round) implements Message {}

    record Snapshot(long term, long index, long indexTerm, byte[] state, long round) implements Message {}

    default byte[] encode() {
        WireWriter w = new WireWriter();
        switch (this) {
            case VoteRequest m -> w.u8(1).i64(m.term).i64(m.lastIndex).i64(m.lastTerm).bool(m.trial);
            case VoteReply m -> w.u8(2).i64(m.term).bool(m.granted).bool(m.trial);
            case Append m -> {
                w.u8(3).i64(m.term).i64(m.prevIndex).i64(m.prevTerm).i64(m.commit).i64(m.round).i32(m.entries.size());
                for (Entry e : m.entries) {
                    w.i64(e.term()).bytes(e.command());
                }
            }
            case AppendReply m -> w.u8(4).i64(m.term).bool(m.success).i64(m.index).i64(m.round);
            case Snapshot m -> w.u8(5).i64(m.term).i64(m.index).i64(m.indexTerm).bytes(m.state).i64(m.round);
        }
        return w.toBytes();
    }

    static Message decode(byte[] data) {
        WireReader r = new WireReader(data);
        Message m = switch (r.u8()) {
            case 1 -> new VoteRequest(r.i64(), r.i64(), r.i64(), r.bool());
            case 2 -> new VoteReply(r.i64(), r.bool(), r.bool());
            case 3 -> {
                long term = r.i64();
                long prevIndex = r.i64();
                long prevTerm = r.i64();
                long commit = r.i64();
                long round = r.i64();
                int n = r.count(12);
                List<Entry> entries = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    entries.add(new Entry(r.i64(), r.bytes()));
                }
                yield new Append(term, prevIndex, prevTerm, entries, commit, round);
            }
            case 4 -> new AppendReply(r.i64(), r.bool(), r.i64(), r.i64());
            case 5 -> new Snapshot(r.i64(), r.i64(), r.i64(), r.bytes(), r.i64());
            default -> throw new WireReader.MalformedException("unknown raft message");
        };
        r.end();
        return m;
    }
}
