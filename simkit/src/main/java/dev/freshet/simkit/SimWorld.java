package dev.freshet.simkit;

import dev.freshet.runtime.Env;
import dev.freshet.runtime.Program;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * A whole cluster in one thread, on virtual time.
 *
 * <p>Every source of chance draws from one seed, so a run that fails can be replayed exactly. Virtual time only advances
 * when an event is due, so minutes of cluster time pass in milliseconds.
 */
public final class SimWorld {
    /** How the network misbehaves. Delays are in milliseconds, the others are probabilities per message. */
    public record Network(int minDelay, int maxDelay, double drop, double duplicate) {
        public static final Network CALM = new Network(1, 5, 0, 0);
        public static final Network ROUGH = new Network(1, 60, 0.08, 0.05);
    }

    private record Event(long time, long order, Node node, int incarnation, Runnable action) implements Comparable<Event> {
        @Override
        public int compareTo(Event o) {
            return time != o.time ? Long.compare(time, o.time) : Long.compare(order, o.order);
        }
    }

    private final class Node {
        final String id;
        final Function<Env, Program> factory;
        final long clockOffset = random.nextLong(1_000_000);
        final SplittableRandom nodeRandom = random.split();
        Program program;
        int incarnation;
        long pausedUntil;

        Node(String id, Function<Env, Program> factory) {
            this.id = id;
            this.factory = factory;
        }
    }

    /** One life of a node. After a crash it goes silent, so that nothing of the old life leaks into the next. */
    private record Life(SimWorld world, Node node, int incarnation) implements Env {
        private boolean over() {
            return node.incarnation != incarnation;
        }

        @Override
        public long now() {
            return world.time + node.clockOffset;
        }

        @Override
        public void send(String to, byte[] payload) {
            if (!over()) {
                world.transmit(node.id, to, payload.clone());
            }
        }

        @Override
        public void schedule(long delayMillis, Runnable task) {
            if (!over()) {
                world.push(world.time + Math.max(0, delayMillis), node, task);
            }
        }

        @Override
        public RandomGenerator random() {
            return node.nodeRandom;
        }
    }

    private final SplittableRandom random;
    private final PriorityQueue<Event> events = new PriorityQueue<>();
    private final Map<String, Node> nodes = new TreeMap<>();
    private final Map<String, SimJournal> journals = new HashMap<>();
    private Set<String> island = Set.of();
    private Network network = Network.CALM;
    private long time;
    private long order;
    private long trace;
    private int crashes;

    public SimWorld(long seed) {
        random = new SplittableRandom(seed);
    }

    public SplittableRandom random() {
        return random;
    }

    public long time() {
        return time;
    }

    /** Digest of every event run so far. Equal digests mean two runs were the same run. */
    public long trace() {
        return trace;
    }

    public int crashes() {
        return crashes;
    }

    /** Adds a node and starts it. The factory runs again after every restart. */
    public void add(String id, Function<Env, Program> factory) {
        Node node = new Node(id, factory);
        if (nodes.put(id, node) != null) {
            throw new IllegalArgumentException("duplicate node " + id);
        }
        start(node);
    }

    /** The named disk, created by {@code make} on first use. It outlives crashes of the node that owns it. */
    public SimJournal journal(String name, java.util.function.Supplier<SimJournal> make) {
        return journals.computeIfAbsent(name, k -> make.get());
    }

    private void start(Node node) {
        node.pausedUntil = 0;
        node.program = node.factory.apply(new Life(this, node, node.incarnation));
    }

    public boolean isUp(String id) {
        return nodes.get(id).program != null;
    }

    /** Kills a node: its memory, its timers and its unsynced writes are gone. */
    public void crash(String id) {
        Node node = nodes.get(id);
        if (node.program == null) {
            return;
        }
        node.program = null;
        node.incarnation++;
        crashes++;
        new TreeMap<>(journals).forEach((name, disk) -> {
            if (name.equals(id) || name.startsWith(id + "/")) {
                disk.crash(random);
            }
        });
    }

    public void restart(String id) {
        Node node = nodes.get(id);
        if (node.program == null) {
            start(node);
        }
    }

    /** Freezes a node without killing it, as a long garbage collection or a suspended machine would. */
    public void pause(String id, long millis) {
        nodes.get(id).pausedUntil = time + millis;
    }

    public void network(Network n) {
        network = n;
    }

    /** Cuts these nodes off from all others. An empty set heals the network. */
    public void isolate(Set<String> ids) {
        island = Set.copyOf(ids);
    }

    /** Runs something at a later moment, outside any node. */
    public void at(long delayMillis, Runnable action) {
        push(time + delayMillis, null, action);
    }

    private void push(long when, Node node, Runnable action) {
        events.add(new Event(when, order++, node, node == null ? 0 : node.incarnation, action));
    }

    private void transmit(String from, String to, byte[] payload) {
        Node target = nodes.get(to);
        if (target == null || random.nextDouble() < network.drop) {
            return;
        }
        int copies = random.nextDouble() < network.duplicate ? 2 : 1;
        for (int i = 0; i < copies; i++) {
            long arrival = time + (from.equals(to) ? 0 : random.nextInt(network.minDelay, network.maxDelay + 1));
            // Not tied to an incarnation: a packet does not know that the receiver restarted.
            events.add(new Event(arrival, order++, target, -1, () -> {
                if (target.program != null && island.contains(from) == island.contains(to)) {
                    target.program.onMessage(from, payload);
                }
            }));
        }
    }

    /** Runs every event due up to the given virtual time. */
    public void runUntil(long until) {
        while (!events.isEmpty() && events.peek().time <= until) {
            Event e = events.poll();
            time = e.time;
            if (e.node != null) {
                if (e.incarnation >= 0 && e.incarnation != e.node.incarnation) {
                    continue;
                }
                if (e.node.pausedUntil > time) {
                    events.add(new Event(e.node.pausedUntil, order++, e.node, e.incarnation, e.action));
                    continue;
                }
            }
            trace = trace * 31 + e.time * 17 + e.order;
            e.action.run();
        }
        time = until;
    }

    public List<String> ids() {
        return new ArrayList<>(nodes.keySet());
    }

    /** Runs a check for many seeds on all cores and returns what went wrong, by seed. */
    public static Map<Long, Throwable> sweep(long firstSeed, int count, java.util.function.LongConsumer check) {
        Map<Long, Throwable> failures = new java.util.concurrent.ConcurrentSkipListMap<>();
        java.util.stream.LongStream.range(firstSeed, firstSeed + count).parallel().forEach(seed -> {
            try {
                check.accept(seed);
            } catch (Throwable t) {
                failures.put(seed, t);
            }
        });
        return failures;
    }
}
