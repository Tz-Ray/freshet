package dev.freshet.hydro;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Checks the methods against published worked examples and closed-form answers, not against our own output. */
class TextbookTest {
    /** Chow, Maidment and Mays, Applied Hydrology (1988), example 8.4.1: K = 2.3 h, X = 0.15, dt = 1 h. */
    @Test
    void muskingumMatchesAppliedHydrology() {
        double[] in = {93, 137, 208, 320, 442, 546, 630, 678, 691, 675, 634, 571, 477, 390, 329, 247, 184, 134, 108, 90};
        double[] out = {85, 91, 114, 159, 233, 324, 420, 509, 578, 623, 642, 635, 603, 546, 479, 413, 341, 274, 215, 170};
        Muskingum m = Muskingum.classic(2.3, 0.15, 1);
        assertEquals(0.0631, m.c1(), 5e-5);
        assertEquals(0.3442, m.c2(), 5e-5);
        assertEquals(0.5927, m.c3(), 5e-5);
        double q = out[0];
        for (int i = 1; i < in.length; i++) {
            q = m.c1() * in[i] + m.c2() * in[i - 1] + m.c3() * q;
            assertEquals(out[i], q, 1.0, "hour " + (i + 1));
        }
    }

    /** With X = 0 the method is a linear reservoir, whose answer to a constant inflow is 1 - exp(-t/K). */
    @Test
    void zeroXIsALinearReservoir() {
        double k = 5;
        double dt = 0.01;
        Muskingum m = Muskingum.classic(k, 0, dt);
        double q = 0;
        for (int i = 1; i <= 2000; i++) {
            q = m.c1() + m.c2() + m.c3() * q;
            assertEquals(1 - Math.exp(-i * dt / k), q, 1.1e-3);
        }
    }

    /** TR-55's equation 2-3 in inches: 5 in of rain on CN 80 gives S = 2.5 and Q = 4.5^2 / 7. */
    @Test
    void curveNumberRunoff() {
        double s = Runoff.retentionMm(80);
        assertEquals(2.5 * 25.4, s, 1e-9);
        assertEquals(4.5 * 4.5 / 7 * 25.4, Runoff.cumulativeExcessMm(5 * 25.4, s), 1e-9);
        assertEquals(0, Runoff.cumulativeExcessMm(0.2 * s, s));
    }

    @Test
    void unitHydrographHasTheRightShape() {
        double lag = 3;
        double dt = 0.05;
        double[] w = UnitHydrograph.fractions(lag, dt);
        double sum = 0;
        int peak = 0;
        for (int i = 0; i < w.length; i++) {
            assertTrue(w[i] >= 0);
            sum += w[i];
            peak = w[i] > w[peak] ? i : peak;
        }
        double tp = dt / 2 + lag;
        assertEquals(1, sum, 1e-12);
        assertEquals(tp, (peak + 0.5) * dt, dt);
        assertEquals(2 / (2.67 * tp), w[peak] / dt, 0.01 * 2 / (2.67 * tp));
    }

    @Test
    void typeIIStormDropsHalfItsRainNearNoon() {
        assertEquals(0, Storm.typeII(-1));
        assertEquals(1, Storm.typeII(24));
        assertEquals(1, Storm.typeII(99));
        assertTrue(Storm.typeII(12.5) - Storm.typeII(11.5) > 0.44);
        for (int i = 1; i <= 2400; i++) {
            assertTrue(Storm.typeII(i / 100.0) >= Storm.typeII((i - 1) / 100.0));
        }
    }
}
