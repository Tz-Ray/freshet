package dev.freshet.node;

import dev.freshet.engine.RunStore;
import dev.freshet.runtime.Env;

/** Shared storage: checkpoints for workers and results for readers. */
interface Storage extends Results, AutoCloseable {
    /** The store as one node uses it. Answers arrive on that node's thread. */
    RunStore forNode(Env env);

    @Override
    default void close() {}
}
