package dev.freshet.raft;

/** One slot of the replicated log. An empty command is the marker a new leader writes to open its term. */
record Entry(long term, byte[] command) {
    static final byte[] MARKER = {};

    boolean isMarker() {
        return command.length == 0;
    }
}
