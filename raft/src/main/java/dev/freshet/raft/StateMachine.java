package dev.freshet.raft;

/** What the log drives. It must be deterministic: every node applies the same commands and must end up the same. */
public interface StateMachine {
    /** Applies a committed command and returns the answer for whoever proposed it. */
    byte[] apply(long index, byte[] command);

    byte[] snapshot();

    /** Replaces the whole state with an earlier {@link #snapshot()}. */
    void restore(byte[] snapshot);
}
