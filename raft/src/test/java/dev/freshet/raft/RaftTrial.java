package dev.freshet.raft;

import dev.freshet.runtime.Env;
import dev.freshet.runtime.Program;
import dev.freshet.simkit.Chaos;
import dev.freshet.simkit.Linearizability;
import dev.freshet.simkit.Linearizability.Kind;
import dev.freshet.simkit.Linearizability.Op;
import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * One simulated life of a Raft group: clients read and write while machines crash, freeze and lose touch, then everything
 * is repaired. Raft's safety properties are checked at every step, and what clients saw is checked at the end.
 */
final class RaftTrial {
    private static final RaftConfig CONFIG = new RaftConfig(20, 400, 800, 80, 16, 40);
    private static final int CHAOS_MILLIS = 20_000;
    private static final int OPS_PER_KEY = 40;

    final SimWorld world;
    final Chaos chaos;
    int snapshotsInstalled;
    int answered;
    int unanswered;

    private final List<String> ids = new ArrayList<>();
    private final Map<String, RaftNode> nodes = new HashMap<>();
    private final Map<String, RegisterMachine> machines = new HashMap<>();
    private final Map<Long, String> leaders = new HashMap<>();
    private final Map<Long, byte[]> committed = new HashMap<>();
    private final Map<Integer, List<Op>> histories = new HashMap<>();
    private int nextKey;
    private long nextValue = 1;

    RaftTrial(long seed, Function<SimWorld, SimJournal> disk) {
        world = new SimWorld(seed);
        int size = world.random().nextBoolean() ? 3 : 5;
        for (int i = 0; i < size; i++) {
            ids.add("n" + i);
        }
        for (String id : ids) {
            world.add(id, env -> boot(id, env, disk));
        }
        chaos = new Chaos(world, ids, CHAOS_MILLIS);
        for (int c = 0; c < 5; c++) {
            client(CHAOS_MILLIS + 6000);
        }
        world.runUntil(CHAOS_MILLIS + 12_000);
        checkRecovered();
        histories.forEach((key, ops) -> {
            require(Linearizability.check(ops, 0), "register " + key + " is not linearizable: " + ops);
            for (Op op : ops) {
                if (op.ret() == Linearizability.NEVER) {
                    unanswered++;
                } else {
                    answered++;
                }
            }
        });
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    private Program boot(String id, Env env, Function<SimWorld, SimJournal> disk) {
        RegisterMachine registers = new RegisterMachine();
        machines.put(id, registers);
        StateMachine watched = new StateMachine() {
            @Override
            public byte[] apply(long index, byte[] command) {
                byte[] first = committed.putIfAbsent(index, command);
                require(first == null || Arrays.equals(first, command), "two different commands were committed at " + index);
                return registers.apply(index, command);
            }

            @Override
            public byte[] snapshot() {
                return registers.snapshot();
            }

            @Override
            public void restore(byte[] snapshot) {
                snapshotsInstalled++;
                registers.restore(snapshot);
            }
        };
        RaftNode node = new RaftNode(id, ids, env, world.journal(id, () -> disk.apply(world)), watched, CONFIG, (term, leading) -> {
            if (leading) {
                String other = leaders.putIfAbsent(term, id);
                require(other == null || other.equals(id), "term " + term + " has two leaders");
            }
        });
        nodes.put(id, node);
        return node;
    }

    /** One client doing one thing at a time, against whichever live node claims to lead. */
    private void client(long until) {
        world.at(world.random().nextInt(5, 250), () -> {
            if (world.time() < until) {
                operate(until);
            }
        });
    }

    private void operate(long until) {
        // A deposed leader may not know it yet, so two nodes can claim to lead. Ask any of them: that is the hard case.
        List<String> claimants = ids.stream().filter(id -> world.isUp(id) && nodes.get(id).isLeader()).toList();
        if (claimants.isEmpty()) {
            client(until);
            return;
        }
        String target = claimants.get(world.random().nextInt(claimants.size()));
        RaftNode node = nodes.get(target);
        RegisterMachine registers = machines.get(target);
        List<Op> history = histories.computeIfAbsent(nextKey, k -> new ArrayList<>());
        int key = nextKey;
        if (history.size() == OPS_PER_KEY - 1) {
            nextKey++;
        }
        int slot = history.size();
        long call = world.time();
        long value = nextValue++;
        long expect = registers.get(key);
        boolean[] done = {false};
        Runnable next = () -> {
            if (!done[0]) {
                done[0] = true;
                client(until);
            }
        };
        world.at(1500, next); // give up waiting; the operation stays open for ever
        switch (world.random().nextInt(3)) {
            case 0 -> {
                history.add(new Op(Kind.READ, call, Linearizability.NEVER, 0, 0, true));
                node.read(ok -> {
                    if (ok) {
                        history.set(slot, new Op(Kind.READ, call, world.time(), 0, registers.get(key), true));
                    }
                    next.run();
                });
            }
            case 1 -> {
                history.add(new Op(Kind.WRITE, call, Linearizability.NEVER, 0, value, true));
                node.propose(RegisterMachine.write(key, value), (outcome, result) -> {
                    if (outcome == RaftNode.Outcome.APPLIED) {
                        history.set(slot, new Op(Kind.WRITE, call, world.time(), 0, value, true));
                    }
                    next.run();
                });
            }
            default -> {
                history.add(new Op(Kind.CAS, call, Linearizability.NEVER, expect, value, true));
                node.propose(RegisterMachine.cas(key, expect, value), (outcome, result) -> {
                    if (outcome == RaftNode.Outcome.APPLIED) {
                        history.set(slot, new Op(Kind.CAS, call, world.time(), expect, value, result[0] == 1));
                    }
                    next.run();
                });
            }
        }
    }

    /** Six seconds after the last fault every node must agree, and the group must still accept work. */
    private void checkRecovered() {
        List<String> leading = ids.stream().filter(id -> nodes.get(id).isReady()).toList();
        require(leading.size() == 1, "leaders after recovery: " + leading);
        boolean[] applied = {false};
        nodes.get(leading.get(0)).propose(RegisterMachine.write(-1, 1), (o, r) -> applied[0] = o == RaftNode.Outcome.APPLIED);
        world.runUntil(world.time() + 1000);
        require(applied[0], "the recovered group did not commit a write");
        RegisterMachine first = machines.get(ids.get(0));
        for (String id : ids) {
            require(nodes.get(id).applied() == nodes.get(ids.get(0)).applied(), id + " lags behind");
            require(machines.get(id).registers.equals(first.registers), id + " ended up with different data");
        }
    }
}
