package dev.freshet.engine;

import dev.freshet.hydro.Reach;
import dev.freshet.hydro.RiverNetwork;
import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a river into connected pieces of similar size.
 *
 * <p>Each piece drains through exactly one reach. The pieces therefore form a tree of their own, nothing ever flows in a
 * circle between them, and no two machines can end up waiting for each other.
 */
public final class Partitioning {
    private final int[][] members;
    private final int[] downstream;
    private final int[][] upstream;
    private final int[] partitionOf;

    public Partitioning(RiverNetwork net, int wanted) {
        int n = net.size();
        int target = Math.max(1, (n + wanted - 1) / wanted);
        int[] order = net.order();
        int[] weight = new int[n];
        boolean[] root = new boolean[n];
        List<Integer> roots = new ArrayList<>();
        for (int i : order) {
            weight[i]++;
            int d = net.reach(i).downstream();
            if (d == Reach.OUTLET || weight[i] >= target) {
                root[i] = true;
                roots.add(i);
            } else {
                weight[d] += weight[i];
            }
        }
        partitionOf = new int[n];
        int count = roots.size();
        for (int p = 0; p < count; p++) {
            partitionOf[roots.get(p)] = p;
        }
        int[] size = new int[count];
        for (int k = n - 1; k >= 0; k--) { // downstream first
            int i = order[k];
            if (!root[i]) {
                partitionOf[i] = partitionOf[net.reach(i).downstream()];
            }
            size[partitionOf[i]]++;
        }
        members = new int[count][];
        for (int p = 0; p < count; p++) {
            members[p] = new int[size[p]];
        }
        int[] fill = new int[count];
        for (int i : order) {
            int p = partitionOf[i];
            members[p][fill[p]++] = i;
        }
        downstream = new int[count];
        List<List<Integer>> above = new ArrayList<>();
        for (int p = 0; p < count; p++) {
            above.add(new ArrayList<>());
        }
        for (int p = 0; p < count; p++) {
            int d = net.reach(outlet(p)).downstream();
            downstream[p] = d == Reach.OUTLET ? -1 : partitionOf[d];
            if (downstream[p] >= 0) {
                above.get(downstream[p]).add(p);
            }
        }
        upstream = above.stream().map(l -> l.stream().mapToInt(Integer::intValue).toArray()).toArray(int[][]::new);
    }

    public int count() {
        return members.length;
    }

    public int partitionOf(int reach) {
        return partitionOf[reach];
    }

    /** The partition's reaches, upstream first. */
    int[] members(int partition) {
        return members[partition];
    }

    /** The one reach through which the partition drains. */
    int outlet(int partition) {
        return members[partition][members[partition].length - 1];
    }

    /** The partition this one drains into, or -1. */
    int downstream(int partition) {
        return downstream[partition];
    }

    int[] upstream(int partition) {
        return upstream[partition];
    }
}
