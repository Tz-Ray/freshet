package dev.freshet.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class RaftSafetyTest {
    private static final int SEEDS = Integer.getInteger("freshet.seeds", 150);
    private static final long FIRST = Long.getLong("freshet.firstSeed", 1);

    @Test
    void staysCorrectWhileMachinesFail() {
        LongAdder crashes = new LongAdder();
        LongAdder partitions = new LongAdder();
        LongAdder snapshots = new LongAdder();
        LongAdder answered = new LongAdder();
        LongAdder unanswered = new LongAdder();
        Map<Long, Throwable> failures = SimWorld.sweep(FIRST, SEEDS, seed -> {
            RaftTrial t = new RaftTrial(seed, w -> new SimJournal());
            crashes.add(t.world.crashes());
            partitions.add(t.chaos.partitions());
            snapshots.add(t.snapshotsInstalled);
            answered.add(t.answered);
            unanswered.add(t.unanswered);
        });
        System.out.printf("raft: %d seeds, %d crashes, %d partitions, %d snapshots restored, %d operations answered, %d left unknown%n",
                SEEDS, crashes.sum(), partitions.sum(), snapshots.sum(), answered.sum(), unanswered.sum());
        report(failures);
        // Guards against a simulation that passes because nothing happened in it.
        assertTrue(crashes.sum() > 5L * SEEDS && partitions.sum() > SEEDS && snapshots.sum() > SEEDS / 2 && answered.sum() > 50L * SEEDS);
    }

    /** The checks above are only worth something if they notice a broken node. Break it, in ways real systems have been. */
    @Test
    void noticesADiskThatOnlyPretendsToSync() {
        assertCaught(w -> new SimJournal() {
            @Override
            public void sync() {}
        });
    }

    @Test
    void noticesAForgottenVote() {
        assertCaught(w -> new SimJournal() {
            @Override
            public void append(byte[] record) {
                if (record[0] != 1) { // a term or vote record
                    super.append(record);
                }
            }
        });
    }

    /**
     * Sends its messages first and syncs right after, in the same instant. Only a crash inside the sync itself shows that
     * this is wrong.
     */
    @Test
    void noticesAnswersSentBeforeTheSync() {
        assertCaught(w -> new SimJournal() {
            @Override
            public void sync() {
                w.at(0, super::sync);
            }
        });
    }

    private static void assertCaught(Function<SimWorld, SimJournal> brokenDisk) {
        Map<Long, Throwable> failures = SimWorld.sweep(1, 600, seed -> new RaftTrial(seed, brokenDisk));
        System.out.printf("raft: broken disk caught by %d of 600 seeds, e.g. %s%n", failures.size(),
                failures.values().stream().map(Throwable::getMessage).findFirst().map(m -> m.length() > 90 ? m.substring(0, 90) : m).orElse("-"));
        assertFalse(failures.isEmpty(), "the simulation missed a broken disk");
    }

    /** In these runs many clients never got an answer, and the check of what they saw once ran out of memory. */
    @Test
    void checksRunsWithManyLostAnswers() {
        for (long seed : new long[] {4137, 4463}) {
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> new RaftTrial(seed, w -> new SimJournal()), "seed " + seed);
        }
    }

    @Test
    void replaysExactly() {
        assertEquals(new RaftTrial(42, w -> new SimJournal()).world.trace(), new RaftTrial(42, w -> new SimJournal()).world.trace());
    }

    private static void report(Map<Long, Throwable> failures) {
        if (!failures.isEmpty()) {
            Map.Entry<Long, Throwable> first = failures.entrySet().iterator().next();
            throw new AssertionError(failures.size() + " seeds failed: " + failures.keySet() + "; seed " + first.getKey(), first.getValue());
        }
    }
}
