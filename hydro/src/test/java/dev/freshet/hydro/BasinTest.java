package dev.freshet.hydro;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class BasinTest {
    private static final Storm STORM = new Storm(120, 0, 0, 40, 30, 45);

    private static Reach reach(int id, int down) {
        return new Reach(id, down, 1, 80, 1, 1000, 0.01, 0.03, 10, 0, 0, true);
    }

    /** Everything that ran off must leave through the outlet once the basin has drained. */
    @Test
    void waterIsConserved() {
        for (long seed = 1; seed <= 10; seed++) {
            RiverNetwork net = SyntheticBasin.generate(seed, 200, 10);
            double dt = 900;
            Hydrology h = new Hydrology(net, STORM, dt);
            SequentialRun run = new SequentialRun(h, 4000);
            double ranOff = 0;
            for (int i = 0; i < net.size(); i++) {
                Reach r = net.reach(i);
                double rain = STORM.at(r.x(), r.y()).cumulativeMm(1e6);
                ranOff += Runoff.cumulativeExcessMm(rain, Runoff.retentionMm(r.curveNumber())) * r.areaKm2() * 1000;
            }
            assertTrue(ranOff > 0);
            assertEquals(1, run.state(0).flowSum() * dt / ranOff, 1e-9, "seed " + seed);
        }
    }

    @Test
    void routingCoefficientsAreConvex() {
        SplittableRandom rnd = new SplittableRandom(7);
        for (int i = 0; i < 100_000; i++) {
            Reach r = new Reach(0, Reach.OUTLET, 1, 80, 1, Math.exp(rnd.nextDouble(2, 11)), Math.exp(rnd.nextDouble(-10, -2)),
                    rnd.nextDouble(0.02, 0.15), Math.exp(rnd.nextDouble(0, 6)), 0, 0, false);
            Muskingum m = Muskingum.cunge(r, Math.exp(rnd.nextDouble(-6, 9)), Math.exp(rnd.nextDouble(3, 9)));
            assertTrue(m.c1() >= 0 && m.c2() >= 0 && m.c3() >= 0, m + " for " + r);
            assertEquals(1, m.c1() + m.c2() + m.c3(), 1e-12);
        }
    }

    /**
     * A flood wave travels at 5/3 of the water's speed (Kleitz-Seddon with Manning's formula in a wide channel), and must
     * take the same time down a reach whatever the length of a step. The delay of a routing step is the mean of its
     * response to a pulse, (c2 + c3) / (1 - c3) steps per section.
     */
    @Test
    void wavesTakeAsLongAsTheChannelIsLong() {
        SplittableRandom rnd = new SplittableRandom(8);
        for (int i = 0; i < 100_000; i++) {
            double length = Math.exp(rnd.nextDouble(5, 11));
            double slope = Math.exp(rnd.nextDouble(-10, -2));
            double n = rnd.nextDouble(0.02, 0.15);
            double width = Math.exp(rnd.nextDouble(0, 6));
            double flow = Math.exp(rnd.nextDouble(-6, 9));
            double dt = Math.exp(rnd.nextDouble(3, 9));
            double depth = Math.pow(n * flow / width / Math.sqrt(slope), 0.6);
            double celerity = 5.0 / 3 * Math.pow(depth, 2.0 / 3) * Math.sqrt(slope) / n;
            Muskingum m = Muskingum.cunge(new Reach(0, Reach.OUTLET, 1, 80, 1, length, slope, n, width, 0, 0, false), flow, dt);
            double delay = m.sections() * (m.c2() + m.c3()) / (1 - m.c3()) * dt;
            assertEquals(1, delay / (length / celerity), 1e-9, m + " with steps of " + dt);
        }
    }

    /** Longer steps blur the peak a little. They must not flatten the flood or hold it up. */
    @Test
    void hourlyStepsKeepTheFlood() {
        double[] peak = new double[2];
        double[] hour = new double[2];
        double[] steps = {300, 3600};
        for (int k = 0; k < 2; k++) {
            SequentialRun run = new SequentialRun(new Hydrology(SyntheticBasin.generate(7, 500, 10), STORM, steps[k]), (int) (72 * 3600 / steps[k]));
            peak[k] = run.state(0).peakFlow();
            hour[k] = (run.state(0).peakStep() + 1) * steps[k] / 3600;
        }
        assertEquals(1, peak[1] / peak[0], 0.2);
        assertEquals(hour[0], hour[1], 1.5);
    }

    /** A lone pulse travelling down a channel must arrive later and lower, never higher. */
    @Test
    void floodWavesFlattenDownstream() {
        java.util.ArrayList<Reach> chain = new java.util.ArrayList<>();
        int n = 30;
        for (int i = 0; i < n; i++) { // only the headwater, reach n-1, has land that sheds rain
            chain.add(new Reach(i, i - 1, i == n - 1 ? 20 : 0, 90, 1, 4000, 0.0008, 0.04, 20, 0, 0, true));
        }
        SequentialRun run = new SequentialRun(new Hydrology(new RiverNetwork(chain), new Storm(100, 0, 0, 40, 0, 0), 900), 800);
        for (int i = n - 2; i >= 0; i--) {
            assertTrue(run.state(i).peakFlow() < run.state(i + 1).peakFlow(), "reach " + i);
            assertTrue(run.state(i).peakStep() >= run.state(i + 1).peakStep(), "reach " + i);
        }
    }

    @Test
    void sameSeedSameBitsAndOtherSeedOtherBits() {
        long[] prints = new long[3];
        for (int k = 0; k < 3; k++) {
            RiverNetwork net = SyntheticBasin.generate(k == 2 ? 6 : 5, 100, 10);
            prints[k] = new SequentialRun(new Hydrology(net, STORM, 600), 300).state(0).fingerprint();
        }
        assertEquals(prints[0], prints[1]);
        assertNotEquals(prints[0], prints[2]);
    }

    /** A checkpoint taken mid-run must continue exactly where the original would have. */
    @Test
    void stateSurvivesSerializationMidRun() {
        RiverNetwork net = SyntheticBasin.generate(3, 1, 1);
        Hydrology h = new Hydrology(net, STORM, 600);
        ReachState a = h.initialState(0);
        double[] flows = new double[200];
        java.util.Arrays.setAll(flows, i -> i % 5);
        double[] again = flows.clone();
        h.advance(0, a, 0, flows, 0, 77);
        WireWriter w = new WireWriter();
        a.write(w);
        ReachState b = h.initialState(0);
        WireReader r = new WireReader(w.toBytes());
        b.read(r);
        r.end();
        h.advance(0, a, 77, flows, 77, 123);
        for (int step = 77; step < 200; step++) { // the copy goes one step at a time, which must not matter either
            h.advance(0, b, step, again, step, 1);
            assertEquals(flows[step], again[step]);
        }
        assertEquals(a.fingerprint(), b.fingerprint());
    }

    @Test
    void networkRejectsCyclesAndDanglingReaches() {
        assertThrows(IllegalArgumentException.class, () -> new RiverNetwork(List.of(reach(0, 1), reach(1, 0))));
        assertThrows(IllegalArgumentException.class, () -> new RiverNetwork(List.of(reach(0, 5))));
        assertThrows(IllegalArgumentException.class, () -> new RiverNetwork(List.of(reach(1, -1))));
        RiverNetwork ok = new RiverNetwork(List.of(reach(0, 2), reach(1, 2), reach(2, -1)));
        assertArrayEquals(new int[] {0, 1}, ok.upstream(2));
        assertEquals(3, ok.drainageKm2(2));
    }
}
