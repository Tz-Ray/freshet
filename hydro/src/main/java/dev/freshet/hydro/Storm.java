package dev.freshet.hydro;

/**
 * A 24-hour design storm (NRCS Type II) whose core drifts across the basin.
 *
 * @param depthMm rain under the core over the whole storm
 * @param radiusKm distance from the track at which rain falls to about 60 percent
 * @param speedKmh drift speed towards {@code headingDeg}, measured from east, anticlockwise
 */
public record Storm(double depthMm, double centreX, double centreY, double radiusKm, double speedKmh, double headingDeg) {
    /** NRCS Type II cumulative rainfall, as (hour, fraction) pairs (Chow, Maidment and Mays, table 14.4.1). */
    private static final double[][] TYPE_II = {
        {0, 0}, {2, .022}, {4, .048}, {6, .080}, {7, .098}, {8, .120}, {8.5, .133}, {9, .147}, {9.5, .163}, {9.75, .172},
        {10, .181}, {10.5, .204}, {11, .235}, {11.5, .283}, {11.75, .357}, {12, .663}, {12.5, .735}, {13, .772},
        {13.5, .799}, {14, .820}, {16, .880}, {20, .952}, {24, 1}
    };

    public Storm {
        range("depthMm", depthMm, 0, 10_000);
        range("centreX", centreX, -100_000, 100_000);
        range("centreY", centreY, -100_000, 100_000);
        range("radiusKm", radiusKm, 0.001, 100_000);
        range("speedKmh", speedKmh, 0, 1000);
        range("headingDeg", headingDeg, -360, 360);
    }

    private static void range(String name, double value, double min, double max) {
        if (!(value >= min && value <= max)) {
            throw new IllegalArgumentException("storm: " + name + " must be between " + min + " and " + max + ", got " + value);
        }
    }

    /** Fraction of the 24-hour total fallen by the given hour. */
    public static double typeII(double hour) {
        if (hour <= 0) {
            return 0;
        }
        if (hour > 24) {
            return 1;
        }
        for (int i = 1; i < TYPE_II.length; i++) {
            if (hour <= TYPE_II[i][0]) {
                double[] a = TYPE_II[i - 1];
                double[] b = TYPE_II[i];
                return a[1] + (b[1] - a[1]) * (hour - a[0]) / (b[0] - a[0]);
            }
        }
        throw new IllegalArgumentException("not a time: " + hour);
    }

    /**
     * The storm as one point experiences it.
     *
     * @param totalMm rain over the whole storm
     * @param delayHours when it starts: the storm reaches each point as it drifts past
     */
    public record Local(double totalMm, double delayHours) {
        /** Rain fallen by the given hour. */
        public double cumulativeMm(double hour) {
            return totalMm * typeII(hour - delayHours);
        }
    }

    public Local at(double x, double y) {
        double dx = x - centreX;
        double dy = y - centreY;
        double heading = StrictMath.toRadians(headingDeg);
        double along = dx * StrictMath.cos(heading) + dy * StrictMath.sin(heading);
        double across = -dx * StrictMath.sin(heading) + dy * StrictMath.cos(heading);
        double scale = StrictMath.exp(-0.5 * (across / radiusKm) * (across / radiusKm));
        return new Local(depthMm * scale, speedKmh == 0 ? 0 : StrictMath.max(0, along / speedKmh));
    }
}
