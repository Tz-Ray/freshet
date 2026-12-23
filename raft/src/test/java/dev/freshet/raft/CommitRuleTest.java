package dev.freshet.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.runtime.Env;
import dev.freshet.simkit.SimJournal;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * Figure 8 of the Raft paper, from the leader's point of view. A majority holding an entry of an older term does not make
 * it safe: a node without it can still win an election and replace it. Random faults hardly ever line up for this.
 */
class CommitRuleTest {
    private static final class ManualEnv implements Env {
        long now;
        final List<Runnable> due = new ArrayList<>();

        @Override
        public long now() {
            return now;
        }

        @Override
        public void send(String to, byte[] payload) {}

        @Override
        public void schedule(long delayMillis, Runnable task) {
            due.add(task);
        }

        @Override
        public RandomGenerator random() {
            return RandomGenerator.of("L64X128MixRandom");
        }

        void pass(long millis) {
            now += millis;
            List<Runnable> run = List.copyOf(due);
            due.clear();
            run.forEach(Runnable::run);
        }
    }

    @Test
    void anEntryOfAnOlderTermWaitsForOneOfThisTerm() {
        SimJournal disk = new SimJournal();
        RaftLog before = new RaftLog(disk);
        before.vote(2, "");
        before.append(new Entry(1, RegisterMachine.write(1, 1)));
        before.append(new Entry(2, RegisterMachine.write(1, 2)));
        before.flush();

        ManualEnv env = new ManualEnv();
        RaftNode node = new RaftNode("n0", List.of("n0", "n1", "n2", "n3", "n4"), env, disk, new RegisterMachine(), RaftConfig.DEFAULT, RaftNode.Listener.NONE);
        env.pass(60_000);
        for (boolean trial : new boolean[] {true, false}) {
            node.onMessage("n1", new Message.VoteReply(3, true, trial).encode());
            node.onMessage("n2", new Message.VoteReply(3, true, trial).encode());
        }
        assertTrue(node.isLeader());

        node.onMessage("n1", new Message.AppendReply(3, true, 2, 1).encode());
        node.onMessage("n2", new Message.AppendReply(3, true, 2, 1).encode());
        assertEquals(0, node.applied(), "three of five hold entry 2, but nothing of term 3");

        node.onMessage("n1", new Message.AppendReply(3, true, 3, 1).encode());
        assertEquals(0, node.applied());
        node.onMessage("n2", new Message.AppendReply(3, true, 3, 1).encode());
        assertEquals(3, node.applied());
    }
}
