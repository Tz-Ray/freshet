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
import java.util.Optional;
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
            unfinished += loseTheLogs(seed, "r", false) ? 1 : 0;
        }
        assertTrue(unfinished >= 3 && unfinished <= 17, unfinished + " of 20 old runs were still going on; both cases matter");
    }

    @Test
    void aNewRunUnderAnotherNameStarts() {
        for (long seed = 1; seed <= 20; seed++) {
            loseTheLogs(seed, "s", false);
        }
    }

    /** What the new leader hears first is that partitions of a run by this name are finished. They are the old run's. */
    @Test
    void whatTheOldClusterFinishedDoesNotCount() {
        for (long seed = 1; seed <= 20; seed++) {
            loseTheLogs(seed, "r", true);
        }
    }

    /**
     * @param soon to lose the logs once a part of the old run is finished, and to submit the new run before the workers have
     *     heard of the new cluster
     * @return whether the old run was still going on
     */
    private boolean loseTheLogs(long seed, String name, boolean soon) {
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
        if (soon) {
            for (int i = 0; i < 300 && view("r").parts().stream().noneMatch(RunView.Part::done); i++) {
                world.runUntil(world.time() + 100);
            }
        } else {
            world.runUntil(world.time() + seed * 1000);
        }
        boolean unfinished = view("r").state() == RunView.State.RUNNING;

        COORDINATORS.forEach(world::crash);
        disks++;
        COORDINATORS.forEach(world::restart);
        if (soon) {
            assertTrue(unfinished, "seed " + seed + ": the old run is over, so the workers have nothing to report");
        } else {
            world.runUntil(world.time() + 3000);
        }
        submit(name, NEW);
        for (int i = 0; i < 60 && view(name).state() == RunView.State.RUNNING; i++) {
            world.runUntil(world.time() + 1000);
        }
        String where = "seed " + seed + ", old run " + (unfinished ? "unfinished" : "finished");
        assertEquals(RunView.State.COMPLETE, view(name).state(), where);
        assertEquals(new SequentialRun(NEW.build(), NEW.steps()).fingerprint(), view(name).fingerprint(), where);
        return unfinished;
    }

    private Optional<Coordinator> anyLeader() {
        return coordinators.values().stream().filter(c -> world.isUp(c.id()) && c.isLeader()).findFirst();
    }

    private Coordinator leader() {
        return anyLeader().orElseThrow();
    }

    /** Asks from the moment that there is a leader, and again until one has accepted. */
    private void submit(String run, Scenario s) {
        Coordinator.Submitted[] answer = {null};
        int partitions = s.countPartitions();
        for (int i = 0; i < 1000 && answer[0] != Coordinator.Submitted.ACCEPTED; i++) {
            anyLeader().ifPresent(c -> c.submit(run, s, partitions, r -> answer[0] = r));
            world.runUntil(world.time() + 10);
        }
        assertEquals(Coordinator.Submitted.ACCEPTED, answer[0]);
    }

    private RunView view(String run) {
        RunView[] seen = {null};
        leader().run(run, (known, view) -> seen[0] = view);
        world.runUntil(world.time() + 100);
        return seen[0];
    }
}
