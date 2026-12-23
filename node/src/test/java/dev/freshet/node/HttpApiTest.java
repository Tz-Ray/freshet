package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.freshet.engine.Scenario;
import dev.freshet.engine.Worker;
import dev.freshet.hydro.SequentialRun;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
        Metrics metrics = new Metrics();
        Storage storage = new MemoryStorage();
        cluster = new DevCluster(3, storage, metrics, new Worker.Config(100, 600, 10, 100));
        api = new HttpApi(0, metrics, cluster, storage, null);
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
        return CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + api.port() + path)).method(method, content).build(),
                HttpResponse.BodyHandlers.ofString());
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
        String scenario = "{\"id\":\"demo\",\"seed\":3,\"reaches\":400,\"gaugeEvery\":4,\"steps\":600,\"partitions\":8,\"checkpointEvery\":20}";
        assertEquals(202, submit(scenario));
        assertEquals(202, submit(scenario));
        assertEquals(409, submit(scenario.replace("\"seed\":3", "\"seed\":4")));
        Thread.sleep(2500);
        assertEquals(200, call("POST", "/api/chaos/worker-1/kill", null).statusCode());
        assertEquals(200, call("POST", "/api/chaos/" + get("/api/cluster").get("leader").asText() + "/kill", null).statusCode());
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
        assertEquals(600, flows.size());
        assertEquals(expected.series(8)[599], flows.get(599).asDouble());
        JsonNode frames = get("/api/runs/demo/frames?from=0&to=600&stride=100");
        assertEquals(6, frames.get("steps").size());
        assertEquals(100, frames.get("gauges").size());
        assertEquals(expected.series(8)[300], frames.get("flows").get(3).get(2).asDouble());
        assertEquals(400, get("/api/runs/demo/network").get("reaches").size());
        JsonNode peaks = get("/api/runs/demo/peaks?limit=3");
        assertEquals(3, peaks.size());
        assertTrue(peaks.get(0).get("peakFlow").asDouble() >= peaks.get(1).get("peakFlow").asDouble());
        assertEquals(1, get("/api/runs").size());
        assertNotEquals(-1, call("GET", "/metrics", null).body().indexOf("freshet_reach_steps_total"));
    }

    @Test
    void refusesBadRequests() throws Exception {
        assertEquals(400, submit("{\"reaches\":0}"));
        assertEquals(400, submit("{\"reaches\":\"many\"}"));
        assertEquals(400, submit("{\"rainfall\":5}"));
        assertEquals(400, submit("{\"id\":\"../etc\"}"));
        assertEquals(400, submit("[1"));
        assertEquals(400, submit("{\"steps\":1e99}"));
        assertEquals(413, submit("{\"id\":\"" + "x".repeat(70_000) + "\"}"));
        assertEquals(405, call("DELETE", "/api/runs", null).statusCode());
        assertEquals(404, call("GET", "/api/nothing", null).statusCode());
        assertEquals(404, call("GET", "/..%2fschema.sql", null).statusCode());
        assertEquals(404, call("POST", "/api/chaos/nobody/kill", null).statusCode());
    }
}
