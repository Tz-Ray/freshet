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
 * <p>One worker computes on one core, and a second thread prepares basins and packs checkpoints. More cores means more
 * workers. It works in short turns, because a worker that does not answer for a moment is taken for dead.
 */
public final class Worker implements Program {
    /**
     * @param turn reach-steps computed, over all partitions together, before looking at messages again
     * @param pauseMillis rest between turns. Zero in production; simulations use it to make computing take time
     * @param retryMillis how long to wait for flow, or for the store, before asking again
     */
    public record Config(int heartbeatMillis, int turn, int pauseMillis, int retryMillis) {
        public static final Config DEFAULT = new Config(200, 500_000, 0, 200);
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
        final String storedAs;
        PartitionTask compute;
        long[] askedAt;
        long epoch;
        /** Whether {@code compute} exists and is up to date. Until then nothing but the work in progress may touch it. */
        boolean loaded;
        /** A checkpoint is being packed, so the state must not change. */
        boolean packing;
        boolean saving;
        boolean diverged;
        int captured;
        int saved;
        int sent;

        Task(Key key, long epoch, Prepared prepared) {
            this.key = key;
            this.epoch = epoch;
            this.prepared = prepared;
            storedAs = prepared.scenario.storedAs(key.run);
        }

        PartitionTask build() {
            return new PartitionTask(storedAs, key.partition, prepared.scenario, prepared.hydrology, prepared.parts);
        }

        boolean finished() {
            return loaded && saved == prepared.scenario.steps();
        }
    }

    private final String id;
    private final String address;
    private final List<String> coordinators;
    private final Env env;
    private final RunStore store;
    private final Config config;
    private final Listener listener;

    private final TreeMap<Key, Task> tasks = new TreeMap<>();
    private final Map<String, Prepared> prepared = new HashMap<>();
    private final Set<String> preparing = new HashSet<>();
    private Map<String, RunPlan> plans = Map.of();
    /** Id of the cluster that everything above belongs to, or 0 before the first plan. */
    private long cluster;
    private long planTerm = -1;
    private long planVersion = -1;
    /** When, on the leader's clock, the leader sent the latest plan that arrived here. */
    private long planSentAt;
    private boolean turnScheduled;
    /** The partition computed last. The next turn goes on after it. */
    private Key latest = new Key("", 0);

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
            long fingerprint = t.finished() ? t.compute.fingerprint() : 0;
            holdings.add(new Holding(t.key.run, t.key.partition, t.epoch, t.finished(), t.diverged, fingerprint));
        }
        byte[] beat = new Heartbeat(cluster, address, planTerm, planSentAt, holdings).encode();
        for (String c : coordinators) {
            env.send(c, beat);
        }
    }

    @Override
    public void onMessage(String from, byte[] payload) {
        switch (EngineMessage.decode(payload)) {
            case Plan m when coordinators.contains(from) -> onPlan(m);
            case Flow m when m.cluster() == cluster -> onFlow(m);
            case Need m when m.cluster() == cluster -> onNeed(m);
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
        if (m.cluster() != cluster) {
            forget();
            cluster = m.cluster();
        }
        if (m.term() < planTerm || m.term() == planTerm && m.version() < planVersion) {
            return;
        }
        planSentAt = m.term() == planTerm ? Math.max(planSentAt, m.sentAt()) : m.sentAt();
        planTerm = m.term();
        planVersion = m.version();
        m.addresses().forEach(a -> env.learnAddress(a.worker(), a.address()));
        plans = new TreeMap<>();
        m.runs().forEach(p -> plans.put(p.run(), p));
        prepared.keySet().retainAll(plans.keySet());
        tasks.keySet().removeIf(k -> !ownerOf(k.run, k.partition).equals(id));
        m.runs().forEach(this::takeUp);
    }

    /**
     * The coordinators have lost their logs and begun a new cluster. It counts its terms from the start, and a run of the same
     * name can be another scenario. Work of the old cluster that is still under way finds that nobody waits for it.
     */
    private void forget() {
        tasks.clear();
        prepared.clear();
        preparing.clear();
        planTerm = -1;
        planVersion = -1;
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
                    long wantedBy = cluster;
                    env.offload(() -> prepare(plan.scenario()), result -> {
                        if (wantedBy != cluster) {
                            return;
                        }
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
                build(t);
            }
            t.epoch = slot.epoch();
        }
    }

    private void build(Task t) {
        env.offload(t::build, built -> {
            t.compute = built;
            t.askedAt = new long[built.inputs().length];
            java.util.Arrays.fill(t.askedAt, Long.MIN_VALUE / 2);
            if (!gone(t)) {
                load(t);
            }
        });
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
        store.latest(t.storedAs, t.key.partition, result -> {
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
            Checkpoint found = result.found().orElse(null);
            if (found == null || found.step() <= t.compute.step()) {
                loaded(t);
                return;
            }
            env.offload(() -> {
                t.compute.restore(found);
                return found.step();
            }, step -> {
                if (!gone(t)) {
                    t.saved = t.captured = step;
                    t.sent = t.compute.outletTo();
                    listener.resumed(t.key.run, t.key.partition, step);
                    loaded(t);
                }
            });
        });
    }

    private void loaded(Task t) {
        t.loaded = true;
        askForMissing(t);
        wake();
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
        List<Task> round = new ArrayList<>(tasks.tailMap(latest, false).values());
        round.addAll(tasks.headMap(latest, true).values());
        int left = config.turn();
        for (Task t : round) {
            int done = work(t, left);
            if (done > 0) {
                latest = t.key;
                left -= done;
            }
            if (left <= 0) {
                break;
            }
        }
        if (left < config.turn()) {
            wake();
        }
    }

    /** Computes up to about {@code budget} reach-steps of one partition and returns how many it computed. */
    private int work(Task t, int budget) {
        if (!t.loaded || t.diverged || t.packing) {
            return 0;
        }
        if (t.compute.atCheckpoint() && t.compute.step() > t.captured) {
            if (t.saving) {
                return 0; // the previous one is still on its way
            }
            t.captured = t.compute.step();
            t.saving = true;
            t.packing = true;
            env.offload(t.compute.checkpoint(), c -> {
                t.packing = false;
                if (!gone(t)) {
                    save(t, c);
                    wake();
                }
            });
            return 0;
        }
        int done = t.compute.advance(budget);
        if (done > 0) {
            listener.computed(done);
        }
        if (t.compute.outletTo() > t.sent) {
            push(t, t.sent);
        }
        return done;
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
                    for (int k = 0; t.loaded && k < t.compute.inputs().length; k++) {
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
            env.send(owner, new Flow(cluster, t.key.run, t.key.partition, t.compute.outletFrom(), first, flows).encode());
            first = last;
        } while (first < t.compute.outletTo());
        t.sent = t.compute.outletTo();
    }

    private void onFlow(Flow m) {
        Prepared shared = prepared.get(m.run());
        Task t = shared == null || m.partition() < 0 || m.partition() >= shared.parts.count() ? null
                : tasks.get(new Key(m.run(), shared.parts.downstream(m.partition())));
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
        env.send(ownerOf(t.key.run, above), new Need(cluster, t.key.run, above, t.compute.wants(k), t.saved, resend).encode());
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
