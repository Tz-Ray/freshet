package dev.freshet.node;

/** Carries messages between nodes, best effort. */
interface Transport extends AutoCloseable {
    @FunctionalInterface
    interface Receiver {
        void receive(String from, byte[] payload);
    }

    void listen(Receiver receiver);

    /** Never blocks. A message that cannot be sent soon is dropped. */
    void send(String to, byte[] payload);

    default void learnAddress(String node, String address) {}

    @Override
    void close();
}
