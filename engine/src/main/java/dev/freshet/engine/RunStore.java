package dev.freshet.engine;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Durable, shared storage for checkpoints and results. Calls return at once; answers arrive on the caller's node thread.
 * An answer may never come if the node crashes, and then the operation may or may not have happened.
 */
public interface RunStore {
    enum Saved {
        /** Durable now, whether this call or an earlier identical one put it there. */
        OK,
        /** A different checkpoint exists for the same step. Some node computed something else. */
        DIVERGED,
        /** Unknown. Try again. */
        FAILED
    }

    /** @param found null if the store could not answer */
    record Loaded(Optional<Checkpoint> found) {}

    /** Finds the partition's checkpoint with the highest step. Its results need not be filled in. */
    void latest(String run, int partition, Consumer<Loaded> done);

    /** Stores state and results together or not at all. */
    void save(Checkpoint checkpoint, Consumer<Saved> done);
}
