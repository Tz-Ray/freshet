package dev.freshet.runtime;

import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Everything a node may ask of the outside world: time, timers, the network and randomness.
 *
 * <p>Protocol code never touches a clock, a socket or a thread directly. In production the calls go to an event loop and
 * TCP; under test they go to a simulator that can replay an entire cluster, faults included, from one seed.
 *
 * <p>All callbacks for one node run on a single logical thread, so protocol code needs no locks.
 */
public interface Env {
    /** Monotonic milliseconds. Only differences are meaningful. */
    long now();

    /** Best effort: the message may be lost, delayed, duplicated or reordered. */
    void send(String to, byte[] payload);

    /** Runs the task on this node's thread after the delay. Forgotten if the node crashes. */
    void schedule(long delayMillis, Runnable task);

    RandomGenerator random();

    /**
     * Runs work too long for the node's thread somewhere else, then hands the result back on the node's thread. The work
     * must not touch anything the node's thread may touch meanwhile. One piece of work runs at a time, in the order given.
     */
    default <T> void offload(Supplier<T> work, Consumer<T> done) {
        T result = work.get();
        schedule(0, () -> done.accept(result));
    }

    /** Tells the transport where a node lives. Transports that already know may ignore it. */
    default void learnAddress(String node, String address) {}
}
