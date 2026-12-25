package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.freshet.engine.EngineMessage.Address;
import dev.freshet.engine.EngineMessage.Flow;
import dev.freshet.engine.EngineMessage.Heartbeat;
import dev.freshet.engine.EngineMessage.Holding;
import dev.freshet.engine.EngineMessage.Need;
import dev.freshet.engine.EngineMessage.Plan;
import dev.freshet.engine.EngineMessage.RunPlan;
import dev.freshet.engine.EngineMessage.Slot;
import dev.freshet.hydro.Storm;
import dev.freshet.runtime.WireReader;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class MessageTest {
    private static final Scenario SCENARIO = new Scenario(1, 10, 3, 20, 900, new Storm(90, 0, 0, 30, 25, 40), 2, 5);

    /** Empty and one-letter names make the shortest messages there are, which a length check must still let through. */
    @Test
    void theShortestMessagesSurviveTheTrip() {
        for (String s : List.of("", "a", "a much longer name")) {
            for (EngineMessage m : List.of(
                    new Heartbeat(9, s, 5, 6, List.of(new Holding(s, 0, 1, true, false, 7), new Holding(s, 1, 1, false, true, 0))),
                    new Plan(9, 3, 4, 5, List.of(new RunPlan(s, SCENARIO, List.of(new Slot(s, 1), new Slot(s, 2)))), List.of(new Address(s, s))),
                    new Plan(9, 3, 4, 5, List.of(new RunPlan(s, SCENARIO, List.of())), List.of()),
                    new Need(9, s, 1, 2, 3, true))) {
                assertEquals(m, EngineMessage.decode(m.encode()));
            }
            Flow back = (Flow) EngineMessage.decode(new Flow(9, s, 1, 2, 3, new double[] {4}).encode());
            assertArrayEquals(new double[] {4}, back.flows());
        }
    }

    @Test
    void controlStateSurvivesASnapshot() {
        ControlState a = new ControlState();
        a.apply(1, ControlState.submit("r", SCENARIO, 2));
        a.apply(2, ControlState.submit("s", SCENARIO, 1));
        a.apply(3, ControlState.assign("r", 0, 1, ""));
        a.apply(4, ControlState.finish("r", 0, 5));
        a.apply(5, ControlState.cancel("s"));
        ControlState b = new ControlState();
        b.restore(a.snapshot());
        for (String run : List.of("r", "s")) {
            assertEquals(a.view(run), b.view(run));
        }
        assertEquals(RunView.State.RUNNING, b.view("r").state());
        assertEquals(RunView.State.CANCELLED, b.view("s").state());
        b.apply(6, ControlState.finish("r", 1, 6));
        assertEquals(RunView.State.COMPLETE, b.view("r").state());
        b.apply(7, ControlState.cancel("r"));
        assertEquals(RunView.State.COMPLETE, b.view("r").state(), "what has finished stays finished");
        assertEquals(ControlState.IGNORED, b.apply(8, ControlState.cancel("unknown"))[0]);
    }

    @Test
    void aClusterKeepsTheFirstIdItGets() {
        ControlState a = new ControlState();
        a.apply(1, ControlState.submit("r", SCENARIO, 2));
        byte[] now = a.snapshot();
        byte[] fromAnEarlierVersion = Arrays.copyOf(now, now.length - Long.BYTES);
        ControlState b = new ControlState();
        b.cluster = 5;
        b.restore(fromAnEarlierVersion);
        assertEquals(0, b.cluster, "a data directory of an earlier version still has to get one");
        assertEquals(a.view("r"), b.view("r"));
        assertEquals(ControlState.DONE, b.apply(2, ControlState.name(7))[0]);
        assertEquals(ControlState.IGNORED, b.apply(3, ControlState.name(8))[0]);
        a.restore(b.snapshot());
        assertEquals(7, a.cluster);
    }

    @Test
    void refusesWhatNoWorkerCouldHold() {
        Storm storm = SCENARIO.storm();
        for (double bad : new double[] {Double.NaN, Double.POSITIVE_INFINITY, -1e300}) {
            assertThrows(IllegalArgumentException.class, () -> new Storm(bad, 0, 0, 30, 25, 0));
            assertThrows(IllegalArgumentException.class, () -> new Storm(90, bad, 0, 30, 25, 0));
            assertThrows(IllegalArgumentException.class, () -> new Storm(90, 0, bad, 30, 25, 0));
            assertThrows(IllegalArgumentException.class, () -> new Storm(90, 0, 0, bad, 25, 0));
            assertThrows(IllegalArgumentException.class, () -> new Storm(90, 0, 0, 30, bad, 0));
            assertThrows(IllegalArgumentException.class, () -> new Storm(90, 0, 0, 30, 25, bad));
        }
        // One second per step makes a reach remember 100 kB of runoff still to come.
        assertThrows(IllegalArgumentException.class, () -> new Scenario(1, 20_000, 10, 100, 1, storm, 1, 10).countPartitions());
        assertThrows(IllegalArgumentException.class, () -> new Scenario(1, 100_000, 1, 1_000_000, 900, storm, 100, 10).countPartitions());
        assertEquals(SCENARIO.countPartitions(), new Partitioning(SCENARIO.build().network(), 2).count());
    }

    /** The limits rest on this estimate, so it has to be what a checkpoint really takes. */
    @Test
    void stateSizeIsWhatACheckpointTakes() {
        for (double dt : new double[] {5, 60, 900, 86_400}) {
            Scenario s = new Scenario(4, 60, 5, 10, dt, SCENARIO.storm(), 1, 10);
            dev.freshet.hydro.Hydrology h = s.build();
            PartitionTask t = new PartitionTask("r", 0, s, h, new Partitioning(h.network(), 1));
            long expected = 0;
            for (int i = 0; i < 60; i++) {
                expected += dev.freshet.hydro.Hydrology.stateBytes(h.network(), i, dt);
            }
            assertEquals(expected, t.checkpoint().get().state().length);
        }
    }

    /** However the work is cut into turns, the bits are the same. */
    @Test
    void turnsOfAnyLengthGiveTheSameBits() {
        Scenario s = new Scenario(9, 70, 5, 150, 900, SCENARIO.storm(), 1, 40);
        dev.freshet.hydro.Hydrology h = s.build();
        long expected = new dev.freshet.hydro.SequentialRun(h, s.steps()).fingerprint();
        for (int budget : new int[] {1, 63, 64, 65, 1000, 1_000_000}) {
            PartitionTask t = new PartitionTask("r", 0, s, h, new Partitioning(h.network(), 1));
            Checkpoint last = null;
            while (!t.finished()) {
                t.advance(budget);
                if (t.atCheckpoint() && (last == null || last.step() < t.step())) {
                    last = t.checkpoint().get();
                }
            }
            assertEquals(expected, t.fingerprint(), "turns of " + budget);
            PartitionTask copy = new PartitionTask("r", 0, s, h, new Partitioning(h.network(), 1));
            copy.advance(100); // leaves it in the middle of a block, which restoring must forget
            copy.restore(last);
            assertEquals(expected, copy.fingerprint());
        }
    }

    @Test
    void rejectsGarbage() {
        byte[] good = new Need(9, "run", 1, 2, 3, true).encode();
        for (int cut = 1; cut < good.length; cut++) {
            byte[] part = Arrays.copyOf(good, cut);
            assertThrows(WireReader.MalformedException.class, () -> EngineMessage.decode(part));
        }
        byte[] fromAnEarlierVersion = new dev.freshet.runtime.WireWriter().u8(EngineMessage.ENGINE).u8(4).str("run").i32(1).i32(2).i32(3).bool(true).toBytes();
        assertThrows(WireReader.MalformedException.class, () -> EngineMessage.decode(fromAnEarlierVersion));
    }
}
