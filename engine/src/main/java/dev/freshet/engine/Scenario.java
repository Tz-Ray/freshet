package dev.freshet.engine;

import dev.freshet.hydro.Hydrology;
import dev.freshet.hydro.Storm;
import dev.freshet.hydro.SyntheticBasin;
import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;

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

    /** How many partitions this scenario really gets. Builds the basin, so it takes a while for a large one. */
    public int countPartitions() {
        return new Partitioning(SyntheticBasin.generate(seed, reaches, gaugeEvery), partitions).count();
    }

    void write(WireWriter w) {
        w.i64(seed).i32(reaches).i32(gaugeEvery).i32(steps).f64(dtSeconds).i32(partitions).i32(checkpointEvery);
        w.f64(storm.depthMm()).f64(storm.centreX()).f64(storm.centreY());
        w.f64(storm.radiusKm()).f64(storm.speedKmh()).f64(storm.headingRad());
    }

    static Scenario read(WireReader r) {
        long seed = r.i64();
        int reaches = r.i32();
        int gaugeEvery = r.i32();
        int steps = r.i32();
        double dt = r.f64();
        int partitions = r.i32();
        int every = r.i32();
        Storm storm = new Storm(r.f64(), r.f64(), r.f64(), r.f64(), r.f64(), r.f64());
        return new Scenario(seed, reaches, gaugeEvery, steps, dt, storm, partitions, every);
    }
}
