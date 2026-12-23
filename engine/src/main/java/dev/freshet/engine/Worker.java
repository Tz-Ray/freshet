package dev.freshet.engine;

import dev.freshet.engine.EngineMessage.Flow;
import dev.freshet.engine.EngineMessage.Heartbeat;
import dev.freshet.engine.EngineMessage.Holding;
import dev.freshet.engine.EngineMessage.Need;
import dev.freshet.engine.EngineMessage.Plan;
import dev.freshet.engine.EngineMessage.RunPlan;
import dev.freshet.engine.EngineMessage.Slot;
import dev.freshet.hydro.Hydrology;
import dev.freshet.runtime.Env;
import dev.freshet.runtime.Program;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Computes the partitions the coordinators give it, passes flow to the workers below, and saves checkpoints.
 *
 * <p>One worker uses one core. It works in short turns so that messages never wait long. More cores means more workers.
 */
public final class Worker implements Program {
    /**
     * @param turn reach-steps computed before looking at messages again
     * @param pauseMillis rest between turns. Zero in production; simulations use it to make computing take time
     * @param retryMillis how long to wait for flow, or for the store, before asking again
     */
    public record Config(int heartbeatMillis, int turn, int pauseMillis, int retryMillis) {
        public static final Config DEFAULT = new Config(200, 50_000, 0, 200);
    }

    /** Observes the work, for metrics. */
    public interface Listener {
        Listener NONE = new Listener() {};

        default void computed(int reachSteps) {}

        default void saved(int bytes) {}

        /** A partition was taken over from a checkpoint instead of from the beginning. */
        default void resumed(String run, int partition, int step) {}

        default void diverged(String run, int partition, int step) {}
    }

    private static final int MAX_FLOWS_PER_MESSAGE = 2048;

    private record Key(String run, int partition) implements Comparable<Key> {
        @Override
        public int compareTo(Key o) {
            int c = run.compareTo(o.run);
            return c != 0 ? c : Integer.compare(partition, o.partition);
        }
    }

    /** What every partition of a run shares. */
    private record Prepared(Scenario scenario, Hydrology hydrology, Partitioning parts) {}

    private static final class Task {
        final Key key;
        final Prepared prepared;
        final PartitionTask compute;
        long epoch;
        boolean loaded;
        boolean saving;
        boolean diverged;
        int captured;
        int saved;
        int sent;
        Long fingerprint;
        final long[] askedAt;

        Task(Key key, long epoch, Prepared prepared) {
            this.key = key;
            this.epoch = epoch;
            this.prepared = prepared;
            compute = new PartitionTask(key.run, key.partition, prepared.scenario, prepared.hydrology, prepared.parts);
            askedAt = new long[compute.inputs().length];
            java.util.Arrays.fill(askedAt, Long.MIN_VALUE / 2);
        }

        boolean finished() {
            return saved == prepared.scenario.steps();
        }

        long fingerprint() {
            if (fingerprint == null) {
                fingerprint = compute.fingerprint();
            }
            return fingerprint;
        }
    }

    private final String id;
    private final String address;
    private final List<String> coordinators;
    private final Env env;
    private final RunStore store;
    private final Config config;
    private final Listener listener;

    private final Map<Key, Task> tasks = new TreeMap<>();
    private final Map<String, Prepared> prepared = new HashMap<>();
    private final Set<String> preparing = new HashSet<>();
    private Map<String, RunPlan> plans = Map.of();
    private long planTerm = -1;
    private long planVersion = -1;
    private boolean turnScheduled;

    /** @param address where other nodes can reach this one, in whatever form the transport understands */
    public Worker(String id, String address, List<String> coordinators, Env env, RunStore store, Config config, Listener listener) {
        this.id = id;
        this.address = address;
        this.coordinators = List.copyOf(coordinators);
        this.env = env;
        this.store = store;
        this.config = config;
        this.listener = listener;
        env.schedule(0, this::heartbeat);
        env.schedule(config.retryMillis(), this::chase);
    }

    private void heartbeat() {
        env.schedule(config.heartbeatMillis(), this::heartbeat);
        List<Holding> holdings = new ArrayList<>();
        for (Task t : tasks.values()) {
            long fingerprint = t.finished() ? t.fingerprint() : 0;
            holdings.add(new Holding(t.key.run, t.key.partition, t.epoch, t.saved, t.finished(), t.diverged, fingerprint));
        }
        byte[] beat = new Heartbeat(address, holdings).encode();
        for (String c : coordinators) {
            env.send(c, beat);
        }
    }

    @Override
    public void onMessage(String from, byte[] payload) {
        switch (EngineMessage.decode(payload)) {
            case Plan m when coordinators.contains(from) -> onPlan(m);
            case Flow m -> onFlow(m);
            case Need m -> onNeed(m);
            default -> { }
        }
    }

    /** Whether a coordinator has told this worker what to do since it started. */
    public boolean hasPlan() {
        return planTerm >= 0;
    }

    public int partitionsHeld() {
        return tasks.size();
    }

    // --- Taking and giving up partitions.

    private void onPlan(Plan m) {
        if (m.term() < planTerm || m.term() == planTerm && m.version() < planVersion) {
            return;
        }
        planTerm = m.term();
        planVersion = m.version();
        m.addresses().forEach(a -> env.learnAddress(a.worker(), a.address()));
        plans = new TreeMap<>();
        m.runs().forEach(p -> plans.put(p.run(), p));
        prepared.keySet().retainAll(plans.keySet());
        tasks.keySet().removeIf(k -> !ownerOf(k.run, k.partition).equals(id));
        m.runs().forEach(this::takeUp);
    }

    /** Starts whatever this worker owns of a run and has not started yet. */
    private void takeUp(RunPlan plan) {
        String run = plan.run();
        for (int p = 0; p < plan.slots().size(); p++) {
            Slot slot = plan.slots().get(p);
            if (!slot.worker().equals(id)) {
                continue;
            }
            Prepared shared = prepared.get(run);
            if (shared == null) {
                if (preparing.add(run)) {
                    env.offload(() -> prepare(plan.scenario()), result -> {
                        preparing.remove(run);
                        if (plans.containsKey(run)) {
                            prepared.put(run, result);
                            takeUp(plans.get(run));
                        }
                    });
                }
                return;
            }
            Key key = new Key(run, p);
            Task t = tasks.get(key);
            if (t == null) {
                t = new Task(key, slot.epoch(), shared);
                tasks.put(key, t);
                load(t);
            }
            t.epoch = slot.epoch();
        }
    }

    private static Prepared prepare(Scenario s) {
        Hydrology h = s.build();
        return new Prepared(s, h, new Partitioning(h.network(), s.partitions()));
    }

    private String ownerOf(String run, int partition) {
        RunPlan plan = plans.get(run);
        return plan == null || partition < 0 ? "" : plan.slots().get(partition).worker();
    }

    private boolean gone(Task t) {
        return tasks.get(t.key) != t;
    }

    private void load(Task t) {
        store.latest(t.key.run, t.key.partition, result -> {
            if (gone(t)) {
                return;
            }
            if (result.found() == null) {
                env.schedule(config.retryMillis(), () -> {
                    if (!gone(t)) {
                        load(t);
                    }
                });
                return;
            }
            result.found().filter(c -> c.step() > t.compute.step()).ifPresent(c -> {
                t.compute.restore(c);
                t.saved = t.captured = c.step();
                t.sent = t.compute.outletTo();
                listener.resumed(t.key.run, t.key.partition, c.step());
            });
            t.loaded = true;
            askForMissing(t);
            wake();
        });
    }

    // --- Computing.

    private void wake() {
        if (!turnScheduled) {
            turnScheduled = true;
            env.schedule(config.pauseMillis(), this::turn);
        }
    }

    private void turn() {
        turnScheduled = false;
        boolean progress = false;
        for (Task t : List.copyOf(tasks.values())) {
            progress |= work(t);
        }
        if (progress) {
            wake();
        }
    }

    private boolean work(Task t) {
        if (!t.loaded || t.diverged) {
            return false;
        }
        if (t.compute.atCheckpoint() && t.compute.step() > t.captured) {
            if (t.saving) {
                return false; // the previous one is still on its way
            }
            t.captured = t.compute.step();
            t.saving = true;
            save(t, t.compute.checkpoint());
        }
        int taken = t.compute.advance(Math.max(1, config.turn() / t.compute.size()));
        if (taken == 0) {
            return false;
        }
        listener.computed(taken * t.compute.size());
        push(t, t.sent);
        return true;
    }

    private void save(Task t, Checkpoint c) {
        store.save(c, result -> {
            if (gone(t)) {
                return;
            }
            switch (result) {
                case OK -> {
                    t.saving = false;
                    t.saved = Math.max(t.saved, c.step());
                    listener.saved(c.state().length);
                    for (int k = 0; k < t.compute.inputs().length; k++) {
                        need(t, k, false);
                    }
                    wake();
                }
                case FAILED -> env.schedule(config.retryMillis(), () -> {
                    if (!gone(t)) {
                        save(t, c);
                    }
                });
                case DIVERGED -> diverged(t);
            }
        });
    }

    private void diverged(Task t) {
        t.diverged = true;
        listener.diverged(t.key.run, t.key.partition, t.compute.step());
    }

    // --- Flow between partitions. Losing any of these messages only costs time: the side that lacks something asks again.

    /**
     * Sends outlet values from the given step on to whoever computes the partition below. With nothing left to send, the
     * message still goes out: what it says about {@code kept} may be the only thing that gets an overtaken worker moving.
     */
    private void push(Task t, int from) {
        int below = t.prepared.parts.downstream(t.key.partition);
        if (below < 0) {
            return;
        }
        String owner = ownerOf(t.key.run, below);
        int first = from;
        do {
            int last = Math.min(t.compute.outletTo(), first + MAX_FLOWS_PER_MESSAGE);
            double[] flows = t.compute.outlet(first, last);
            env.send(owner, new Flow(t.key.run, t.key.partition, t.compute.outletFrom(), first, flows).encode());
            first = last;
        } while (first < t.compute.outletTo());
        t.sent = t.compute.outletTo();
    }

    private void onFlow(Flow m) {
        Prepared shared = prepared.get(m.run());
        Task t = shared == null ? null : tasks.get(new Key(m.run(), shared.parts.downstream(m.partition())));
        if (t == null || !t.loaded || t.diverged) {
            return;
        }
        int k = t.compute.inputOf(m.partition());
        if (m.kept() > t.compute.wants(k)) {
            // Values this side still needs were released. That happens only after a checkpoint beyond them was saved: by a
            // previous owner that was slow, not dead. Its checkpoint is as good as ours, so continue from there.
            t.loaded = false;
            load(t);
            return;
        }
        boolean old = m.firstStep() < t.compute.wants(k);
        if (!t.compute.offer(m.partition(), m.firstStep(), m.flows())) {
            diverged(t);
            return;
        }
        if (old) {
            // The sender does not know how far this side is. It may be a replacement redoing work that was used long ago,
            // and it will stop at its window unless told.
            need(t, k, false);
        }
        wake();
    }

    private void need(Task t, int k, boolean resend) {
        int above = t.compute.inputs()[k];
        if (resend) {
            t.askedAt[k] = env.now();
        }
        env.send(ownerOf(t.key.run, above), new Need(t.key.run, above, t.compute.wants(k), t.saved, resend).encode());
    }

    private void onNeed(Need m) {
        Task t = tasks.get(new Key(m.run(), m.partition()));
        if (t == null || !t.loaded || t.diverged) {
            return;
        }
        t.compute.release(m.saved());
        if (m.resend() && m.next() < t.compute.outletTo()) {
            push(t, Math.max(m.next(), t.compute.outletFrom()));
        }
        wake();
    }

    private void askForMissing(Task t) {
        for (int k = 0; k < t.askedAt.length; k++) {
            boolean starved = t.compute.wants(k) <= t.compute.step() && !t.compute.finished();
            if (starved && env.now() - t.askedAt[k] >= config.retryMillis()) {
                need(t, k, true);
            }
        }
    }

    private void chase() {
        env.schedule(config.retryMillis(), this::chase);
        for (Task t : tasks.values()) {
            if (t.loaded && !t.diverged) {
                askForMissing(t);
                if (t.compute.blockedBelow()) {
                    push(t, t.compute.outletTo() - 1); // provokes an answer saying how far the partition below has saved
                }
            }
        }
        wake();
    }
}
