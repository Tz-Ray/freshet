package dev.freshet.node;

import dev.freshet.engine.Coordinator;
import dev.freshet.engine.Worker;
import dev.freshet.raft.RaftNode;
import dev.freshet.runtime.Journal;
import dev.freshet.runtime.Program;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/** A whole cluster in one process, whose nodes can be killed and restarted. For trying things out and for tests. */
final class DevCluster implements Cluster, AutoCloseable {
    /** Memory that stands in for a coordinator's disk: it outlives the node, not the process. */
    private static final class MemoryJournal implements Journal {
        private List<byte[]> records = new ArrayList<>();

        @Override
        public synchronized List<byte[]> load() {
            return new ArrayList<>(records);
        }

        @Override
        public synchronized void append(byte[] record) {
            records.add(record);
        }

        @Override
        public void sync() {}

        @Override
        public synchronized void rewrite(List<byte[]> replacement) {
            records = new ArrayList<>(replacement);
        }
    }

    private final List<String> coordinatorIds = List.of("coordinator-0", "coordinator-1", "coordinator-2");
    private final Map<String, NodeHost<? extends Program>> hosts = new ConcurrentHashMap<>();
    private final Map<String, NodeHost<Coordinator>> coordinators = new TreeMap<>();
    private final Map<String, Journal> disks = new ConcurrentHashMap<>();
    private final LocalNetwork network;
    private final Storage storage;
    private final Metrics metrics;
    private final Worker.Config workerConfig;

    DevCluster(int workers, Storage storage, Metrics metrics, Worker.Config workerConfig) {
        this.storage = storage;
        this.metrics = metrics;
        this.workerConfig = workerConfig;
        network = new LocalNetwork(metrics);
        coordinatorIds.forEach(this::startCoordinator);
        for (int i = 0; i < workers; i++) {
            startWorker("worker-" + i);
        }
    }

    private void startCoordinator(String id) {
        NodeHost<Coordinator> host = new NodeHost<>(id, network.connect(id), () -> { });
        host.start(env -> new Coordinator(id, coordinatorIds, env, disks.computeIfAbsent(id, k -> new MemoryJournal()),
                Coordinator.Config.DEFAULT, RaftNode.Listener.NONE));
        synchronized (coordinators) {
            coordinators.put(id, host);
        }
        hosts.put(id, host);
    }

    private void startWorker(String id) {
        NodeHost<Worker> host = new NodeHost<>(id, network.connect(id), () -> { });
        host.start(env -> new Worker(id, id, coordinatorIds, env, storage.forNode(env), workerConfig, metrics));
        hosts.put(id, host);
    }

    @Override
    public List<String> coordinators() {
        return coordinatorIds;
    }

    @Override
    public Optional<NodeHost<Coordinator>> local() {
        List<NodeHost<Coordinator>> running;
        synchronized (coordinators) {
            running = coordinators.values().stream().filter(h -> !h.isStopped()).toList();
        }
        for (NodeHost<Coordinator> h : running) {
            try {
                if (h.<Boolean>ask((c, answer) -> answer.complete(c.isLeader())).get(1, java.util.concurrent.TimeUnit.SECONDS)) {
                    return Optional.of(h);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                continue; // killed while being asked
            }
        }
        return running.stream().findFirst();
    }

    @Override
    public Optional<URI> http(String coordinator) {
        return Optional.empty();
    }

    @Override
    public Map<String, Boolean> killable() {
        Map<String, Boolean> out = new TreeMap<>();
        hosts.forEach((id, host) -> out.put(id, !host.isStopped()));
        return out;
    }

    @Override
    public synchronized boolean chaos(String node, String action) {
        NodeHost<?> host = hosts.get(node);
        if (host == null) {
            return false;
        }
        switch (action) {
            case "kill" -> host.stop();
            case "restart" -> {
                if (host.isStopped()) {
                    if (coordinatorIds.contains(node)) {
                        startCoordinator(node);
                    } else {
                        startWorker(node);
                    }
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        hosts.values().forEach(NodeHost::stop);
    }
}
