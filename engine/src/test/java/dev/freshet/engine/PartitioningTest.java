package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.hydro.Reach;
import dev.freshet.hydro.RiverNetwork;
import dev.freshet.hydro.SyntheticBasin;
import org.junit.jupiter.api.Test;

class PartitioningTest {
    @Test
    void piecesAreConnectedBalancedAndComplete() {
        for (long seed = 0; seed < 200; seed++) {
            int n = 1 + (int) (seed * 37 % 900);
            int wanted = 1 + (int) (seed % 17);
            RiverNetwork net = SyntheticBasin.generate(seed, n, 5);
            Partitioning parts = new Partitioning(net, wanted);
            int target = (n + wanted - 1) / wanted;
            int seen = 0;
            for (int p = 0; p < parts.count(); p++) {
                int[] members = parts.members(p);
                seen += members.length;
                assertTrue(members.length <= 2 * target, "piece of " + members.length + " for a target of " + target);
                for (int i : members) {
                    assertEquals(p, parts.partitionOf(i));
                    int d = net.reach(i).downstream();
                    boolean leaves = d == Reach.OUTLET || parts.partitionOf(d) != p;
                    assertEquals(i == parts.outlet(p), leaves, "only the outlet may drain out of a piece");
                }
            }
            assertEquals(n, seen);
            assertTrue(parts.count() <= wanted + 1);
        }
    }
}
