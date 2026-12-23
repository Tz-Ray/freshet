package dev.freshet.hydro;

/**
 * Everything about a scenario that does not change while it runs: the network, the storm and each reach's coefficients.
 *
 * <p>Two nodes that build this from the same inputs get bit-identical coefficients. That is why the code uses
 * {@link StrictMath} and a fixed summation order: the cluster's correctness argument rests on it.
 */
public final class Hydrology {
    /** Discharge per unit of drained area at which channel coefficients are evaluated, m3/s per km2. */
    static final double REFERENCE_YIELD = 0.3;

    private final RiverNetwork network;
    private final double dtSeconds;
    private final Storm.Local[] rain;
    private final double[] retentionMm;
    private final double[][] unitHydrograph;
    private final Muskingum[] routing;

    public Hydrology(RiverNetwork network, Storm storm, double dtSeconds) {
        if (!(dtSeconds > 0)) {
            throw new IllegalArgumentException("bad step: " + dtSeconds);
        }
        this.network = network;
        this.dtSeconds = dtSeconds;
        int n = network.size();
        rain = new Storm.Local[n];
        retentionMm = new double[n];
        unitHydrograph = new double[n][];
        routing = new Muskingum[n];
        for (int i = 0; i < n; i++) {
            Reach r = network.reach(i);
            rain[i] = storm.at(r.x(), r.y());
            retentionMm[i] = Runoff.retentionMm(r.curveNumber());
            unitHydrograph[i] = UnitHydrograph.fractions(r.lagHours(), dtSeconds / 3600);
            double reference = REFERENCE_YIELD * StrictMath.max(network.drainageKm2(i), 0.01);
            routing[i] = Muskingum.cunge(r, reference, dtSeconds);
        }
    }

    public RiverNetwork network() {
        return network;
    }

    public double dtSeconds() {
        return dtSeconds;
    }

    public ReachState initialState(int reach) {
        return new ReachState(unitHydrograph[reach].length, routing[reach].sections());
    }

    /**
     * Advances one reach by one step and returns its outflow at the end of the step, in m3/s.
     *
     * @param step steps this state has already taken
     * @param upstreamFlow sum of the upstream reaches' outflows at the end of the same step
     */
    public double step(int reach, ReachState s, int step, double upstreamFlow) {
        double fallen = rain[reach].cumulativeMm((step + 1) * dtSeconds / 3600);
        double excess = Runoff.cumulativeExcessMm(fallen, retentionMm[reach]);
        double newRunoffMm = excess - s.excessMm;
        s.excessMm = excess;

        double[] uh = unitHydrograph[reach];
        int m = uh.length;
        int head = step % m;
        if (newRunoffMm > 0) {
            // 1 mm over 1 km2 is 1000 m3, released over the coming steps.
            double flow = newRunoffMm * network.reach(reach).areaKm2() * 1000 / dtSeconds;
            for (int k = 0; k < m; k++) {
                s.pending[(head + k) % m] += flow * uh[k];
            }
        }
        double inflow = upstreamFlow + s.pending[head];
        s.pending[head] = 0;

        Muskingum c = routing[reach];
        double in1 = s.inflow;
        double in2 = inflow;
        s.inflow = inflow;
        for (int j = 0; j < s.section.length; j++) {
            double out1 = s.section[j];
            double out2 = c.c1() * in2 + c.c2() * in1 + c.c3() * out1;
            s.section[j] = out2;
            in1 = out1;
            in2 = out2;
        }
        s.record(step, in2);
        return in2;
    }
}
