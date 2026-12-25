package dev.freshet.node;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.freshet.engine.Coordinator;
import dev.freshet.engine.Partitioning;
import dev.freshet.engine.RunView;
import dev.freshet.engine.Scenario;
import dev.freshet.hydro.Reach;
import dev.freshet.hydro.RiverNetwork;
import dev.freshet.hydro.SyntheticBasin;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** The interface described in docs/api.md. */
final class HttpApi implements AutoCloseable {
    private static final Logger LOG = System.getLogger(HttpApi.class.getName());
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final int MAX_BODY = 64 * 1024;
    private static final int MAX_NETWORK = 20_000;
    private static final int MAX_FRAME_VALUES = 200_000;
    private static final int BASIN_SECONDS = 120;
    /** Growing and cutting up a basin works with 300. The other half of the memory is for everything else in the process. */
    private static final int BYTES_PER_REACH = 600;
    private static final String FORWARDED = "X-Freshet-Forwarded";
    private static final Pattern LOCAL = Pattern.compile("(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?");

    /** Ends a request with a status and a message. */
    private static final class Refusal extends RuntimeException {
        final int status;

        Refusal(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record Answer(boolean sure, RunView view) {}

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final Metrics metrics;
    private final Cluster cluster;
    private final Results results;
    private final Path uiDirectory;
    private final long workerHeap;
    /** Basins are expensive to grow and never change, so the last few are kept. */
    private final Map<Scenario, byte[]> networks = new LinkedHashMap<>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Scenario, byte[]> eldest) {
            return size() > 4;
        }
    };

    /** Growing a basin takes a processor and much memory, so it happens one at a time. */
    private final ThreadPoolExecutor basins = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4),
            r -> Thread.ofPlatform().daemon().name("basins").unstarted(r));
    private final boolean localOnly;

    /**
     * @param place where to listen. On a loopback address, only requests that name this machine are answered
     * @param workerHeap bytes of heap a run may need in one worker
     */
    HttpApi(InetSocketAddress place, Metrics metrics, Cluster cluster, Results results, Path uiDirectory, long workerHeap) throws IOException {
        this.metrics = metrics;
        this.cluster = cluster;
        this.results = results;
        this.uiDirectory = uiDirectory;
        this.workerHeap = workerHeap;
        localOnly = place.getAddress().isLoopbackAddress();
        basins.allowCoreThreadTimeOut(true);
        server = Http.serve(place, this::handle);
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        basins.shutdownNow();
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            try {
                route(x);
            } catch (Refusal e) {
                fail(x, e.status, e.getMessage());
            } catch (IllegalArgumentException e) {
                fail(x, 400, e.getMessage());
            } catch (Results.Unavailable e) {
                LOG.log(Level.WARNING, "{0}: {1}", x.getRequestURI().getPath(), e.getCause().getMessage());
                fail(x, 503, e.getMessage() + "; try again");
            } catch (JsonProcessingException e) {
                fail(x, 400, "not valid JSON");
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, x.getRequestMethod() + " " + x.getRequestURI().getPath(), e);
                fail(x, 500, "internal error");
            }
        }
    }

    private void route(HttpExchange x) throws IOException {
        String method = x.getRequestMethod();
        String path = x.getRequestURI().getPath();
        checkOrigin(x, method);
        switch (path) {
            case "/metrics" -> send(x, 200, "text/plain; version=0.0.4; charset=utf-8", metrics.scrape().getBytes(StandardCharsets.UTF_8));
            case "/healthz" -> {
                ask((c, answer) -> answer.complete(true));
                sendJson(x, 200, json.createObjectNode().put("ok", true));
            }
            case "/readyz" -> {
                String leader = ask((c, answer) -> answer.complete(c.leader()));
                if (leader.isEmpty()) {
                    throw new Refusal(503, "no leader known");
                }
                sendJson(x, 200, json.createObjectNode().put("ok", true));
            }
            default -> {
                if (!path.startsWith("/api/")) {
                    file(x, method, path);
                } else {
                    api(x, method, path.substring(5).split("/", -1));
                }
            }
        }
    }

    /**
     * Any page open in a browser on this network can send requests here. It cannot read the answers, and it cannot send
     * JSON without asking first, which nothing here ever allows. So whatever changes something has to say that it is JSON.
     */
    private void checkOrigin(HttpExchange x, String method) {
        if (localOnly && !LOCAL.matcher(Objects.requireNonNullElse(x.getRequestHeaders().getFirst("Host"), "")).matches()) {
            throw new Refusal(403, "this server only answers to localhost"); // a foreign name that was made to point here
        }
        String type = Objects.requireNonNullElse(x.getRequestHeaders().getFirst("Content-Type"), "");
        if (method.equals("POST") && !type.split(";")[0].strip().equalsIgnoreCase("application/json")) {
            throw new Refusal(415, "send Content-Type: application/json");
        }
    }

    private void api(HttpExchange x, String method, String[] p) throws IOException {
        if (p[0].equals("chaos") && p.length == 3 && !cluster.killable().isEmpty()) {
            only("POST", method);
            if (!cluster.chaos(p[1], p[2])) {
                throw new Refusal(404, "no such node or action");
            }
            sendJson(x, 200, json.createObjectNode().put("ok", true));
            return;
        }
        boolean runs = p[0].equals("runs") && p.length <= 4;
        boolean clusterInfo = p[0].equals("cluster") && p.length == 1;
        if (!runs && !clusterInfo) {
            throw new Refusal(404, "no such resource");
        }
        byte[] body = readBody(x);
        if (clusterInfo) {
            only("GET", method);
            boolean led = true;
            try {
                if (forwardToLeader(x, method, body)) {
                    return;
                }
            } catch (Refusal e) {
                led = false; // which is worth knowing
            }
            sendJson(x, 200, clusterInfo(led));
            return;
        }
        if (forwardToLeader(x, method, body)) {
            return;
        }
        if (p.length == 1 && method.equals("POST")) {
            submit(x, body);
        } else if (p.length == 3 && p[2].equals("cancel")) {
            only("POST", method);
            cancel(x, p[1]);
        } else {
            only("GET", method);
            if (p.length == 1) {
                sendJson(x, 200, listRuns());
            } else {
                oneRun(x, p);
            }
        }
    }

    private void oneRun(HttpExchange x, String[] p) throws IOException {
        Answer d = ask((c, answer) -> c.run(p[1], (sure, view) -> answer.complete(new Answer(sure, view))));
        if (!d.sure) {
            throw new Refusal(503, "the leader changed; try again");
        }
        if (d.view == null) {
            throw new Refusal(404, "no such run");
        }
        Scenario s = d.view.scenario();
        Map<String, String> query = query(x);
        if (p.length == 2) {
            ObjectNode n = json.createObjectNode().put("id", p[1]).put("state", d.view.state().name());
            n.set("scenario", ScenarioJson.write(json, s));
            n.put("fingerprint", d.view.state() == RunView.State.COMPLETE ? ScenarioJson.fingerprint(d.view.fingerprint()) : null);
            int[] saved = savedSteps(d.view);
            n.put("progress", progress(s, saved));
            ArrayNode parts = n.putArray("parts");
            for (int i = 0; i < saved.length; i++) {
                RunView.Part part = d.view.parts().get(i);
                parts.addObject().put("worker", part.worker().isEmpty() ? null : part.worker()).put("epoch", part.epoch())
                        .put("savedSteps", saved[i]).put("done", part.done());
            }
            sendJson(x, 200, n);
        } else if (p.length == 3 && p[2].equals("network")) {
            send(x, 200, "application/json", network(s));
        } else if (p.length == 3 && p[2].equals("peaks")) {
            int limit = integer(query, "limit", 20, 1, 1000);
            ArrayNode out = json.createArrayNode();
            for (Results.Peak k : results.peaks(s.storedAs(p[1]), limit)) {
                out.addObject().put("reach", k.reach()).put("peakFlow", k.peakFlow()).put("peakStep", k.peakStep())
                        .put("volume", k.flowSum() * s.dtSeconds()).put("rank", out.size());
            }
            sendJson(x, 200, out);
        } else if (p.length == 3 && p[2].equals("frames")) {
            int from = integer(query, "from", 0, 0, s.steps());
            int to = integer(query, "to", s.steps(), from, s.steps());
            int stride = integer(query, "stride", 1, 1, Scenario.MAX_STEPS);
            sendJson(x, 200, frames(s.storedAs(p[1]), s, from, to, stride));
        } else if (p.length == 4 && p[2].equals("gauges")) {
            int reach = number("reach", p[3], 0, s.reaches() - 1);
            ObjectNode n = json.createObjectNode().put("reach", reach).put("dtSeconds", s.dtSeconds()).put("firstStep", 0);
            ArrayNode flows = n.putArray("flows");
            for (double f : results.series(s.storedAs(p[1]), reach)) {
                flows.add(f);
            }
            sendJson(x, 200, n);
        } else {
            throw new Refusal(404, "no such resource");
        }
    }

    private ObjectNode frames(String run, Scenario s, int from, int to, int stride) {
        long rows = (to - from + (long) stride - 1) / stride;
        long gauges = (s.reaches() + (long) s.gaugeEvery() - 1) / s.gaugeEvery();
        if (rows * gauges > MAX_FRAME_VALUES) {
            throw new Refusal(400, rows * gauges + " values asked for, at most " + MAX_FRAME_VALUES + " allowed; use a larger stride");
        }
        Map<Integer, double[]> saved = results.frames(run, from, to, stride);
        ObjectNode n = json.createObjectNode();
        ArrayNode steps = n.putArray("steps");
        for (int i = 0; i < rows; i++) {
            steps.add(from + i * stride);
        }
        ArrayNode ids = n.putArray("gauges");
        for (int reach = 0; reach < s.reaches(); reach += s.gaugeEvery()) {
            ids.add(reach);
        }
        ArrayNode flows = n.putArray("flows");
        for (int i = 0; i < rows; i++) {
            ArrayNode row = flows.addArray();
            for (int reach = 0; reach < s.reaches(); reach += s.gaugeEvery()) {
                double[] series = saved.get(reach);
                if (series == null || Double.isNaN(series[i])) {
                    row.addNull();
                } else {
                    row.add(series[i]);
                }
            }
        }
        return n;
    }

    private byte[] network(Scenario s) throws IOException {
        if (s.reaches() > MAX_NETWORK) {
            throw new Refusal(400, "this basin has " + s.reaches() + " reaches; maps are limited to " + MAX_NETWORK);
        }
        synchronized (networks) {
            byte[] cached = networks.get(s);
            if (cached != null) {
                return cached;
            }
        }
        RiverNetwork net = SyntheticBasin.generate(s.seed(), s.reaches(), s.gaugeEvery());
        Partitioning parts = new Partitioning(net, s.partitions());
        ObjectNode n = json.createObjectNode();
        ArrayNode reaches = n.putArray("reaches");
        for (int i = 0; i < net.size(); i++) {
            Reach r = net.reach(i);
            reaches.addObject().put("id", i).put("downstream", r.downstream()).put("x", r.x()).put("y", r.y())
                    .put("drainageKm2", net.drainageKm2(i)).put("partition", parts.partitionOf(i)).put("gauge", r.gauge());
        }
        byte[] bytes = json.writeValueAsBytes(n);
        synchronized (networks) {
            networks.put(s, bytes);
        }
        return bytes;
    }

    private void submit(HttpExchange x, byte[] body) throws IOException {
        JsonNode n = body.length == 0 ? json.createObjectNode() : json.readTree(body);
        Scenario s = ScenarioJson.read(n);
        JsonNode given = n.path("id");
        boolean none = given.isMissingNode() || given.isNull();
        String id = none ? "run-" + UUID.randomUUID().toString().substring(0, 8) : given.asText();
        if (!none && !given.isTextual() || !RUN_ID.matcher(id).matches()) {
            throw new Refusal(400, "id must be 1 to 64 letters, digits, dots, dashes or underscores");
        }
        Answer known = ask((c, answer) -> c.run(id, (sure, view) -> answer.complete(new Answer(sure, view))));
        if (known.view != null && known.view.scenario().equals(s)) {
            sendJson(x, 202, json.createObjectNode().put("id", id)); // a repeated request; no need to grow the basin again
            return;
        }
        int partitions = countPartitions(s);
        Coordinator.Submitted result = ask((c, answer) -> c.submit(id, s, partitions, answer::complete));
        switch (result) {
            case ACCEPTED -> sendJson(x, 202, json.createObjectNode().put("id", id));
            case CONFLICT -> throw new Refusal(409, "run " + id + " exists with a different scenario");
            case NOT_LEADER, UNKNOWN -> throw new Refusal(503, "the leader changed; send the same request again");
        }
    }

    private int countPartitions(Scenario s) {
        long most = Runtime.getRuntime().maxMemory() / BYTES_PER_REACH;
        if (s.reaches() > most) {
            throw new Refusal(400, "the coordinator has memory for basins of up to " + most + " reaches");
        }
        try {
            return basins.submit(() -> s.countPartitions(workerHeap)).get(BASIN_SECONDS, TimeUnit.SECONDS);
        } catch (RejectedExecutionException | TimeoutException e) {
            throw new Refusal(503, "busy with other basins; try again later");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refusal(503, "interrupted");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IllegalArgumentException bad ? bad : new IllegalStateException(e.getCause());
        }
    }

    private void cancel(HttpExchange x, String id) throws IOException {
        Coordinator.Cancelled result = ask((c, answer) -> c.cancel(id, answer::complete));
        switch (result) {
            case ACCEPTED -> sendJson(x, 200, json.createObjectNode().put("id", id));
            case NO_SUCH_RUN -> throw new Refusal(404, "no such run");
            case NOT_LEADER, UNKNOWN -> throw new Refusal(503, "the leader changed; send the same request again");
        }
    }

    private ArrayNode listRuns() {
        Optional<List<RunView>> all = ask((c, answer) -> c.runs(views -> answer.complete(Optional.ofNullable(views))));
        ArrayNode out = json.createArrayNode();
        for (RunView v : all.orElseThrow(() -> new Refusal(503, "the leader changed; try again"))) {
            out.addObject().put("id", v.run()).put("state", v.state().name()).put("partitions", v.parts().size())
                    .put("partitionsDone", v.parts().stream().filter(RunView.Part::done).count())
                    .put("progress", progress(v.scenario(), savedSteps(v)))
                    .put("steps", v.scenario().steps()).put("reaches", v.scenario().reaches());
        }
        return out;
    }

    private int[] savedSteps(RunView v) {
        int[] out = new int[v.parts().size()];
        boolean allDone = v.parts().stream().allMatch(RunView.Part::done);
        Map<Integer, Integer> saved = allDone ? Map.of() : results.savedSteps(v.scenario().storedAs(v.run()));
        for (int p = 0; p < out.length; p++) {
            out[p] = v.parts().get(p).done() ? v.scenario().steps() : saved.getOrDefault(p, 0);
        }
        return out;
    }

    private static double progress(Scenario s, int[] saved) {
        return (double) Arrays.stream(saved).asLongStream().sum() / saved.length / s.steps();
    }

    private ObjectNode clusterInfo(boolean led) {
        ObjectNode n = json.createObjectNode().putNull("leader").put("term", 0);
        ArrayNode names = n.putArray("coordinators");
        cluster.coordinators().forEach(names::add);
        ArrayNode workers = n.putArray("workers");
        Map<String, Boolean> killable = cluster.killable();
        if (!killable.isEmpty()) {
            ArrayNode nodes = n.putArray("killable");
            killable.forEach((id, running) -> nodes.addObject().put("id", id).put("running", running));
        }
        if (cluster.local().isEmpty()) {
            return n;
        }
        return ask((c, answer) -> {
            n.put("self", c.id()).put("term", c.term());
            if (led) {
                n.put("leader", c.leader());
                c.liveWorkers().forEach((id, held) -> workers.addObject().put("id", id).put("partitions", held));
            }
            answer.complete(n);
        });
    }

    // --- Talking to the coordinators.

    private <T> T ask(java.util.function.BiConsumer<Coordinator, CompletableFuture<T>> question) {
        NodeHost<Coordinator> host = cluster.local().orElseThrow(() -> new Refusal(503, "no coordinator is running"));
        try {
            return host.ask(question).get(5, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            throw new Refusal(503, "the coordinator did not answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refusal(503, "interrupted");
        }
    }

    /** Passes the request on if another process leads. Returns false if this one should answer. */
    private boolean forwardToLeader(HttpExchange x, String method, byte[] body) throws IOException {
        Leadership k = ask((c, answer) -> answer.complete(new Leadership(c.isLeader(), c.leader())));
        if (k.leading) {
            return false;
        }
        Optional<URI> target = cluster.http(k.leader);
        if (target.isEmpty() || x.getRequestHeaders().containsKey(FORWARDED)) {
            throw new Refusal(503, "no leader at the moment; try again");
        }
        // Built from parts, because a request may name another server in full.
        String query = x.getRequestURI().getRawQuery();
        URI uri = URI.create(target.get() + x.getRequestURI().getRawPath() + (query == null ? "" : "?" + query));
        Duration patience = Duration.ofSeconds(method.equals("POST") ? BASIN_SECONDS + 10 : 40);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(patience).header(FORWARDED, "1").header("Content-Type", "application/json")
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            HttpResponse<byte[]> r = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            send(x, r.statusCode(), r.headers().firstValue("Content-Type").orElse("application/json"), r.body());
        } catch (IOException e) {
            throw new Refusal(503, "the leader cannot be reached; try again");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refusal(503, "interrupted");
        }
        return true;
    }

    private record Leadership(boolean leading, String leader) {}

    // --- HTTP details.

    private static byte[] readBody(HttpExchange x) throws IOException {
        byte[] body = x.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            throw new Refusal(413, "request body too large");
        }
        return body;
    }

    private static void only(String allowed, String method) {
        if (!allowed.equals(method)) {
            throw new Refusal(405, "use " + allowed);
        }
    }

    private static Map<String, String> query(HttpExchange x) {
        Map<String, String> out = new LinkedHashMap<>();
        String q = x.getRequestURI().getQuery();
        for (String pair : q == null ? new String[0] : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return out;
    }

    private static int integer(Map<String, String> query, String name, int otherwise, int min, int max) {
        String v = query.get(name);
        return v == null ? otherwise : number(name, v, min, max);
    }

    private static int number(String name, String text, int min, int max) {
        try {
            int v = Integer.parseInt(text);
            if (v >= min && v <= max) {
                return v;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new Refusal(400, name + " must be a whole number from " + min + " to " + max);
    }

    private void fail(HttpExchange x, int status, String message) throws IOException {
        if (x.getResponseCode() == -1) {
            sendJson(x, status, json.createObjectNode().put("error", message));
        }
    }

    private void sendJson(HttpExchange x, int status, JsonNode body) throws IOException {
        send(x, status, "application/json", json.writeValueAsBytes(body));
    }

    private static void send(HttpExchange x, int status, String type, byte[] body) throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            x.getResponseBody().write(body);
        }
    }

    // --- The browser interface.

    private static final Map<String, String> TYPES = Map.of("html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "svg", "image/svg+xml", "json", "application/json", "png", "image/png",
            "woff2", "font/woff2", "ico", "image/x-icon");

    private void file(HttpExchange x, String method, String path) throws IOException {
        only("GET", method);
        String name = path.equals("/") ? "index.html" : path.substring(1);
        if (name.contains("..") || name.contains("\\") || name.startsWith("/")) {
            throw new Refusal(404, "no such page");
        }
        byte[] content = load(name);
        if (content == null) {
            throw new Refusal(404, path.equals("/") ? "the browser interface was not built; the API is under /api" : "no such page");
        }
        x.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'");
        send(x, 200, TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1), "application/octet-stream"), content);
    }

    private byte[] load(String name) throws IOException {
        if (uiDirectory != null) {
            Path file = uiDirectory.resolve(name).normalize();
            return file.startsWith(uiDirectory) && Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        }
        try (InputStream in = HttpApi.class.getResourceAsStream("/ui/" + name)) {
            return in == null ? null : in.readAllBytes();
        }
    }
}
