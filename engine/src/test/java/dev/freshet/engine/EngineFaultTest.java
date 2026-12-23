package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.hydro.SequentialRun;
import dev.freshet.hydro.Storm;
import dev.freshet.raft.RaftNode;
import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.util.HashMap;
import java.util.List;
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

    /**
     * Nothing fails here, but the two workers have far more partitions than they can go through before a coordinator
     * would take a silent one for dead, and a basin that takes long to prepare. None may be taken away from them.
     */
    @Test
    void busyWorkersAreNotTakenForDead() {
        SimWorld world = new SimWorld(1);
        world.offloadMillis(20);
        List<String> ids = List.of("c0", "c1", "c2");
        Map<String, Coordinator> coordinators = new HashMap<>();
        SimRunStore store = new SimRunStore(world);
        for (String id : ids) {
            world.add(id, env -> {
                Coordinator c = new Coordinator(id, ids, env, world.journal(id, SimJournal::new), Coordinator.Config.DEFAULT, RaftNode.Listener.NONE);
                coordinators.put(id, c);
                return c;
            });
        }
        for (String id : List.of("w0", "w1")) {
            world.add(id, env -> new Worker(id, id, ids, env, store.as(env), new Worker.Config(200, 20_000, 0, 200), new Worker.Listener() {
                @Override
                public void computed(int reachSteps) {
                    world.busy(id, reachSteps / 50);
                }
            }));
        }
        Scenario s = new Scenario(3, 2000, 50, 400, 900, new Storm(90, 0, 0, 30, 25, 40), 300, 400);
        RunView[] seen = {null};
        world.at(3000, () -> coordinators.values().stream().filter(Coordinator::isLeader)
                .forEach(c -> c.submit("r", s, s.countPartitions(), r -> { })));
        for (int t = 4000; t < 60_000 && (seen[0] == null || seen[0].state() == RunView.State.RUNNING); t += 500) {
            world.runUntil(t);
            coordinators.values().stream().filter(Coordinator::isLeader).forEach(c -> c.run("r", (known, view) -> seen[0] = view));
        }
        assertEquals(RunView.State.COMPLETE, seen[0].state());
        assertEquals(new SequentialRun(s.build(), s.steps()).fingerprint(), seen[0].fingerprint());
        assertTrue(seen[0].parts().size() > 150, seen[0].parts().size() + " partitions");
        seen[0].parts().forEach(p -> assertEquals(1, p.epoch(), "times a partition was handed out"));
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
