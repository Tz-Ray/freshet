package dev.freshet.hydro;

/** The SCS triangular unit hydrograph: how one step's runoff spreads over the steps that follow. */
public final class UnitHydrograph {
    private UnitHydrograph() {}

    /**
     * Fraction of the runoff volume released in each step. The fractions sum to one.
     *
     * <p>Time to peak is {@code D/2 + lag} and the base is 2.67 times that, D being the step. Each fraction is the exact
     * area of the triangle over its step, so no volume is lost to sampling.
     */
    public static double[] fractions(double lagHours, double stepHours) {
        double peak = stepHours / 2 + lagHours;
        double base = 2.67 * peak;
        int n = steps(lagHours, stepHours);
        double[] w = new double[n];
        double before = 0;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            double after = areaUpTo(StrictMath.min((i + 1) * stepHours, base), peak, base);
            w[i] = after - before;
            sum += w[i];
            before = after;
        }
        for (int i = 0; i < n; i++) {
            w[i] /= sum;
        }
        return w;
    }

    /** How many steps the runoff of one step spreads over. */
    static int steps(double lagHours, double stepHours) {
        return (int) StrictMath.ceil(2.67 * (stepHours / 2 + lagHours) / stepHours);
    }

    private static double areaUpTo(double t, double peak, double base) {
        if (t <= peak) {
            return t * t / (peak * base);
        }
        double left = base - t;
        return 1 - left * left / ((base - peak) * base);
    }
}
