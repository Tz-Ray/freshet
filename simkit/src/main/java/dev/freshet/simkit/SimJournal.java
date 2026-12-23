package dev.freshet.simkit;

import dev.freshet.runtime.Journal;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/** A disk that keeps what was synced and, on a crash, some prefix of what was not. */
public class SimJournal implements Journal {
    private List<byte[]> durable = new ArrayList<>();
    private final List<byte[]> buffered = new ArrayList<>();

    @Override
    public List<byte[]> load() {
        List<byte[]> all = new ArrayList<>(durable);
        all.addAll(buffered);
        return all;
    }

    @Override
    public void append(byte[] record) {
        buffered.add(record.clone());
    }

    @Override
    public void sync() {
        durable.addAll(buffered);
        buffered.clear();
    }

    @Override
    public void rewrite(List<byte[]> records) {
        durable = new ArrayList<>(records);
        buffered.clear();
    }

    /** The operating system may have written some of the buffer before the power went. */
    void crash(RandomGenerator random) {
        int kept = random.nextInt(buffered.size() + 1);
        durable.addAll(buffered.subList(0, kept));
        buffered.clear();
    }
}
