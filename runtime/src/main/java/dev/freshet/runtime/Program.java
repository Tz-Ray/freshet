package dev.freshet.runtime;

/** Code that runs on a node. It is built with an {@link Env}, starts its own timers, and then reacts to messages. */
@FunctionalInterface
public interface Program {
    void onMessage(String from, byte[] payload);

    /** Lets go of files and the like. Called once after the last message, unless the node crashes. */
    default void close() {}
}
