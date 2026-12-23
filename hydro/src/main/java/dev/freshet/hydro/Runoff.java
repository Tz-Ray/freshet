package dev.freshet.hydro;

/** NRCS (SCS) curve-number runoff, as in TR-55, in millimetres. */
public final class Runoff {
    private Runoff() {}

    /** Potential maximum retention S for a curve number. */
    public static double retentionMm(double curveNumber) {
        return 25400.0 / curveNumber - 254.0;
    }

    /** Cumulative runoff from cumulative rain, with the standard initial abstraction of 0.2 S. */
    public static double cumulativeExcessMm(double rainMm, double retentionMm) {
        double initial = 0.2 * retentionMm;
        if (rainMm <= initial) {
            return 0;
        }
        double effective = rainMm - initial;
        return effective * effective / (effective + retentionMm);
    }
}
