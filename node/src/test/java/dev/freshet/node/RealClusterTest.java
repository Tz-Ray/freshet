package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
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
            Scenario s = new Scenario(11, 3000, 100, 6000, 900, new Storm(100, 0, 0, 40, 20, 40), 12, 50);
            int partitions = s.countPartitions(); // not on the leader's thread, which would be silent meanwhile and be replaced
            while (coordinators.get(leader()).<Coordinator.Submitted>ask((c, a) -> c.submit("r", s, partitions, a::complete)).get(5, TimeUnit.SECONDS)
                    != Coordinator.Submitted.ACCEPTED) {
                Thread.sleep(50);
            }
            Thread.sleep(3500);
            workers.get("w0").stop();
            Thread.sleep(700);
            String deposed = leader();
            coordinators.get(deposed).stop();
            workers.get("w1").stop();
            assertEquals(RunView.State.RUNNING, view("r").state(), "the run ended before anything failed");
            Thread.sleep(1000);
            startCoordinator(deposed, ids);
            startWorker("w0", ids);
            RunView v = view("r");
            while (v.state() == RunView.State.RUNNING) {
                Thread.sleep(200);
                v = view("r");
            }
            SequentialRun expected = new SequentialRun(s.build(), s.steps());
            assertEquals(RunView.State.COMPLETE, v.state());
            assertEquals(expected.fingerprint(), v.fingerprint());
            for (int reach = 0; reach < s.reaches(); reach += s.gaugeEvery()) {
                assertArrayEquals(expected.series(reach), storage.series(s.storedAs("r"), reach));
            }
            assertTrue(v.parts().stream().anyMatch(p -> p.epoch() > 1), "no partition ever changed hands");
            followersPassRequestsOn(ids);
            coordinators.values().forEach(NodeHost::stop);
            workers.values().forEach(NodeHost::stop);
        }
    }

    private void followersPassRequestsOn(List<String> ids) throws Exception {
        Map<String, HttpApi> apis = new HashMap<>();
        for (String id : ids) {
            Cluster seen = new Cluster() {
                @Override
                public List<String> coordinators() {
                    return ids;
                }

                @Override
                public Optional<NodeHost<Coordinator>> local() {
                    return Optional.of(RealClusterTest.this.coordinators.get(id));
                }

                @Override
                public Optional<URI> http(String name) {
                    return Optional.ofNullable(apis.get(name)).map(a -> URI.create("http://127.0.0.1:" + a.port()));
                }
            };
            apis.put(id, new HttpApi(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), metrics, seen, storage, null, Scenario.WORKER_HEAP));
        }
        String leader = leader();
        int follower = apis.get(ids.stream().filter(id -> !id.equals(leader)).findFirst().orElseThrow()).port();
        // The second form names another server in full. A follower must not go and fetch from there.
        for (String target : List.of("/api/cluster?x=1", "http://127.0.0.1:9/api/cluster")) {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), follower)) {
                s.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                String answer = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(answer.startsWith("HTTP/1.1 200") && answer.contains("\"self\":\"" + leader + "\""), answer);
            }
        }
        apis.values().forEach(HttpApi::close);
    }

    /** Something accepts connections and never answers, as a machine that vanished seems to while its last packets are waited for. */
    @Test
    @Timeout(30)
    void aSilentPeerIsLeftForItsReplacement() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        int port = freePort();
        try (TcpTransport real = new TcpTransport("b", 0, Map.of(), metrics);
                TcpTransport a = new TcpTransport("a", 0, Map.of("b", "localhost:" + port), metrics)) {
            real.listen((from, payload) -> arrived.countDown());
            a.listen((from, payload) -> { });
            Socket first;
            try (ServerSocket silent = new ServerSocket(port)) {
                a.send("b", new byte[] {1});
                first = silent.accept();
            }
            // The name now leads to the replacement. Nothing tells the sender, whose old connection looks fine.
            try (ServerSocket same = new ServerSocket(port)) {
                Thread.ofVirtual().start(() -> {
                    try (Socket in = same.accept(); Socket out = new Socket(InetAddress.getLoopbackAddress(), real.port())) {
                        Thread.ofVirtual().start(() -> copy(out, in));
                        copy(in, out);
                    } catch (IOException e) {
                        // the test is over
                    }
                });
                while (!arrived.await(100, TimeUnit.MILLISECONDS)) {
                    a.send("b", new byte[] {1});
                }
            }
            first.close();
        }
    }

    private static void copy(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException e) {
            // the test is over
        }
    }

    /** Work handed to the helper thread can fail too, and then the node must not go on as if it were still coming. */
    @Test
    @Timeout(10)
    void failedWorkEndsTheNode() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        NodeHost<dev.freshet.runtime.Program> host = new NodeHost<>("n", new LocalNetwork(metrics).connect("n"), failed::countDown);
        host.start(env -> {
            env.offload(() -> {
                throw new OutOfMemoryError("pretended");
            }, x -> { });
            return (from, payload) -> { };
        });
        assertTrue(failed.await(5, TimeUnit.SECONDS));
        assertTrue(host.isStopped());
    }

    @Test
    void aNodeThatCannotStartLeavesNoThreadBehind() throws Exception {
        NodeHost<dev.freshet.runtime.Program> host = new NodeHost<>("broken", new LocalNetwork(metrics).connect("broken"), () -> { });
        assertThrows(IllegalStateException.class, () -> host.start(env -> {
            throw new IllegalStateException("no disk");
        }));
        assertTrue(host.isStopped());
        // An executor calls itself terminated a moment before its last thread has ended.
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals("broken")) {
                t.join(10_000);
                assertFalse(t.isAlive());
            }
        }
    }
}
