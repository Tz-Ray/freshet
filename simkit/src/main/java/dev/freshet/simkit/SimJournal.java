package dev.freshet.simkit;

import dev.freshet.runtime.Journal;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/**
 * A disk that keeps what was synced and, on a crash, some prefix of what was not. The crash may come during any call. Torn
 * and damaged records are the business of the real journal's own test.
 */
public class SimJournal implements Journal {
    private List<byte[]> durable = new ArrayList<>();
    private final List<byte[]> buffered = new ArrayList<>();
    /** Runs before and after every write, and may throw to end the node there. */
    Runnable hazard = () -> { };

    @Override
    public List<byte[]> load() {
        List<byte[]> all = new ArrayList<>(durable);
        all.addAll(buffered);
        return all;
    }

    @Override
    public void append(byte[] record) {
        hazard.run();
        buffered.add(record.clone());
    }

    @Override
    public void sync() {
        hazard.run();
        durable.addAll(buffered);
        buffered.clear();
        hazard.run();
    }

    @Override
    public void rewrite(List<byte[]> records) {
        hazard.run();
        durable = new ArrayList<>(records);
        buffered.clear();
        hazard.run();
    }

    /** The operating system may have written some of the buffer before the power went. */
    void crash(RandomGenerator random) {
        int kept = random.nextInt(buffered.size() + 1);
        durable.addAll(buffered.subList(0, kept));
        buffered.clear();
    }
}
