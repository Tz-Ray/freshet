package dev.freshet.engine;

import java.util.List;

/** A run as its coordinators know it. */
public record RunView(String run, Scenario scenario, State state, List<Part> parts, long fingerprint) {
    public enum State {
        RUNNING,
        COMPLETE,
        /** Two workers computed different values for the same step. The results must not be used. */
        DIVERGED,
        /** Someone gave up on it. */
        CANCELLED
    }

    /** @param epoch how many times the partition has been handed out */
    public record Part(String worker, long epoch, boolean done) {}
}
