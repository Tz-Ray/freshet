package dev.freshet.raft;

import dev.freshet.runtime.Journal;
import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything Raft must not forget: the term, the vote, the latest snapshot and the entries after it.
 *
 * <p>Changes are buffered. {@link RaftNode} calls {@link #flush()} before any message that depends on them leaves.
 */
final class RaftLog {
    private static final int VOTE = 1;
    private static final int ENTRY = 2;
    private static final int CUT = 3;
    private static final int SNAPSHOT = 4;

    private final Journal journal;
    private final List<Entry> entries = new ArrayList<>();
    private long term;
    private String votedFor = "";
    private long snapshotIndex;
    private long snapshotTerm;
    private byte[] snapshot = {};
    private boolean dirty;

    RaftLog(Journal journal) {
        this.journal = journal;
        for (byte[] record : journal.load()) {
            WireReader r = new WireReader(record);
            switch (r.u8()) {
                case VOTE -> {
                    term = r.i64();
                    votedFor = r.str();
                }
                case ENTRY -> entries.add(new Entry(r.i64(), r.bytes()));
                case CUT -> cutInMemory(r.i64());
                case SNAPSHOT -> {
                    snapshotIndex = r.i64();
                    snapshotTerm = r.i64();
                    snapshot = r.bytes();
                    entries.clear();
                }
                default -> throw new WireReader.MalformedException("unknown log record");
            }
            r.end();
        }
    }

    long term() {
        return term;
    }

    /** Whom this node voted for in the current term, or an empty string. */
    String votedFor() {
        return votedFor;
    }

    long snapshotIndex() {
        return snapshotIndex;
    }

    long snapshotTerm() {
        return snapshotTerm;
    }

    byte[] snapshot() {
        return snapshot;
    }

    long lastIndex() {
        return snapshotIndex + entries.size();
    }

    long lastTerm() {
        return termAt(lastIndex());
    }

    long termAt(long index) {
        return index == snapshotIndex ? snapshotTerm : entry(index).term();
    }

    Entry entry(long index) {
        return entries.get(Math.toIntExact(index - snapshotIndex - 1));
    }

    /** Up to {@code max} entries starting at {@code from}. */
    List<Entry> from(long from, int max) {
        int start = Math.toIntExact(from - snapshotIndex - 1);
        return List.copyOf(entries.subList(start, Math.min(entries.size(), start + max)));
    }

    void vote(long newTerm, String candidate) {
        term = newTerm;
        votedFor = candidate;
        write(voteRecord());
    }

    void append(Entry e) {
        entries.add(e);
        write(entryRecord(e));
    }

    /** Drops this entry and all later ones. */
    void cutFrom(long index) {
        cutInMemory(index);
        write(new WireWriter().u8(CUT).i64(index).toBytes());
    }

    private void cutInMemory(long index) {
        entries.subList(Math.toIntExact(index - snapshotIndex - 1), entries.size()).clear();
    }

    /** Replaces everything up to {@code index} by a snapshot. Later entries stay if they continue from it. */
    void compact(long index, long indexTerm, byte[] state) {
        boolean continues = index <= lastIndex() && index >= snapshotIndex && termAt(index) == indexTerm;
        List<Entry> rest = continues ? new ArrayList<>(entries.subList(Math.toIntExact(index - snapshotIndex), entries.size())) : List.of();
        snapshotIndex = index;
        snapshotTerm = indexTerm;
        snapshot = state;
        entries.clear();
        entries.addAll(rest);
        List<byte[]> records = new ArrayList<>();
        records.add(voteRecord());
        records.add(new WireWriter().u8(SNAPSHOT).i64(index).i64(indexTerm).bytes(state).toBytes());
        for (Entry e : entries) {
            records.add(entryRecord(e));
        }
        journal.rewrite(records);
        dirty = false;
    }

    private byte[] voteRecord() {
        return new WireWriter().u8(VOTE).i64(term).str(votedFor).toBytes();
    }

    private static byte[] entryRecord(Entry e) {
        return new WireWriter().u8(ENTRY).i64(e.term()).bytes(e.command()).toBytes();
    }

    private void write(byte[] record) {
        journal.append(record);
        dirty = true;
    }

    void close() {
        journal.close();
    }

    void flush() {
        if (dirty) {
            journal.sync();
            dirty = false;
        }
    }
}
