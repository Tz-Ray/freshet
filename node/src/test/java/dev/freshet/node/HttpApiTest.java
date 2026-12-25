package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.freshet.engine.Scenario;
import dev.freshet.engine.Worker;
import dev.freshet.hydro.SequentialRun;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class HttpApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static DevCluster cluster;
    private static HttpApi api;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("sun.net.httpserver.maxReqTime", "2");
        Metrics metrics = new Metrics();
        Storage storage = new MemoryStorage();
        cluster = new DevCluster(3, storage, metrics, new Worker.Config(100, 600, 10, 100));
        api = new HttpApi(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), metrics, cluster, storage, null, Scenario.WORKER_HEAP);
        while (call("GET", "/readyz", null).statusCode() != 200) {
            Thread.sleep(50);
        }
    }

    @AfterAll
    static void stop() {
        api.close();
        cluster.close();
    }

    private static HttpResponse<String> call(String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher content = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + api.port() + path)).method(method, content)
                .header("Content-Type", "application/json").build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Sends exactly these characters and returns the first line of the answer, or null if there is none. */
    private static String raw(String request) throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), api.port())) {
            s.setSoTimeout(15_000);
            s.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        }
    }

    /** Retries while a new leader is being elected, as the documentation tells clients to. */
    private static HttpResponse<String> patiently(String method, String path, String body) throws Exception {
        while (true) {
            HttpResponse<String> r = call(method, path, body);
            if (r.statusCode() != 503) {
                return r;
            }
            Thread.sleep(100);
        }
    }

    private static JsonNode get(String path) throws Exception {
        HttpResponse<String> r = patiently("GET", path, null);
        assertEquals(200, r.statusCode(), r.body());
        return JSON.readTree(r.body());
    }

    private static int submit(String body) throws Exception {
        return patiently("POST", "/api/runs", body).statusCode();
    }

    @Test
    @Timeout(60)
    void aRunSurvivesTheChaosButtons() throws Exception {
        String scenario = "{\"id\":\"demo\",\"seed\":3,\"reaches\":400,\"gaugeEvery\":4,\"steps\":3000,\"partitions\":8,\"checkpointEvery\":20,\"storm\":{\"headingDeg\":12}}";
        assertEquals(202, submit(scenario));
        assertEquals(202, submit(scenario));
        assertEquals(409, submit(scenario.replace("\"seed\":3", "\"seed\":4")));
        while (get("/api/runs/demo").get("progress").asDouble() < 0.1) {
            Thread.sleep(50);
        }
        assertEquals(200, call("POST", "/api/chaos/worker-1/kill", null).statusCode());
        assertEquals(200, call("POST", "/api/chaos/" + get("/api/cluster").get("leader").asText() + "/kill", null).statusCode());
        assertEquals("RUNNING", get("/api/runs/demo").get("state").asText(), "the run ended before anything failed");
        long down = 0;
        for (JsonNode node : get("/api/cluster").get("killable")) {
            down += node.get("running").asBoolean() ? 0 : 1;
        }
        assertEquals(2, down);
        JsonNode run;
        do {
            Thread.sleep(200);
            run = get("/api/runs/demo");
        } while (run.get("state").asText().equals("RUNNING"));
        Scenario s = ScenarioJson.read(JSON.readTree(scenario));
        SequentialRun expected = new SequentialRun(s.build(), s.steps());
        assertEquals("COMPLETE", run.get("state").asText());
        assertEquals(ScenarioJson.fingerprint(expected.fingerprint()), run.get("fingerprint").asText());
        assertEquals(1.0, run.get("progress").asDouble());
        assertEquals(s, ScenarioJson.read(run.get("scenario")), "a scenario must survive the round trip through JSON");

        JsonNode flows = get("/api/runs/demo/gauges/8").get("flows");
        assertEquals(3000, flows.size());
        assertEquals(expected.series(8)[2999], flows.get(2999).asDouble());
        JsonNode frames = get("/api/runs/demo/frames?from=0&to=3000&stride=500");
        assertEquals(6, frames.get("steps").size());
        assertEquals(100, frames.get("gauges").size());
        assertEquals(expected.series(8)[1500], frames.get("flows").get(3).get(2).asDouble());
        assertEquals(400, get("/api/runs/demo/network").get("reaches").size());
        JsonNode peaks = get("/api/runs/demo/peaks?limit=3");
        assertEquals(3, peaks.size());
        assertTrue(peaks.get(0).get("peakFlow").asDouble() >= peaks.get(1).get("peakFlow").asDouble());
        assertNotEquals(-1, call("GET", "/metrics", null).body().indexOf("freshet_reach_steps_total"));
    }

    @Test
    @Timeout(30)
    void aRunCanBeCancelled() throws Exception {
        assertEquals(202, submit("{\"id\":\"long\",\"reaches\":5000,\"steps\":100000}"));
        assertEquals(200, patiently("POST", "/api/runs/long/cancel", "").statusCode());
        assertEquals("CANCELLED", get("/api/runs/long").get("state").asText());
        assertEquals(200, patiently("POST", "/api/runs/long/cancel", "").statusCode());
        assertEquals(404, patiently("POST", "/api/runs/unknown/cancel", "").statusCode());
        assertEquals(405, patiently("GET", "/api/runs/long/cancel", null).statusCode());
    }

    @Test
    @Timeout(30)
    void aRunWithoutAnIdGetsOne() throws Exception {
        for (String body : new String[] {"{\"reaches\":20}", "{\"reaches\":20,\"id\":null}"}) {
            HttpResponse<String> r = patiently("POST", "/api/runs", body);
            assertEquals(202, r.statusCode(), r.body());
            assertTrue(JSON.readTree(r.body()).get("id").asText().matches("run-[0-9a-f]{8}"), r.body());
        }
    }

    /** What a page on some other site could make a browser send. */
    @Test
    void otherSitesCannotUseIt() throws Exception {
        String body = "\r\nContent-Length: 2\r\n\r\n{}";
        assertEquals("HTTP/1.1 415 Unsupported Media Type", raw("POST /api/runs HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain" + body));
        assertEquals("HTTP/1.1 415 Unsupported Media Type", raw("POST /api/chaos/worker-0/kill HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"));
        assertEquals("HTTP/1.1 403 Forbidden", raw("GET /api/runs HTTP/1.1\r\nHost: rebound.example\r\n\r\n"));
        assertEquals("HTTP/1.1 200 OK", raw("GET /healthz HTTP/1.1\r\nHost: localhost:1\r\n\r\n"));
    }

    /** They take every thread for a moment. A request that has to queue behind them may be dropped too, and is repeated. */
    @Test
    @Timeout(30)
    void clientsThatStallAreDropped() throws Exception {
        List<Socket> stalled = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Socket s = new Socket(InetAddress.getLoopbackAddress(), api.port());
            s.getOutputStream().write("GET /healthz HTTP/1.1\r\nHost: a\r\n".getBytes(StandardCharsets.US_ASCII));
            stalled.add(s);
        }
        String answer = null;
        while (answer == null) {
            try {
                answer = raw("GET /healthz HTTP/1.1\r\nHost: localhost\r\n\r\n");
            } catch (SocketException e) {
                Thread.sleep(100);
            }
        }
        assertEquals("HTTP/1.1 200 OK", answer);
        for (Socket s : stalled) {
            s.close();
        }
    }

    @Test
    void refusesBadRequests() throws Exception {
        assertEquals(400, submit("{\"storm\":{\"headingDeg\":1e999}}"));
        assertEquals(400, submit("{\"reaches\":20000,\"dtSeconds\":1}"));
        assertEquals(400, submit("{\"reaches\":0}"));
        assertEquals(400, submit("{\"reaches\":\"many\"}"));
        assertEquals(400, submit("{\"rainfall\":5}"));
        assertEquals(400, submit("{\"id\":\"../etc\"}"));
        assertEquals(400, submit("{\"id\":5}"));
        assertEquals(400, submit("{\"id\":true}"));
        assertEquals(400, submit("{\"seed\":9007199254740993}"));
        assertEquals(400, submit("[1"));
        assertEquals(400, submit("{\"steps\":1e99}"));
        assertEquals(413, submit("{\"id\":\"" + "x".repeat(70_000) + "\"}"));
        assertEquals(405, call("DELETE", "/api/runs", null).statusCode());
        assertEquals(404, call("GET", "/api/nothing", null).statusCode());
        assertEquals(404, call("GET", "/..%2fschema.sql", null).statusCode());
        assertEquals(404, call("POST", "/api/chaos/nobody/kill", null).statusCode());
    }
}
