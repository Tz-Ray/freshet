package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.engine.Coordinator;
import dev.freshet.engine.RunView;
import dev.freshet.engine.Scenario;
import dev.freshet.engine.Worker;
import dev.freshet.hydro.SequentialRun;
import dev.freshet.hydro.Storm;
import dev.freshet.raft.RaftNode;
import dev.freshet.runtime.FileJournal;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The simulator covers the logic. This covers what it replaces: sockets, files, threads and PostgreSQL. */
class RealClusterTest {
    @TempDir
    Path disk;

    private final Metrics metrics = new Metrics();
    private final Map<String, String> addresses = new HashMap<>();
    private final Map<String, NodeHost<Coordinator>> coordinators = new HashMap<>();
    private final Map<String, NodeHost<Worker>> workers = new HashMap<>();
    private Storage storage;

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private void startCoordinator(String id, List<String> all) throws Exception {
        int port = Integer.parseInt(addresses.get(id).split(":")[1]);
        NodeHost<Coordinator> host = new NodeHost<>(id, new TcpTransport(id, port, addresses, metrics), () -> { });
        host.start(env -> new Coordinator(id, all, env, new FileJournal(disk.resolve(id)), Coordinator.Config.DEFAULT, RaftNode.Listener.NONE));
        coordinators.put(id, host);
    }

    private void startWorker(String id, List<String> all) throws Exception {
        TcpTransport transport = new TcpTransport(id, 0, addresses, metrics);
        NodeHost<Worker> host = new NodeHost<>(id, transport, () -> { });
        host.start(env -> new Worker(id, "localhost:" + transport.port(), all, env, storage.forNode(env), new Worker.Config(200, 4000, 5, 200), metrics));
        workers.put(id, host);
    }

    private String leader() throws Exception {
        while (true) {
            for (Map.Entry<String, NodeHost<Coordinator>> e : coordinators.entrySet()) {
                if (!e.getValue().isStopped() && e.getValue().<Boolean>ask((c, a) -> a.complete(c.isLeader())).get(5, TimeUnit.SECONDS)) {
                    return e.getKey();
                }
            }
            Thread.sleep(50);
        }
    }

    private RunView view(String run) throws Exception {
        while (true) {
            RunView v = coordinators.get(leader()).<RunView>ask((c, a) -> c.run(run, (sure, view) -> a.complete(sure ? view : null))).get(5, TimeUnit.SECONDS);
            if (v != null) {
                return v;
            }
            Thread.sleep(50);
        }
    }

    @Test
    @Timeout(90)
    void killingNodesDoesNotChangeOneBit() throws Exception {
        try (EmbeddedPostgres server = EmbeddedPostgres.start();
                Storage postgres = new PostgresStorage(server.getJdbcUrl("postgres", "postgres"), "postgres", "postgres")) {
            storage = postgres;
            List<String> ids = List.of("c0", "c1", "c2");
            for (String id : ids) {
                addresses.put(id, "localhost:" + freePort());
            }
            for (String id : ids) {
                startCoordinator(id, ids);
            }
            for (int w = 0; w < 4; w++) {
                startWorker("w" + w, ids);
            }
            Scenario s = new Scenario(11, 3000, 100, 4000, 900, new Storm(100, 0, 0, 40, 20, 0.7), 12, 50);
            coordinators.get(leader()).<Coordinator.Submitted>ask((c, a) -> c.submit("run", s, s.countPartitions(), a::complete)).get(5, TimeUnit.SECONDS);
            Thread.sleep(3500);
            workers.get("w0").stop();
            Thread.sleep(700);
            String deposed = leader();
            coordinators.get(deposed).stop();
            workers.get("w1").stop();
            assertEquals(RunView.State.RUNNING, view("run").state(), "the run ended before anything failed");
            Thread.sleep(1000);
            startCoordinator(deposed, ids);
            startWorker("w0", ids);
            RunView v = view("run");
            while (v.state() == RunView.State.RUNNING) {
                Thread.sleep(200);
                v = view("run");
            }
            SequentialRun expected = new SequentialRun(s.build(), s.steps());
            assertEquals(RunView.State.COMPLETE, v.state());
            assertEquals(expected.fingerprint(), v.fingerprint());
            for (int reach = 0; reach < s.reaches(); reach += s.gaugeEvery()) {
                assertArrayEquals(expected.series(reach), storage.series("run", reach));
            }
            assertTrue(v.parts().stream().anyMatch(p -> p.epoch() > 1), "no partition ever changed hands");
            coordinators.values().forEach(NodeHost::stop);
            workers.values().forEach(NodeHost::stop);
        }
    }
}
