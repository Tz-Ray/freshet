package dev.freshet.hydro;

import java.util.Arrays;
import java.util.List;

/** Reaches that drain into each other without cycles. Ids are dense: reach {@code i} is at position {@code i}. */
public final class RiverNetwork {
    private final Reach[] reaches;
    private final int[][] upstream;
    private final int[] order;
    private final double[] drainageKm2;

    public RiverNetwork(List<Reach> reaches) {
        int n = reaches.size();
        this.reaches = reaches.toArray(new Reach[0]);
        int[] inDegree = new int[n];
        for (int i = 0; i < n; i++) {
            Reach r = this.reaches[i];
            if (r.id() != i) {
                throw new IllegalArgumentException("reach " + r.id() + " is at position " + i);
            }
            if (r.downstream() >= n) {
                throw new IllegalArgumentException("reach " + i + " flows into unknown reach " + r.downstream());
            }
            if (r.downstream() != Reach.OUTLET) {
                inDegree[r.downstream()]++;
            }
        }
        upstream = new int[n][];
        for (int i = 0; i < n; i++) {
            upstream[i] = new int[inDegree[i]];
        }
        int[] fill = new int[n];
        for (int i = 0; i < n; i++) { // ascending, so every upstream list is sorted by id
            int d = this.reaches[i].downstream();
            if (d != Reach.OUTLET) {
                upstream[d][fill[d]++] = i;
            }
        }
        order = topologicalOrder(inDegree);
        drainageKm2 = new double[n];
        for (int i : order) {
            double total = this.reaches[i].areaKm2();
            for (int u : upstream[i]) {
                total += drainageKm2[u];
            }
            drainageKm2[i] = total;
        }
    }

    private int[] topologicalOrder(int[] inDegree) {
        int n = reaches.length;
        int[] out = new int[n];
        int[] waiting = inDegree.clone();
        int tail = 0;
        for (int i = 0; i < n; i++) {
            if (waiting[i] == 0) {
                out[tail++] = i;
            }
        }
        for (int head = 0; head < tail; head++) {
            int d = reaches[out[head]].downstream();
            if (d != Reach.OUTLET && --waiting[d] == 0) {
                out[tail++] = d;
            }
        }
        if (tail != n) {
            throw new IllegalArgumentException((n - tail) + " reaches lie on or below a cycle");
        }
        return out;
    }

    public int size() {
        return reaches.length;
    }

    public Reach reach(int id) {
        return reaches[id];
    }

    /** Reaches flowing directly into this one, ascending by id. The order fixes how floating-point sums round. */
    public int[] upstream(int id) {
        return upstream[id].clone();
    }

    int[] upstreamUnsafe(int id) {
        return upstream[id];
    }

    /** Every reach, each one after everything upstream of it. */
    public int[] order() {
        return Arrays.copyOf(order, order.length);
    }

    /** Total land draining through this reach, itself included. */
    public double drainageKm2(int id) {
        return drainageKm2[id];
    }
}
