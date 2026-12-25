package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.freshet.engine.Scenario;
import dev.freshet.hydro.SequentialRun;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScenarioJsonTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void refusesSeedsThatABrowserWouldRound() throws Exception {
        for (String seed : new String[] {"9007199254740991", "-9007199254740991"}) {
            assertEquals(Long.parseLong(seed), ScenarioJson.read(JSON.readTree("{\"seed\":" + seed + "}")).seed());
        }
        for (String seed : new String[] {"9007199254740993", "-9007199254740993", "9223372036854775807", "-9223372036854775808"}) {
            JsonNode n = JSON.readTree("{\"seed\":" + seed + "}");
            assertThrows(IllegalArgumentException.class, () -> ScenarioJson.read(n), seed);
        }
    }

    /** The page's tests hold its copy of the hydrology against this file, so the file has to be what this program computes. */
    @Test
    void thePageIsComparedWithWhatThisProgramComputes() throws Exception {
        for (Map.Entry<String, JsonNode> e : JSON.readTree(Path.of("../ui/test/outlet.json").toFile()).properties()) {
            double[] outlet = JSON.convertValue(e.getValue(), double[].class);
            Scenario s = ScenarioJson.read(JSON.createObjectNode().put("dtSeconds", Integer.parseInt(e.getKey())).put("steps", outlet.length));
            assertArrayEquals(new SequentialRun(s.build(), s.steps()).series(0), outlet, "steps of " + e.getKey() + " s");
        }
    }
}
