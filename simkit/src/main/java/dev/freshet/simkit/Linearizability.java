package dev.freshet.simkit;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Decides whether what clients saw of one register could have come from a single copy, each operation taking effect at
 * one instant between its call and its return. This is the search of Wing and Gong with Lowe's memoization.
 */
public final class Linearizability {
    public enum Kind { READ, WRITE, CAS }

    /** An operation whose outcome the client never learned has this return time. */
    public static final long NEVER = Long.MAX_VALUE;

    /**
     * @param expect for CAS, the value it requires
     * @param value the value written, or the value a read returned
     * @param ok for CAS, whether it reported success
     */
    public record Op(Kind kind, long call, long ret, long expect, long value, boolean ok) {}

    private record Visited(long done, long state) {}

    private final List<Op> ops;
    private final Set<Visited> seen = new HashSet<>();
    private final long completed;

    private Linearizability(List<Op> ops) {
        if (ops.size() > 64) {
            throw new IllegalArgumentException("at most 64 operations per register, got " + ops.size());
        }
        this.ops = ops;
        long mask = 0;
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).ret != NEVER) {
                mask |= 1L << i;
            }
        }
        completed = mask;
    }

    public static boolean check(List<Op> history, long initial) {
        return new Linearizability(history).search(0, initial);
    }

    private boolean search(long done, long state) {
        if ((done & completed) == completed) {
            return true;
        }
        if (!seen.add(new Visited(done, state))) {
            return false;
        }
        long firstReturn = NEVER;
        for (int i = 0; i < ops.size(); i++) {
            if ((done >>> i & 1) == 0) {
                firstReturn = Math.min(firstReturn, ops.get(i).ret);
            }
        }
        for (int i = 0; i < ops.size(); i++) {
            Op op = ops.get(i);
            if ((done >>> i & 1) != 0 || op.call > firstReturn) {
                continue;
            }
            long next = done | 1L << i;
            boolean unknown = op.ret == NEVER;
            if (unknown && (op.kind == Kind.READ || op.kind == Kind.CAS && op.expect != state)) {
                continue; // It would change nothing now, and nobody requires it. Trying it anyway doubles the work each time.
            }
            boolean fits = switch (op.kind) {
                case READ -> op.value == state && search(next, state);
                case WRITE -> search(next, op.value);
                case CAS -> {
                    boolean succeeds = state == op.expect;
                    yield (unknown || succeeds == op.ok) && search(next, succeeds ? op.value : state);
                }
            };
            if (fits) {
                return true;
            }
        }
        return false;
    }
}
