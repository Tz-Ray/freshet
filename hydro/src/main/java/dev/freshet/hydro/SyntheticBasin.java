package dev.freshet.hydro;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/** Grows a random but river-like network: long main stems, tributaries joining two at a time, one outlet (reach 0). */
public final class SyntheticBasin {
    private SyntheticBasin() {}

    /** The same seed and size give the same network on every machine. */
    public static RiverNetwork generate(long seed, int reaches, int gaugeEvery) {
        if (reaches < 1 || gaugeEvery < 1) {
            throw new IllegalArgumentException("bad basin: " + reaches + " reaches, gauge every " + gaugeEvery);
        }
        SplittableRandom rnd = new SplittableRandom(seed);
        int[] down = new int[reaches];
        int[] tributaries = new int[reaches];
        double[] x = new double[reaches];
        double[] y = new double[reaches];
        double[] heading = new double[reaches];
        double[] length = new double[reaches];
        int[] open = new int[reaches]; // reaches that can still take a tributary
        int openCount = 1;
        down[0] = Reach.OUTLET;
        heading[0] = StrictMath.PI / 4;
        length[0] = 2000;
        for (int i = 1; i < reaches; i++) {
            // Mostly extend a recent reach, which grows long stems; sometimes branch off anywhere.
            int recent = StrictMath.min(openCount, 24);
            int slot = rnd.nextDouble() < 0.75 ? openCount - 1 - rnd.nextInt(recent) : rnd.nextInt(openCount);
            int d = open[slot];
            down[i] = d;
            if (++tributaries[d] == 2) {
                open[slot] = open[--openCount];
            }
            open[openCount++] = i;
            length[i] = 800 + 3200 * rnd.nextDouble();
            heading[i] = heading[d] + (rnd.nextDouble() - 0.5) * 1.2;
            double km = (length[i] + length[d]) / 2000;
            x[i] = x[d] + km * StrictMath.cos(heading[i]);
            y[i] = y[d] + km * StrictMath.sin(heading[i]);
        }
        double[] area = new double[reaches];
        double[] drained = new double[reaches];
        for (int i = reaches - 1; i >= 0; i--) { // ids grow upstream, so this visits upstream first
            area[i] = 0.5 + 4.5 * rnd.nextDouble();
            drained[i] += area[i];
            if (i > 0) {
                drained[down[i]] += drained[i];
            }
        }
        List<Reach> out = new ArrayList<>(reaches);
        for (int i = 0; i < reaches; i++) {
            double width = 2.5 * StrictMath.pow(drained[i], 0.45);
            double slope = StrictMath.max(2e-4, 0.02 * StrictMath.pow(drained[i], -0.4));
            double curveNumber = 60 + 30 * rnd.nextDouble();
            double lag = 0.4 + 0.5 * StrictMath.sqrt(area[i]);
            double n = 0.03 + 0.03 * rnd.nextDouble();
            out.add(new Reach(i, down[i], area[i], curveNumber, lag, length[i], slope, n, width, x[i], y[i], i % gaugeEvery == 0));
        }
        return new RiverNetwork(out);
    }
}
