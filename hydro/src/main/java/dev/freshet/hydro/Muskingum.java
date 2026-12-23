package dev.freshet.hydro;

/**
 * Muskingum channel routing with Cunge's physical estimate of its two parameters.
 *
 * <p>A reach is split into {@code sections} equal pieces, each routed by {@code O2 = c1*I2 + c2*I1 + c3*O1}. The
 * coefficients sum to one, which conserves volume, and are never negative, which rules out negative flow.
 */
public record Muskingum(int sections, double c1, double c2, double c3) {

    /** Classic Muskingum: K is travel time, X weighs inflow against outflow in storage. K and dt share a unit. */
    public static Muskingum classic(double k, double x, double dt) {
        double d = 2 * k * (1 - x) + dt;
        return new Muskingum(1, (dt - 2 * k * x) / d, (dt + 2 * k * x) / d, (2 * k * (1 - x) - dt) / d);
    }

    /**
     * Cunge's parameters for a wide rectangular channel at a reference discharge.
     *
     * <p>Sections are sized so that the flood wave crosses about one per step. The travel time K is never touched, so a wave
     * takes as long as the channel is long, whatever the step. X only decides how much it flattens on the way. It is kept
     * where no coefficient is negative, which for reaches much shorter than a step means below zero.
     */
    public static Muskingum cunge(Reach r, double referenceFlow, double dtSeconds) {
        double unitFlow = referenceFlow / r.widthM();
        double depth = StrictMath.pow(r.manningN() * unitFlow / StrictMath.sqrt(r.slope()), 0.6);
        double celerity = 5.0 / 3.0 * unitFlow / depth;
        int sections = (int) StrictMath.max(1, StrictMath.round(r.lengthM() / (celerity * dtSeconds)));
        double dx = r.lengthM() / sections;
        double k = dx / celerity;
        double x = 0.5 * (1 - unitFlow / (r.slope() * celerity * dx));
        double half = dtSeconds / (2 * k);
        x = StrictMath.max(-half, StrictMath.min(x, StrictMath.min(half, 1 - half)));
        Muskingum m = classic(k, x, dtSeconds);
        // Rounding can leave a coefficient that should be zero a hair below it.
        return new Muskingum(sections, StrictMath.max(0, m.c1), StrictMath.max(0, m.c2), StrictMath.max(0, m.c3));
    }
}
