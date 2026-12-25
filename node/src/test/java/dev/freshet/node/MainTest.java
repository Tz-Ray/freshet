package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MainTest {
    @Test
    void aHigherSpeedIsNeverSlower() {
        assertEquals(200, Main.turn(4000, 50));
        int before = 0;
        for (int speed : new int[] {100, 4000, 42_949_672, 42_949_673, 50_000_000, 100_000_000, Integer.MAX_VALUE}) {
            int turn = Main.turn(speed, 50);
            assertTrue(turn >= before, "--speed " + speed + " computes " + turn + " reach-steps at a time, a lower one " + before);
            before = turn;
        }
    }
}
