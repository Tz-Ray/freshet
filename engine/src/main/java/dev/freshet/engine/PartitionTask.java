package dev.freshet.engine;

import dev.freshet.hydro.Hydrology;
import dev.freshet.hydro.ReachState;
import dev.freshet.hydro.RiverNetwork;
import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The computation of one partition: no messages, no storage, no clock. */
final class PartitionTask {
    /** A stretch of consecutive values, indexed by step. Values are added at the end and dropped at the front. */
    private static final class Series {
        int from;
        int to;
        private double[] ring = new double[64];

        void add(double v) {
            if (to - from == ring.length) {
                double[] bigger = new double[ring.length * 2];
                for (int s = from; s < to; s++) {
                    bigger[s & bigger.length - 1] = get(s);
                }
                ring = bigger;
            }
            ring[to++ & ring.length - 1] = v;
        }

        void add(double[] values, int at, int count) {
            for (int i = 0; i < count; i++) {
                add(values[at + i]);
            }
        }

        double get(int step) {
            return ring[step & ring.length - 1];
        }

        /** Memory taken once this many values have been in here together. Some collectors round large arrays up to twice their size. */
        static long bytes(int values) {
            long ring = 8L * Math.max(64, Integer.highestOneBit(Math.max(1, values - 1)) * 2L);
            return ring < 512 << 10 ? ring + 40 : 2 * ring;
        }

        void dropBefore(int step) {
            from = Math.max(from, Math.min(step, to));
        }

        void reset(int step) {
            from = to = step;
        }

        double[] copy(int first, int last) {
            double[] out = new double[last - first];
            for (int s = first; s < last; s++) {
                out[s - first] = get(s);
            }
            return out;
        }
    }

    /** Steps taken with one reach before going on to the next. */
    private static final int BLOCK = 64;
    /** About how much memory a reach takes here beyond what a checkpoint keeps of it: a row of {@link #flows} and some objects. */
    static final long BYTES_PER_REACH = BLOCK * 8L + 90;

    private final String run;
    private final int partition;
    private final Scenario scenario;
    private final Hydrology hydrology;
    private final int[] members;
    private final ReachState[] states;
    /** Outflows of the current block of steps, one row per member. */
    private final double[] flows;
    /** For each member, where its inflows come from: a member's position, or {@code ~k} for the k-th input. */
    private final int[][] sources;
    private final int[] inputs;
    private final Series[] inbox;
    private final boolean drainsOnward;
    private final Series outbox = new Series();
    private final List<Integer> gaugePositions = new ArrayList<>();
    private final List<Series> gauges = new ArrayList<>();
    private int step;
    /** The block being computed: this many steps, done so far for the first {@code nextMember} reaches. */
    private int blockSteps;
    private int nextMember;
    private long fingerprint;

    PartitionTask(String run, int partition, Scenario scenario, Hydrology hydrology, Partitioning parts) {
        this.run = run;
        this.partition = partition;
        this.scenario = scenario;
        this.hydrology = hydrology;
        members = parts.members(partition);
        inputs = parts.upstream(partition);
        drainsOnward = parts.downstream(partition) >= 0;
        inbox = new Series[inputs.length];
        Arrays.setAll(inbox, k -> new Series());
        states = new ReachState[members.length];
        flows = new double[Math.multiplyExact(members.length, BLOCK)];
        sources = new int[members.length][];
        RiverNetwork net = hydrology.network();
        java.util.Map<Integer, Integer> position = new java.util.HashMap<>();
        for (int m = 0; m < members.length; m++) {
            int reach = members[m];
            position.put(reach, m);
            states[m] = hydrology.initialState(reach);
            int[] up = net.upstream(reach);
            sources[m] = new int[up.length];
            for (int j = 0; j < up.length; j++) {
                Integer local = position.get(up[j]);
                sources[m][j] = local != null ? local : ~indexOf(inputs, parts.partitionOf(up[j]));
            }
            if (net.reach(reach).gauge()) {
                gaugePositions.add(m);
                gauges.add(new Series());
            }
        }
    }

    private static int indexOf(int[] values, int wanted) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == wanted) {
                return i;
            }
        }
        throw new IllegalStateException("partition " + wanted + " is not an input");
    }

    int step() {
        return step;
    }

    int size() {
        return members.length;
    }

    boolean finished() {
        return step == scenario.steps();
    }

    boolean atCheckpoint() {
        return step > 0 && (step % scenario.checkpointEvery() == 0 || finished());
    }

    /** How far this partition may run ahead of what the one below has saved. One interval is enough; four keep it busy. */
    private static int window(Scenario s) {
        return Math.multiplyExact(4, s.checkpointEvery());
    }

    /** Memory for a gauge between two checkpoints. */
    static long gaugeBytes(Scenario s) {
        return Series.bytes(Math.min(s.steps(), s.checkpointEvery()));
    }

    /** Memory for the flow between two partitions, on both sides together. */
    static long cutBytes(Scenario s) {
        return 2 * Series.bytes(mostUnsavedBelow(s));
    }

    /** Memory for the flow that a checkpoint takes along, because the partition below has not saved it yet. */
    static long carryBytes(Scenario s) {
        return 8L * mostUnsavedBelow(s);
    }

    private static int mostUnsavedBelow(Scenario s) {
        return Math.min(s.steps(), window(s));
    }

    /** Whether this partition is waiting for the one below to save more. */
    boolean blockedBelow() {
        return !finished() && drainsOnward && step - outbox.from >= window(scenario);
    }

    /** How many steps can be taken now without passing a checkpoint. */
    private int ready() {
        int count = Math.min(scenario.steps() - step, scenario.checkpointEvery() - step % scenario.checkpointEvery());
        if (drainsOnward) {
            count = Math.min(count, window(scenario) - (step - outbox.from));
        }
        for (Series s : inbox) {
            count = Math.min(count, s.to - step);
        }
        return count;
    }

    /**
     * Computes about {@code budget} reach-steps, stopping early at a checkpoint or for want of input. It may stop in the
     * middle of a block, so a partition of any size can be computed in turns of any length. Returns how many it computed.
     */
    int advance(int budget) {
        int used = 0;
        while (used < budget) {
            if (nextMember == 0) {
                if (used > 0 && atCheckpoint()) {
                    break;
                }
                blockSteps = Math.min(BLOCK, ready());
                if (blockSteps <= 0) {
                    break;
                }
            }
            int until = Math.min(members.length, nextMember + Math.max(1, (budget - used) / blockSteps));
            compute(nextMember, until, blockSteps);
            used += (until - nextMember) * blockSteps;
            nextMember = until;
            if (until == members.length) {
                nextMember = 0;
                endBlock(blockSteps);
            }
        }
        return used;
    }

    private void compute(int from, int until, int count) {
        for (int m = from; m < until; m++) {
            int row = m * BLOCK;
            Arrays.fill(flows, row, row + count, 0);
            for (int source : sources[m]) {
                for (int i = 0; i < count; i++) {
                    flows[row + i] += source >= 0 ? flows[source * BLOCK + i] : inbox[~source].get(step + i);
                }
            }
            hydrology.advance(members[m], states[m], step, flows, row, count);
        }
    }

    private void endBlock(int count) {
        for (int g = 0; g < gauges.size(); g++) {
            gauges.get(g).add(flows, gaugePositions.get(g) * BLOCK, count);
        }
        if (drainsOnward) {
            outbox.add(flows, (members.length - 1) * BLOCK, count);
        }
        step += count;
        for (Series s : inbox) {
            s.dropBefore(step);
        }
    }

    // --- Flow arriving from above.

    int[] inputs() {
        return inputs;
    }

    /** The first step for which input {@code k} has no value yet. */
    int wants(int k) {
        return inbox[k].to;
    }

    int inputOf(int fromPartition) {
        return indexOf(inputs, fromPartition);
    }

    /** Takes whatever extends an input without a gap. Values it already holds must match, or the run has diverged. */
    boolean offer(int fromPartition, int firstStep, double[] flows) {
        Series s = inbox[indexOf(inputs, fromPartition)];
        for (int i = 0; i < flows.length; i++) {
            int at = firstStep + i;
            if (at > s.to) {
                break;
            }
            if (at == s.to) {
                s.add(flows[i]);
            } else if (at >= s.from && Double.doubleToRawLongBits(s.get(at)) != Double.doubleToRawLongBits(flows[i])) {
                return false;
            }
        }
        return true;
    }

    // --- Flow leaving below.

    int outletFrom() {
        return outbox.from;
    }

    int outletTo() {
        return outbox.to;
    }

    double[] outlet(int first, int last) {
        return outbox.copy(first, last);
    }

    /** The partition below will never again ask for steps before this one. */
    void release(int savedBelow) {
        outbox.dropBefore(savedBelow);
    }

    // --- Checkpoints.

    /**
     * Captures the current step and starts collecting results for the next checkpoint. What is left to do can take long and
     * may run on another thread, as long as nothing is computed until it has finished.
     */
    java.util.function.Supplier<Checkpoint> checkpoint() {
        List<Checkpoint.Gauge> rows = new ArrayList<>();
        for (int g = 0; g < gauges.size(); g++) {
            Series s = gauges.get(g);
            rows.add(new Checkpoint.Gauge(members[gaugePositions.get(g)], s.from, s.copy(s.from, s.to)));
            s.reset(step);
        }
        int at = step;
        int carryFrom = outbox.from;
        double[] carry = outbox.copy(outbox.from, outbox.to);
        return () -> encode(at, carryFrom, carry, rows);
    }

    private Checkpoint encode(int at, int carryFrom, double[] carry, List<Checkpoint.Gauge> rows) {
        WireWriter w = new WireWriter();
        for (ReachState s : states) {
            s.write(w);
        }
        List<Checkpoint.Summary> summaries = new ArrayList<>();
        if (at == scenario.steps()) {
            fingerprint = sumOfShares();
            for (int m = 0; m < members.length; m++) {
                ReachState s = states[m];
                summaries.add(new Checkpoint.Summary(members[m], s.peakFlow(), s.peakStep(), s.flowSum(), s.fingerprint()));
            }
        }
        return new Checkpoint(run, partition, at, w.toBytes(), carryFrom, carry, rows, summaries);
    }

    void restore(Checkpoint c) {
        WireReader r = new WireReader(c.state());
        for (ReachState s : states) {
            s.read(r);
        }
        r.end();
        step = c.step();
        nextMember = 0;
        if (finished()) {
            fingerprint = sumOfShares();
        }
        for (Series s : inbox) {
            s.reset(step);
        }
        for (Series s : gauges) {
            s.reset(step);
        }
        outbox.reset(c.carryFrom());
        for (double v : c.carry()) {
            outbox.add(v);
        }
    }

    /** This partition's part of the run's fingerprint. Known once the last checkpoint has been taken or restored. */
    long fingerprint() {
        return fingerprint;
    }

    private long sumOfShares() {
        long sum = 0;
        for (int m = 0; m < members.length; m++) {
            sum += states[m].share(members[m]);
        }
        return sum;
    }
}
