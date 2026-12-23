package dev.freshet.node;

import java.util.List;
import java.util.Map;

/** Reads what runs have produced and saved so far. */
interface Results {
    /** @param flowSum sum of the outflow over all steps, m3/s */
    record Peak(int reach, double peakFlow, int peakStep, double flowSum) {}

    /** The results cannot be read at the moment. */
    final class Unavailable extends RuntimeException {
        Unavailable(Throwable cause) {
            super("the results cannot be read at the moment", cause);
        }
    }

    /** How many steps of each partition are saved. Partitions with none may be missing. */
    Map<Integer, Integer> savedSteps(String run);

    /** The saved flows of one gauge from step 0 on, or an empty array. */
    double[] series(String run, int reach);

    /** For each gauge, its flows at steps {@code from, from + stride, ...} below {@code to}. NaN where not saved yet. */
    Map<Integer, double[]> frames(String run, int from, int to, int stride);

    /** The reaches with the largest peaks, among finished partitions. */
    List<Peak> peaks(String run, int limit);
}
