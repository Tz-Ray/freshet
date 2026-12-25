package dev.freshet.raft;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * A leader that is cut off goes on leading, in its own eyes, for a moment after the others have elected a new one. What it
 * reads then may be out of date. On the rough network of {@link RaftTrial} this moment hardly ever comes, on a calm one nearly
 * always.
 */
class StaleReadTest {
    private static final List<String> IDS = List.of("n0", "n1", "n2");

    private final Map<String, RaftNode> nodes = new HashMap<>();
    private SimWorld world;

    @Test
    void aReplacedLeaderDoesNotAnswerReads() {
        int asked = 0;
        for (long seed = 1; seed <= 20; seed++) {
            world = new SimWorld(seed);
            for (String id : IDS) {
                world.add(id, env -> {
                    RaftNode node = new RaftNode(id, IDS, env, world.journal(id, SimJournal::new), new RegisterMachine(), RaftConfig.DEFAULT, RaftNode.Listener.NONE);
                    nodes.put(id, node);
                    return node;
                });
            }
            RaftNode old = nodes.get(waitForLeader(Set.of()));
            boolean[] before = {false};
            old.read(ok -> before[0] = ok);
            world.runUntil(world.time() + 100);
            assertTrue(before[0], "seed " + seed + ": a leader in touch with the others answers");

            String cutOff = IDS.stream().filter(id -> nodes.get(id) == old).findFirst().orElseThrow();
            world.isolate(Set.of(cutOff));
            boolean[] written = {false};
            nodes.get(waitForLeader(Set.of(cutOff))).propose(RegisterMachine.write(1, 1), (outcome, result) -> written[0] = outcome == RaftNode.Outcome.APPLIED);
            while (!written[0]) {
                world.runUntil(world.time() + 1);
            }
            if (old.isLeader()) {
                asked++;
                boolean[] stale = {false};
                old.read(ok -> stale[0] = ok);
                world.runUntil(world.time() + 5000);
                assertFalse(stale[0], "seed " + seed + ": " + cutOff + " answered a read without the write that came before it");
            }
        }
        assertTrue(asked >= 10, "only " + asked + " of 20 leaders still believed they were leading, so this shows nothing");
    }

    private String waitForLeader(Set<String> except) {
        for (int i = 0; i < 60_000; i++) {
            Optional<String> leader = IDS.stream().filter(id -> !except.contains(id) && nodes.get(id).isReady()).findFirst();
            if (leader.isPresent()) {
                return leader.get();
            }
            world.runUntil(world.time() + 1);
        }
        throw new AssertionError("no leader within a minute");
    }
}
