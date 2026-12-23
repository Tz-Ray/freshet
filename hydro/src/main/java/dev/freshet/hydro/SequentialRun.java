package dev.freshet.hydro;

/** Runs a whole scenario in one loop on one thread: the plain answer every distributed run must reproduce. */
public final class SequentialRun {
    private final ReachState[] states;
    private final double[][] series;

    public SequentialRun(Hydrology h, int steps) {
        RiverNetwork net = h.network();
        int n = net.size();
        states = new ReachState[n];
        series = new double[n][];
        for (int i = 0; i < n; i++) {
            states[i] = h.initialState(i);
            if (net.reach(i).gauge()) {
                series[i] = new double[steps];
            }
        }
        int[] order = net.order();
        double[] flow = new double[n];
        for (int step = 0; step < steps; step++) {
            for (int i : order) {
                double in = 0;
                for (int u : net.upstreamUnsafe(i)) {
                    in += flow[u];
                }
                flow[i] = h.step(i, states[i], step, in);
                if (series[i] != null) {
                    series[i][step] = flow[i];
                }
            }
        }
    }

    public ReachState state(int reach) {
        return states[reach];
    }

    /** Digest of every outflow of every reach at every step. */
    public long fingerprint() {
        long sum = 0;
        for (int i = 0; i < states.length; i++) {
            sum += states[i].share(i);
        }
        return sum;
    }

    /** Every outflow of a gauge reach. */
    public double[] series(int gauge) {
        return series[gauge].clone();
    }
}
