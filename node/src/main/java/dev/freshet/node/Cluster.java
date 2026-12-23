package dev.freshet.node;

import dev.freshet.engine.Coordinator;
import java.net.URI;
import java.util.List;
import java.util.Optional;

/** The coordinators as the HTTP API sees them. */
interface Cluster {
    List<String> coordinators();

    /** The coordinator to ask: this process's own, or in dev mode the leader. Empty if none is running. */
    Optional<NodeHost<Coordinator>> local();

    /** Where another coordinator serves HTTP, if it is in another process. */
    Optional<URI> http(String coordinator);

    /** Kills or restarts a node. Returns false if this cluster does not allow it or has no such node. */
    default boolean chaos(String node, String action) {
        return false;
    }

    default boolean allowsChaos() {
        return false;
    }
}
