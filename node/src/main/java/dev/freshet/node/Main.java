package dev.freshet.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.freshet.engine.Coordinator;
import dev.freshet.engine.Scenario;
import dev.freshet.engine.Worker;
import dev.freshet.hydro.SequentialRun;
import dev.freshet.raft.RaftNode;
import dev.freshet.runtime.FileJournal;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Command line entry point. See docs/api.md. */
public final class Main {
    private static final Logger LOG = System.getLogger("freshet");
    private static final String USAGE = """
            usage: freshet coordinator | worker
                   freshet dev [--workers N] [--port N] [--speed N]
                   freshet reference [scenario.json]
            coordinator and worker read FRESHET_* environment variables; see docs/api.md""";

    /** A mistake in how the program was called. */
    private static final class Usage extends RuntimeException {
        Usage(String message) {
            super(message);
        }
    }

    private record Member(String id, String host, int port, int httpPort) {}

    private Main() {}

    public static void main(String[] args) throws Exception {
        try {
            switch (args.length == 0 ? "" : args[0]) {
                case "coordinator" -> coordinator();
                case "worker" -> worker();
                case "dev" -> dev(args);
                case "reference" -> reference(args);
                default -> throw new Usage(USAGE);
            }
        } catch (Usage | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
        } catch (Throwable e) {
            LOG.log(Level.ERROR, "cannot start", e);
            die(); // threads that are already running would keep a useless process alive
        }
    }

    private static String env(String name, String otherwise) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) {
            return v.strip();
        }
        if (otherwise == null) {
            throw new Usage(name + " is not set");
        }
        return otherwise;
    }

    private static int port(String name, int otherwise) {
        return number(name, env(name, Integer.toString(otherwise)));
    }

    private static int number(String name, String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new Usage(name + " must be a number, not " + text);
        }
    }

    private static Map<String, Member> members() {
        Map<String, Member> out = new LinkedHashMap<>();
        for (String entry : env("FRESHET_COORDINATORS", null).split(",")) {
            String[] nameAndPlace = entry.strip().split("=", 2);
            String[] place = nameAndPlace.length == 2 ? nameAndPlace[1].split(":") : new String[0];
            if (place.length != 3) {
                throw new Usage("FRESHET_COORDINATORS must look like name=host:port:httpPort,..., got " + entry);
            }
            out.put(nameAndPlace[0], new Member(nameAndPlace[0], place[0], number("port", place[1]), number("httpPort", place[2])));
        }
        return out;
    }

    private static Map<String, String> addresses(Map<String, Member> members) {
        Map<String, String> out = new LinkedHashMap<>();
        members.values().forEach(m -> out.put(m.id, m.host + ":" + m.port));
        return out;
    }

    private static Storage storage() throws IOException {
        String file = env("FRESHET_DB_PASSWORD_FILE", "");
        String password = file.isEmpty() ? env("FRESHET_DB_PASSWORD", "") : Files.readString(Path.of(file)).strip();
        return new PostgresStorage(env("FRESHET_DB_URL", null), env("FRESHET_DB_USER", "freshet"), password);
    }

    /** Nothing here can repair a node whose logic failed. Ending the process lets whatever runs it start a clean one. */
    private static void die() {
        Runtime.getRuntime().halt(1);
    }

    private static void coordinator() throws IOException {
        String id = env("FRESHET_ID", null);
        Map<String, Member> members = members();
        if (!members.containsKey(id)) {
            throw new Usage("FRESHET_ID " + id + " is not in FRESHET_COORDINATORS");
        }
        Path data = Path.of(env("FRESHET_DATA_DIR", "./data"));
        String ui = env("FRESHET_UI_DIR", "");
        long workerHeap = (long) number("FRESHET_WORKER_HEAP_MIB", env("FRESHET_WORKER_HEAP_MIB", "" + (Scenario.WORKER_HEAP >> 20))) << 20;
        if (workerHeap <= 0) {
            throw new Usage("FRESHET_WORKER_HEAP_MIB must be positive");
        }
        Metrics metrics = new Metrics();
        metrics.watchCoordinator();
        Storage storage = storage();
        Transport transport = new TcpTransport(id, port("FRESHET_LISTEN_PORT", 7000), addresses(members), metrics);
        NodeHost<Coordinator> host = new NodeHost<>(id, transport, Main::die);
        host.start(env -> {
            Coordinator c = new Coordinator(id, List.copyOf(members.keySet()), env, new FileJournal(data.resolve(id + ".raft")),
                    Coordinator.Config.DEFAULT, leading(id));
            every(env, 1000, () -> metrics.update(c));
            return c;
        });
        Cluster cluster = new Cluster() {
            @Override
            public List<String> coordinators() {
                return List.copyOf(members.keySet());
            }

            @Override
            public Optional<NodeHost<Coordinator>> local() {
                return Optional.of(host);
            }

            @Override
            public Optional<URI> http(String name) {
                return Optional.ofNullable(members.get(name)).map(m -> URI.create("http://" + m.host + ":" + m.httpPort));
            }
        };
        HttpApi api = new HttpApi(new InetSocketAddress(port("FRESHET_HTTP_PORT", 8080)), metrics, cluster, storage,
                ui.isEmpty() ? null : Path.of(ui).toAbsolutePath().normalize(), workerHeap);
        LOG.log(Level.INFO, "{0} serves HTTP on port {1,number,#}", id, api.port());
    }

    private static RaftNode.Listener leading(String id) {
        return (term, leading) -> LOG.log(Level.INFO, "{0} {1} in term {2,number,#}", id, leading ? "leads" : "no longer leads", term);
    }

    private static void every(dev.freshet.runtime.Env env, int millis, Runnable task) {
        env.schedule(millis, () -> {
            task.run();
            every(env, millis, task);
        });
    }

    private static void worker() throws IOException {
        String id = env("FRESHET_ID", null);
        Map<String, Member> members = members();
        int listen = port("FRESHET_LISTEN_PORT", 7000);
        String address = env("FRESHET_ADVERTISE", InetAddress.getLocalHost().getHostName() + ":" + listen);
        TcpTransport.parse(address);
        Metrics metrics = new Metrics();
        metrics.watchWorker();
        Storage storage = storage();
        NodeHost<Worker> host = new NodeHost<>(id, new TcpTransport(id, listen, addresses(members), metrics), Main::die);
        host.start(env -> {
            Worker w = new Worker(id, address, List.copyOf(members.keySet()), env, storage.forNode(env), Worker.Config.DEFAULT, metrics);
            every(env, 1000, () -> metrics.update(w));
            return w;
        });
        int http = port("FRESHET_HTTP_PORT", 8080);
        WorkerHttp.start(http, metrics, host);
        LOG.log(Level.INFO, "{0} works at {1}, metrics on port {2,number,#}", id, address, http);
    }

    private static void dev(String[] args) throws IOException {
        int workers = 4;
        int port = 8080;
        int speed = 4_000;
        for (int i = 1; i < args.length; i += 2) {
            if (i + 1 == args.length) {
                throw new Usage(args[i] + " needs a value");
            }
            int value = number(args[i], args[i + 1]);
            switch (args[i]) {
                case "--workers" -> workers = value;
                case "--port" -> port = value;
                case "--speed" -> speed = value;
                default -> throw new Usage("unknown option " + args[i]);
            }
        }
        if (workers < 1 || workers > 64 || speed < 100) {
            throw new Usage("--workers must be 1 to 64 and --speed at least 100");
        }
        Metrics metrics = new Metrics();
        Storage storage = new MemoryStorage();
        // Real speed would finish before anyone could look. --speed is reach-steps per second and worker, roughly.
        int pause = 50;
        DevCluster cluster = new DevCluster(workers, storage, metrics, new Worker.Config(200, turn(speed, pause), pause, 200));
        HttpApi api = new HttpApi(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), metrics, cluster, storage, null, Scenario.WORKER_HEAP);
        System.out.println("freshet: http://localhost:" + api.port());
    }

    /** Reach-steps between two pauses. */
    static int turn(int speed, int pauseMillis) {
        return Math.clamp((long) speed * pauseMillis / 1000, 1, Integer.MAX_VALUE);
    }

    private static void reference(String[] args) throws IOException {
        ObjectMapper json = new ObjectMapper();
        Scenario s = ScenarioJson.read(args.length > 1 ? json.readTree(Path.of(args[1]).toFile()) : json.createObjectNode());
        System.out.println(ScenarioJson.fingerprint(new SequentialRun(s.build(), s.steps()).fingerprint()));
    }
}
