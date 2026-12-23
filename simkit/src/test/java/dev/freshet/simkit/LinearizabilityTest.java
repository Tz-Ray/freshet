package dev.freshet.simkit;

import static dev.freshet.simkit.Linearizability.NEVER;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.simkit.Linearizability.Kind;
import dev.freshet.simkit.Linearizability.Op;
import java.util.List;
import org.junit.jupiter.api.Test;

class LinearizabilityTest {
    private static Op write(long call, long ret, long v) {
        return new Op(Kind.WRITE, call, ret, 0, v, true);
    }

    private static Op read(long call, long ret, long v) {
        return new Op(Kind.READ, call, ret, 0, v, true);
    }

    private static Op cas(long call, long ret, long expect, long v, boolean ok) {
        return new Op(Kind.CAS, call, ret, expect, v, ok);
    }

    private static boolean ok(Op... ops) {
        return Linearizability.check(List.of(ops), 0);
    }

    @Test
    void acceptsLegalHistories() {
        assertTrue(ok());
        assertTrue(ok(write(0, 1, 5), read(2, 3, 5)));
        assertTrue(ok(write(0, 10, 5), read(1, 2, 0), read(3, 4, 5)), "a concurrent write may land between two reads");
        assertTrue(ok(cas(0, 1, 0, 7, true), cas(2, 3, 0, 8, false), read(4, 5, 7)));
        assertTrue(ok(write(0, NEVER, 5), read(10, 11, 5)), "a lost write may still have happened");
        assertTrue(ok(write(0, NEVER, 5), read(10, 11, 0)), "or not");
    }

    @Test
    void rejectsImpossibleHistories() {
        assertFalse(ok(write(0, 1, 5), read(2, 3, 0)), "stale read");
        assertFalse(ok(write(0, 10, 5), read(1, 2, 5), read(3, 4, 0)), "time went backwards");
        assertFalse(ok(cas(0, 1, 0, 7, true), cas(2, 3, 0, 8, true)), "two winners");
        assertFalse(ok(read(0, 1, 9)), "a value nobody wrote");
        assertFalse(ok(write(5, NEVER, 9), read(0, 1, 9)), "a value read before it was written");
    }
}
