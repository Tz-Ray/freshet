package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.simkit.SimWorld;
import java.util.Map;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;

class EngineFaultTest {
    private static final int SEEDS = Integer.getInteger("freshet.seeds", 150);
    private static final long FIRST = Long.getLong("freshet.firstSeed", 1);

    @Test
    void failuresNeverChangeTheAnswer() {
        LongAdder crashes = new LongAdder();
        LongAdder resumed = new LongAdder();
        LongAdder moved = new LongAdder();
        LongAccumulator latest = new LongAccumulator(Math::max, 0);
        Map<Long, Throwable> failures = SimWorld.sweep(FIRST, SEEDS, seed -> {
            EngineTrial t = new EngineTrial(seed, SimRunStore::new);
            crashes.add(t.world.crashes());
            resumed.add(t.resumed);
            moved.add(t.restarted);
            latest.accumulate(t.lateness);
        });
        System.out.printf("engine: %d seeds, %d crashes, %d resumed from a checkpoint, %d partitions moved, slowest finish %d ms after the last fault%n",
                SEEDS, crashes.sum(), resumed.sum(), moved.sum(), latest.get());
        if (!failures.isEmpty()) {
            Map.Entry<Long, Throwable> first = failures.entrySet().iterator().next();
            throw new AssertionError(failures.size() + " seeds failed: " + failures.keySet() + "; seed " + first.getKey(), first.getValue());
        }
        assertTrue(resumed.sum() > SEEDS && moved.sum() > SEEDS && crashes.sum() > 5L * SEEDS);
    }

    /** Leaves out the values the partition below still needed. Two neighbours dying together must then lose water. */
    @Test
    void noticesCheckpointsThatForgetTheCarry() {
        assertCaught(world -> new SimRunStore(world) {
            @Override
            Checkpoint alter(Checkpoint c) {
                return new Checkpoint(c.run(), c.partition(), c.step(), c.state(), c.step(), new double[0], c.gauges(), c.summaries());
            }
        });
    }

    /** Flips the lowest bit of one stored flow, now and then: the smallest corruption there is. */
    @Test
    void noticesASingleWrongBit() {
        assertCaught(world -> new SimRunStore(world) {
            @Override
            Checkpoint alter(Checkpoint c) {
                double[] carry = c.carry().clone();
                if (carry.length > 0 && world.random().nextInt(4) == 0) {
                    carry[0] = Math.nextUp(carry[0]);
                }
                return new Checkpoint(c.run(), c.partition(), c.step(), c.state(), c.carryFrom(), carry, c.gauges(), c.summaries());
            }
        });
    }

    private static void assertCaught(java.util.function.Function<SimWorld, SimRunStore> broken) {
        Map<Long, Throwable> failures = SimWorld.sweep(1, 60, seed -> new EngineTrial(seed, broken));
        System.out.printf("engine: broken store caught by %d of 60 seeds, e.g. %s%n", failures.size(),
                failures.values().stream().map(Throwable::getMessage).findFirst().orElse("-"));
        assertFalse(failures.isEmpty(), "the simulation missed a broken store");
    }
}
