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

    /** Raise this whenever a change to this package changes any result, so that old checkpoints are not continued. */
    public static final int VERSION = 2;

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
            routing[i] = route(network, i, dtSeconds);
        }
    }

    private static Muskingum route(RiverNetwork network, int reach, double dtSeconds) {
        double reference = REFERENCE_YIELD * StrictMath.max(network.drainageKm2(reach), 0.01);
        return Muskingum.cunge(network.reach(reach), reference, dtSeconds);
    }

    /** Size of a reach's serialized {@link ReachState}. Short steps make it large: it remembers runoff step by step. */
    public static long stateBytes(RiverNetwork network, int reach, double dtSeconds) {
        long values = UnitHydrograph.steps(network.reach(reach).lagHours(), dtSeconds / 3600) + (long) route(network, reach, dtSeconds).sections();
        return ReachState.FIXED_BYTES + 8 * values;
    }

    /** About how much memory a reach takes here and in its network: some fixed objects and its unit hydrograph. */
    public static long sharedBytes(RiverNetwork network, int reach, double dtSeconds) {
        return 270 + 8L * UnitHydrograph.steps(network.reach(reach).lagHours(), dtSeconds / 3600);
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
     * Takes one reach through several steps. Going reach by reach through a block of steps, rather than step by step
     * through all reaches, gives the same bits several times faster, because each reach is fetched from memory once.
     *
     * @param first steps this state has already taken
     * @param flows from {@code at}, one value per step in m3/s: on entry the sum of the upstream reaches' outflows at the
     *     end of that step, on return this reach's own outflow
     */
    public void advance(int reach, ReachState s, int first, double[] flows, int at, int count) {
        Storm.Local rainHere = rain[reach];
        double retention = retentionMm[reach];
        double area = network.reach(reach).areaKm2();
        double[] uh = unitHydrograph[reach];
        double[] pending = s.pending;
        double[] section = s.section;
        Muskingum routed = routing[reach];
        double c1 = routed.c1();
        double c2 = routed.c2();
        double c3 = routed.c3();
        double excessBefore = s.excessMm;
        double inflowBefore = s.inflow;
        int head = first % uh.length;
        for (int i = 0; i < count; i++) {
            double fallen = rainHere.cumulativeMm((first + i + 1) * dtSeconds / 3600);
            double excess = Runoff.cumulativeExcessMm(fallen, retention);
            if (excess > excessBefore) {
                // 1 mm over 1 km2 is 1000 m3, released over the coming steps.
                double flow = (excess - excessBefore) * area * 1000 / dtSeconds;
                for (int k = 0, slot = head; k < uh.length; k++) {
                    pending[slot] += flow * uh[k];
                    slot = slot + 1 == uh.length ? 0 : slot + 1;
                }
            }
            excessBefore = excess;
            double in2 = flows[at + i] + pending[head];
            pending[head] = 0;
            head = head + 1 == uh.length ? 0 : head + 1;

            double in1 = inflowBefore;
            inflowBefore = in2;
            for (int j = 0; j < section.length; j++) {
                double out1 = section[j];
                double out2 = c1 * in2 + c2 * in1 + c3 * out1;
                section[j] = out2;
                in1 = out1;
                in2 = out2;
            }
            flows[at + i] = in2;
        }
        s.excessMm = excessBefore;
        s.inflow = inflowBefore;
        s.record(first, flows, at, count);
    }
}
