package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.hydro.SequentialRun;
import dev.freshet.hydro.Storm;
import dev.freshet.raft.RaftNode;
import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** All coordinators lose their disks, and nobody restarts the workers, which still hold what the old cluster gave them. */
class LostLogsTest {
    private static final List<String> COORDINATORS = List.of("c0", "c1", "c2");
    private static final Scenario OLD = new Scenario(1, 60, 7, 300, 900, new Storm(90, 0, 0, 30, 25, 40), 5, 10);
    /** More partitions than the old one, so that looking them up in the old basin fails. */
    private static final Scenario NEW = new Scenario(2, 90, 7, 200, 900, new Storm(70, 0, 0, 30, 25, 10), 9, 10);

    private final Map<String, Coordinator> coordinators = new HashMap<>();
    private SimWorld world;
    private int disks;

    @Test
    void aNewRunUnderAnOldNameIsComputedAfresh() {
        int unfinished = 0;
        for (long seed = 1; seed <= 20; seed++) {
            unfinished += loseTheLogs(seed, "r") ? 1 : 0;
        }
        assertTrue(unfinished >= 3 && unfinished <= 17, unfinished + " of 20 old runs were still going on; both cases matter");
    }

    @Test
    void aNewRunUnderAnotherNameStarts() {
        for (long seed = 1; seed <= 20; seed++) {
            loseTheLogs(seed, "s");
        }
    }

    /** Returns whether the old run was still going on. */
    private boolean loseTheLogs(long seed, String name) {
        world = new SimWorld(seed);
        SimRunStore store = new SimRunStore(world);
        for (String id : COORDINATORS) {
            world.add(id, env -> {
                Coordinator c = new Coordinator(id, COORDINATORS, env, world.journal(id + "/" + disks, SimJournal::new),
                        Coordinator.Config.DEFAULT, RaftNode.Listener.NONE);
                coordinators.put(id, c);
                return c;
            });
        }
        world.offloadMillis(1000);
        for (String id : List.of("w0", "w1", "w2")) {
            world.add(id, env -> new Worker(id, id, COORDINATORS, env, store.as(env), new Worker.Config(200, 500, 20, 200), Worker.Listener.NONE));
        }
        world.runUntil(3000);
        if (seed % 2 == 0) { // so that the old cluster ends in a higher term than the new one begins with
            String first = leader().id();
            world.crash(first);
            world.runUntil(6000);
            world.restart(first);
        }
        submit("q", OLD); // so that its log is longer, too
        submit("r", OLD);
        world.runUntil(world.time() + seed * 1000);
        boolean unfinished = view("r").state() == RunView.State.RUNNING;

        COORDINATORS.forEach(world::crash);
        disks++;
        COORDINATORS.forEach(world::restart);
        world.runUntil(world.time() + 3000);
        submit(name, NEW);
        for (int i = 0; i < 60 && view(name).state() == RunView.State.RUNNING; i++) {
            world.runUntil(world.time() + 1000);
        }
        String where = "seed " + seed + ", old run " + (unfinished ? "unfinished" : "finished");
        assertEquals(RunView.State.COMPLETE, view(name).state(), where);
        assertEquals(new SequentialRun(NEW.build(), NEW.steps()).fingerprint(), view(name).fingerprint(), where);
        return unfinished;
    }

    private Coordinator leader() {
        return coordinators.values().stream().filter(c -> world.isUp(c.id()) && c.isLeader()).findFirst().orElseThrow();
    }

    private void submit(String run, Scenario s) {
        Coordinator.Submitted[] answer = {null};
        leader().submit(run, s, s.countPartitions(), r -> answer[0] = r);
        world.runUntil(world.time() + 100);
        assertEquals(Coordinator.Submitted.ACCEPTED, answer[0]);
    }

    private RunView view(String run) {
        RunView[] seen = {null};
        leader().run(run, (known, view) -> seen[0] = view);
        world.runUntil(world.time() + 100);
        return seen[0];
    }
}
