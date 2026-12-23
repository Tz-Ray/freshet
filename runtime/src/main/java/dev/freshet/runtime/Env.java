package dev.freshet.runtime;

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

    /** Tells the transport where a node lives. Transports that already know may ignore it. */
    default void learnAddress(String node, String address) {}
}
