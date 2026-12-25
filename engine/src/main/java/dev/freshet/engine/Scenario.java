package dev.freshet.engine;

import dev.freshet.hydro.Hydrology;
import dev.freshet.hydro.RiverNetwork;
import dev.freshet.hydro.Storm;
import dev.freshet.hydro.SyntheticBasin;
import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * What to simulate. Every node builds the same basin and storm from it, so it is all that has to be shared.
 *
 * @param partitions how many pieces to aim for; the river's shape decides the exact number
 * @param checkpointEvery steps between checkpoints
 */
public record Scenario(
        long seed, int reaches, int gaugeEvery, int steps, double dtSeconds, Storm storm, int partitions, int checkpointEvery) {
    public static final int MAX_REACHES = 5_000_000;
    public static final int MAX_STEPS = 1_000_000;
    /** PostgreSQL stores at most 1 GiB in one value, and a worker has to hold several of these at once. */
    static final long MAX_CHECKPOINT_BYTES = 256L << 20;
    static final long MAX_STORED_FLOWS = 500_000_000;
    /** What a worker of the shipped image has: three quarters of 1 GiB. */
    public static final long WORKER_HEAP = 768L << 20;
    /** As many as a worker has connections to the database. */
    public static final int SAVED_AT_ONCE = 4;

    public Scenario {
        range("reaches", reaches, 1, MAX_REACHES);
        range("gaugeEvery", gaugeEvery, 1, Integer.MAX_VALUE);
        range("steps", steps, 1, MAX_STEPS);
        range("partitions", partitions, 1, 10_000);
        range("checkpointEvery", checkpointEvery, 1, 100_000);
        if (!(dtSeconds >= 1 && dtSeconds <= 86_400)) {
            throw new IllegalArgumentException("dtSeconds must be between 1 and 86400, got " + dtSeconds);
        }
    }

    private static void range(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ", got " + value);
        }
    }

    public Hydrology build() {
        return new Hydrology(SyntheticBasin.generate(seed, reaches, gaugeEvery), storm, dtSeconds);
    }

    public int countPartitions() {
        return countPartitions(WORKER_HEAP);
    }

    /**
     * How many partitions this scenario really gets. Builds the basin, so it takes a while for a large one.
     *
     * @param workerHeap bytes of heap that the smallest worker has. The last worker left has to compute everything alone, so all
     *     of it must fit there
     * @throws IllegalArgumentException if it needs more memory or storage than that
     */
    public int countPartitions(long workerHeap) {
        long gauges = 1 + (reaches - 1) / gaugeEvery;
        limit("hydrograph values", gauges * steps, MAX_STORED_FLOWS, "gauge fewer reaches or take fewer steps");
        RiverNetwork net = SyntheticBasin.generate(seed, reaches, gaugeEvery);
        Partitioning parts = new Partitioning(net, partitions);
        long held = 0;
        long saved = 0;
        long largest = 0;
        for (int p = 0; p < parts.count(); p++) {
            long state = 0;
            long rows = 0;
            for (int reach : parts.members(p)) {
                state += Hydrology.stateBytes(net, reach, dtSeconds);
                rows += net.reach(reach).gauge() ? 8L * Math.min(steps, checkpointEvery) : 0;
                held += Hydrology.sharedBytes(net, reach, dtSeconds) + PartitionTask.BYTES_PER_REACH;
                held += net.reach(reach).gauge() ? PartitionTask.gaugeBytes(this) : 0;
            }
            boolean drainsOnward = parts.downstream(p) >= 0;
            long checkpoint = state + rows + (drainsOnward ? PartitionTask.carryBytes(this) : 0) + (long) parts.members(p).length * Checkpoint.Summary.BYTES;
            limit("bytes in one checkpoint", checkpoint, MAX_CHECKPOINT_BYTES, "use more partitions, a longer dtSeconds or a shorter checkpointEvery");
            held += state + (drainsOnward ? PartitionTask.cutBytes(this) : 0);
            saved += checkpoint;
            largest = Math.max(largest, checkpoint);
        }
        // Each partition can have a checkpoint waiting to be saved, and each of the few being saved is copied up to three times.
        long needed = held + saved + 3 * Math.min(saved, SAVED_AT_ONCE * largest);
        // A JVM in a small container keeps what lives long in two thirds of its heap.
        limit("MiB of memory in a worker that computes all of it", needed >> 20, workerHeap / 3 * 2 >> 20,
                "use fewer reaches, a longer dtSeconds or a shorter checkpointEvery, or larger workers and tell the coordinators their size");
        return parts.count();
    }

    private static void limit(String what, long value, long max, String instead) {
        if (value > max) {
            throw new IllegalArgumentException("the scenario needs " + value + " " + what + ", more than " + max + ": " + instead);
        }
    }

    /**
     * The name under which a run's checkpoints and results are kept. It contains a digest of the scenario, so that two
     * runs which happen to share a name can never continue from each other's checkpoints. That can happen when the
     * coordinators lose their log and the database does not.
     */
    public String storedAs(String run) {
        WireWriter w = new WireWriter().i32(Hydrology.VERSION);
        write(w);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(w.toBytes());
            return run + "#" + HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform has SHA-256
        }
    }

    void write(WireWriter w) {
        w.i64(seed).i32(reaches).i32(gaugeEvery).i32(steps).f64(dtSeconds).i32(partitions).i32(checkpointEvery);
        w.f64(storm.depthMm()).f64(storm.centreX()).f64(storm.centreY());
        w.f64(storm.radiusKm()).f64(storm.speedKmh()).f64(storm.headingDeg());
    }

    static Scenario read(WireReader r) {
        long seed = r.i64();
        int reaches = r.i32();
        int gaugeEvery = r.i32();
        int steps = r.i32();
        double dt = r.f64();
        int partitions = r.i32();
        int every = r.i32();
        double[] storm = new double[6];
        java.util.Arrays.setAll(storm, i -> r.f64());
        try {
            return new Scenario(seed, reaches, gaugeEvery, steps, dt,
                    new Storm(storm[0], storm[1], storm[2], storm[3], storm[4], storm[5]), partitions, every);
        } catch (IllegalArgumentException e) {
            throw new WireReader.MalformedException(e.getMessage());
        }
    }
}
