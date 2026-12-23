package dev.freshet.node;

import dev.freshet.engine.Coordinator;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The coordinators as the HTTP API sees them. */
interface Cluster {
    List<String> coordinators();

    /** The coordinator to ask: this process's own, or in dev mode the leader. Empty if none is running. */
    Optional<NodeHost<Coordinator>> local();

    /** Where another coordinator serves HTTP, if it is in another process. */
    Optional<URI> http(String coordinator);

    /** Every node that may be killed and restarted from here, and whether it runs. Empty outside dev mode. */
    default Map<String, Boolean> killable() {
        return Map.of();
    }

    /** Kills or restarts one of those. Returns false if there is no such node or action. */
    default boolean chaos(String node, String action) {
        return false;
    }
}
