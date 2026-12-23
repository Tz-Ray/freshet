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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * A whole cluster in one thread, on virtual time.
 *
 * <p>Every source of chance draws from one seed, so a run that fails can be replayed exactly. Virtual time only advances
 * when an event is due, so minutes of cluster time pass in milliseconds.
 */
public final class SimWorld {
    /**
     * How the network misbehaves. Delays are in milliseconds, the others are probabilities per message.
     *
     * @param straggle how likely a message is to take up to eight seconds, long after everyone has moved on
     */
    public record Network(int minDelay, int maxDelay, double drop, double duplicate, double straggle) {
        public static final Network CALM = new Network(1, 5, 0, 0, 0);
        public static final Network ROUGH = new Network(1, 60, 0.08, 0.05, 0.01);
    }

    private static final int STRAGGLER_MILLIS = 8000;

    /** Ends a node in the middle of a disk call. */
    private static final class PowerLoss extends Error {
        final transient Node node;

        PowerLoss(Node node) {
            super(null, null, false, false);
            this.node = node;
        }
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
        long offloadedUntil;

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

        /** Does the work only when it is due. If it reads something the node changes meanwhile, results will show it. */
        @Override
        public <T> void offload(Supplier<T> work, Consumer<T> done) {
            int longest = world.random.nextInt(20) == 0 ? world.offloadMillis : Math.min(world.offloadMillis, 5);
            node.offloadedUntil = Math.max(node.offloadedUntil, world.time) + world.random.nextInt(longest + 1);
            schedule(node.offloadedUntil - world.time, () -> done.accept(work.get()));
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
    private boolean oneWay;
    private Network network = Network.CALM;
    private double diskCrash;
    private int offloadMillis = 5;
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
    public SimJournal journal(String name, Supplier<SimJournal> make) {
        SimJournal disk = journals.computeIfAbsent(name, k -> make.get());
        disk.hazard = () -> {
            if (diskCrash > 0 && random.nextDouble() < diskCrash) {
                throw new PowerLoss(nodes.get(owner(name)));
            }
        };
        return disk;
    }

    private static String owner(String journal) {
        int slash = journal.indexOf('/');
        return slash < 0 ? journal : journal.substring(0, slash);
    }

    /** How likely a node is to die at the start or the end of each disk call, with only part of the work done. */
    public void diskCrashes(double chance) {
        diskCrash = chance;
    }

    /** The longest that offloaded work can take. Most of it takes a few milliseconds. */
    public void offloadMillis(int max) {
        offloadMillis = max;
    }

    private void start(Node node) {
        node.pausedUntil = 0;
        node.offloadedUntil = 0;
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
            if (owner(name).equals(id)) {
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

    /** Charges a node for computing: it does nothing else until the time is over. */
    public void busy(String id, long millis) {
        Node node = nodes.get(id);
        node.pausedUntil = Math.max(node.pausedUntil, time) + millis;
    }

    public void network(Network n) {
        network = n;
    }

    /** Cuts these nodes off from all others. An empty set heals the network. */
    public void isolate(Set<String> ids) {
        isolate(ids, false);
    }

    /** @param oneWay whether they still hear the others, who no longer hear them */
    public void isolate(Set<String> ids, boolean oneWay) {
        island = Set.copyOf(ids);
        this.oneWay = oneWay;
    }

    private boolean cut(String from, String to) {
        return island.contains(from) != island.contains(to) && (!oneWay || island.contains(from));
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
            int longest = random.nextDouble() < network.straggle ? STRAGGLER_MILLIS : network.maxDelay;
            long arrival = time + (from.equals(to) ? 0 : random.nextInt(network.minDelay, longest + 1));
            // Not tied to an incarnation: a packet does not know that the receiver restarted.
            events.add(new Event(arrival, order++, target, -1, () -> {
                if (target.program != null && !cut(from, to)) {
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
            try {
                e.action.run();
            } catch (PowerLoss loss) {
                String id = loss.node.id;
                crash(id);
                at(random.nextInt(10, 2000), () -> restart(id));
            }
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
