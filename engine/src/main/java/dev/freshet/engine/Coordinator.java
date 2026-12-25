package dev.freshet.engine;

import dev.freshet.engine.EngineMessage.Address;
import dev.freshet.engine.EngineMessage.Heartbeat;
import dev.freshet.engine.EngineMessage.Holding;
import dev.freshet.engine.EngineMessage.Plan;
import dev.freshet.engine.EngineMessage.RunPlan;
import dev.freshet.engine.EngineMessage.Slot;
import dev.freshet.raft.RaftConfig;
import dev.freshet.raft.RaftNode;
import dev.freshet.runtime.Env;
import dev.freshet.runtime.Journal;
import dev.freshet.runtime.Program;
import dev.freshet.runtime.WireReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

/**
 * Decides which worker computes what. Several run at once and agree through Raft; only the leader decides, and only
 * decisions are replicated. Heartbeats are not: a new leader hears from every worker within a moment.
 */
public final class Coordinator implements Program {
    /**
     * @param planMillis how often the leader reviews assignments
     * @param deadAfterMillis silence after which a worker is presumed dead. A wrong guess costs work, never correctness. A
     *     worker that no plan has reached for twice as long is treated the same: it talks but cannot be told anything
     * @param rebalanceMillis shortest time between two moves made only to even out the load
     */
    public record Config(int planMillis, int deadAfterMillis, int rebalanceMillis, RaftConfig raft) {
        public static final Config DEFAULT = new Config(100, 1500, 1000, RaftConfig.DEFAULT);
    }

    public enum Submitted { ACCEPTED, NOT_LEADER, CONFLICT, UNKNOWN }

    public enum Cancelled { ACCEPTED, NOT_LEADER, NO_SUCH_RUN, UNKNOWN }

    private static final int FORGET_MILLIS = 60_000;

    /** @param reachedAt when the latest plan was sent that this worker is known to have received */
    private record WorkerInfo(long heardAt, long reachedAt, String address, List<Holding> holdings) {}

    private record PartKey(String run, int partition) {}

    private final String id;
    private final Env env;
    private final Config config;
    private final ControlState state = new ControlState();
    private final RaftNode raft;
    private final Map<String, WorkerInfo> workers = new TreeMap<>();
    private final Set<PartKey> deciding = new HashSet<>();
    private long leadingSince;
    private long rebalancedAt;

    public Coordinator(String id, List<String> members, Env env, Journal journal, Config config, RaftNode.Listener listener) {
        this.id = id;
        this.env = env;
        this.config = config;
        raft = new RaftNode(id, members, new RaftChannel(env), journal, state, config.raft(), (term, leading) -> {
            workers.clear();
            deciding.clear();
            leadingSince = env.now();
            listener.leading(term, leading);
        });
        env.schedule(config.planMillis(), this::review);
    }

    /** Marks Raft's messages, so that they can share connections with the engine's. */
    private record RaftChannel(Env env) implements Env {
        @Override
        public long now() {
            return env.now();
        }

        @Override
        public void send(String to, byte[] payload) {
            byte[] framed = new byte[payload.length + 1];
            framed[0] = EngineMessage.RAFT;
            System.arraycopy(payload, 0, framed, 1, payload.length);
            env.send(to, framed);
        }

        @Override
        public void schedule(long delayMillis, Runnable task) {
            env.schedule(delayMillis, task);
        }

        @Override
        public RandomGenerator random() {
            return env.random();
        }
    }

    // --- For clients. Answers arrive on this node's thread.

    public String id() {
        return id;
    }

    public boolean isLeader() {
        return raft.isLeader();
    }

    /** The leader as far as this node knows, or an empty string. */
    public String leader() {
        return raft.leader();
    }

    public long term() {
        return raft.term();
    }

    /**
     * Starts a run. Submitting the same run again is harmless, so a client that got no answer can simply repeat itself.
     *
     * @param partitions from {@link Scenario#countPartitions()}, worked out by the caller because it can take a while
     */
    public void submit(String run, Scenario scenario, int partitions, Consumer<Submitted> reply) {
        if (!raft.isLeader()) {
            reply.accept(Submitted.NOT_LEADER);
            return;
        }
        raft.propose(ControlState.submit(run, scenario, partitions), (outcome, result) -> reply.accept(switch (outcome) {
            case APPLIED -> result[0] == ControlState.CONFLICT ? Submitted.CONFLICT : Submitted.ACCEPTED;
            case REFUSED -> Submitted.NOT_LEADER;
            case UNKNOWN -> Submitted.UNKNOWN;
        }));
    }

    /** Gives up on a run. What it has computed so far stays. A run that has ended already stays as it is. */
    public void cancel(String run, Consumer<Cancelled> reply) {
        if (!raft.isLeader()) {
            reply.accept(Cancelled.NOT_LEADER);
            return;
        }
        raft.propose(ControlState.cancel(run), (outcome, result) -> reply.accept(switch (outcome) {
            case APPLIED -> result[0] == ControlState.DONE ? Cancelled.ACCEPTED : Cancelled.NO_SUCH_RUN;
            case REFUSED -> Cancelled.NOT_LEADER;
            case UNKNOWN -> Cancelled.UNKNOWN;
        }));
    }

    /** Reads every run. The answer is null if this node cannot be sure it is current. */
    public void runs(Consumer<List<RunView>> reply) {
        raft.read(ok -> reply.accept(ok ? state.runs.keySet().stream().map(state::view).toList() : null));
    }

    /** Reads one run. {@code known} is false if this node cannot be sure; otherwise a null view means no such run. */
    public void run(String run, RunReply reply) {
        raft.read(ok -> reply.done(ok, ok ? state.view(run) : null));
    }

    @FunctionalInterface
    public interface RunReply {
        void done(boolean known, RunView view);
    }

    /** Workers heard from lately, by name, with the number of partitions they hold. Only the leader knows. */
    public Map<String, Integer> liveWorkers() {
        Map<String, Integer> live = new TreeMap<>();
        workers.forEach((id, w) -> {
            if (alive(w)) {
                live.put(id, w.holdings.size());
            }
        });
        return live;
    }

    /** Runs in a given state, as far as this node has applied the log. */
    public int countRuns(RunView.State wanted) {
        int n = 0;
        for (ControlState.Run run : state.runs.values()) {
            if (run.state() == wanted) {
                n++;
            }
        }
        return n;
    }

    // --- Workers.

    @Override
    public void onMessage(String from, byte[] payload) {
        if (payload.length == 0) {
            throw new WireReader.MalformedException("empty message");
        }
        if (payload[0] == EngineMessage.RAFT) {
            raft.onMessage(from, Arrays.copyOfRange(payload, 1, payload.length));
        } else if (EngineMessage.decode(payload) instanceof Heartbeat h && raft.isReady() && state.cluster != 0) {
            onHeartbeat(from, h);
        }
    }

    private void onHeartbeat(String worker, Heartbeat h) {
        WorkerInfo before = workers.get(worker);
        long reachedAt = before == null ? env.now() : before.reachedAt;
        boolean ours = h.cluster() == state.cluster;
        if (ours && h.planTerm() == raft.term()) {
            reachedAt = Math.max(reachedAt, h.planSentAt());
        }
        List<Holding> holdings = ours ? h.holdings() : List.of();
        workers.put(worker, new WorkerInfo(env.now(), reachedAt, h.address(), holdings));
        env.learnAddress(worker, h.address());
        for (Holding held : holdings) {
            ControlState.Run run = state.runs.get(held.run());
            if (run == null || !run.active()) {
                continue;
            }
            if (held.partition() < 0 || held.partition() >= run.done.length) {
                throw new WireReader.MalformedException("no partition " + held.partition() + " in run " + held.run());
            }
            if (held.diverged()) {
                decide(held.run(), held.partition(), ControlState.diverge(held.run()));
            } else if (held.finished() && !run.done[held.partition()]) {
                decide(held.run(), held.partition(), ControlState.finish(held.run(), held.partition(), held.fingerprint()));
            }
        }
        List<RunPlan> plans = new ArrayList<>();
        state.runs.forEach((id, run) -> {
            if (run.active()) {
                List<Slot> slots = new ArrayList<>();
                for (int p = 0; p < run.owner.length; p++) {
                    slots.add(new Slot(run.owner[p], run.epoch[p]));
                }
                plans.add(new RunPlan(id, run.scenario, slots));
            }
        });
        List<Address> addresses = new ArrayList<>();
        workers.forEach((id, w) -> addresses.add(new Address(id, w.address)));
        env.send(worker, new Plan(state.cluster, raft.term(), raft.applied(), env.now(), plans, addresses).encode());
    }

    private boolean alive(WorkerInfo w) {
        return env.now() - w.heardAt < config.deadAfterMillis() && env.now() - w.reachedAt < 2L * config.deadAfterMillis();
    }

    private void decide(String run, int partition, byte[] command) {
        PartKey key = new PartKey(run, partition);
        if (deciding.add(key)) {
            raft.propose(command, (outcome, result) -> deciding.remove(key));
        }
    }

    /** Hands partitions without a living owner to the least loaded worker, and now and then evens out the load. */
    private void review() {
        env.schedule(config.planMillis(), this::review);
        if (raft.isReady() && state.cluster == 0) {
            decide("", -1, ControlState.name(env.random().nextLong() | 1));
            return;
        }
        long now = env.now();
        // A new leader first gives every worker time to report. Otherwise it would take them all for dead.
        if (!raft.isReady() || now - leadingSince < config.deadAfterMillis()) {
            return;
        }
        workers.values().removeIf(w -> now - w.heardAt > FORGET_MILLIS);
        Map<String, Integer> load = new HashMap<>();
        workers.forEach((id, w) -> {
            if (alive(w)) {
                load.put(id, 0);
            }
        });
        if (load.isEmpty()) {
            return;
        }
        List<PartKey> homeless = new ArrayList<>();
        Map<String, PartKey> movable = new HashMap<>();
        state.runs.forEach((id, run) -> {
            for (int p = 0; run.active() && p < run.owner.length; p++) {
                PartKey key = new PartKey(id, p);
                if (load.computeIfPresent(run.owner[p], (w, n) -> n + 1) == null) {
                    homeless.add(key);
                } else if (!run.done[p]) {
                    movable.put(run.owner[p], key);
                }
            }
        });
        for (PartKey key : homeless) {
            String target = extreme(load, false);
            load.merge(target, 1, Integer::sum);
            assign(key, target);
        }
        if (homeless.isEmpty() && deciding.isEmpty() && now - rebalancedAt >= config.rebalanceMillis()) {
            String most = extreme(load, true);
            String least = extreme(load, false);
            if (load.get(most) - load.get(least) >= 2 && movable.containsKey(most)) {
                rebalancedAt = now;
                assign(movable.get(most), least);
            }
        }
    }

    private void assign(PartKey key, String worker) {
        long epoch = state.runs.get(key.run).epoch[key.partition] + 1;
        decide(key.run, key.partition, ControlState.assign(key.run, key.partition, epoch, worker));
    }

    @Override
    public void close() {
        raft.close();
    }

    private static String extreme(Map<String, Integer> load, boolean most) {
        String best = null;
        for (String w : new java.util.TreeSet<>(load.keySet())) {
            if (best == null || (most ? load.get(w) > load.get(best) : load.get(w) < load.get(best))) {
                best = w;
            }
        }
        return best;
    }
}
