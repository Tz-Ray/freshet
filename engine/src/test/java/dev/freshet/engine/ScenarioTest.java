package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.hydro.Storm;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ScenarioTest {
    private static final Storm STORM = new Storm(110, 0, 0, 40, 20, 45);

    /** Or a run could continue from the checkpoints of another one that once had its name. */
    @Test
    void otherScenariosAreStoredApart() {
        Scenario one = new Scenario(1, 100, 10, 50, 900, STORM, 4, 10);
        assertEquals(one.storedAs("run"), new Scenario(1, 100, 10, 50, 900, new Storm(110, 0, 0, 40, 20, 45), 4, 10).storedAs("run"));
        assertNotEquals(one.storedAs("run"), one.storedAs("other"));
        assertNotEquals(one.storedAs("run"), new Scenario(2, 100, 10, 50, 900, STORM, 4, 10).storedAs("run"));
        assertNotEquals(one.storedAs("run"), new Scenario(1, 100, 10, 50, 900, new Storm(110, 0, 0, 40, 20, 46), 4, 10).storedAs("run"));
        assertNotEquals(one.storedAs("run"), new Scenario(1, 100, 10, 50, 900, STORM, 5, 10).storedAs("run"));
    }

    @Test
    void refusesWhatNoWorkerCouldHold() {
        assertThrows(IllegalArgumentException.class, () -> new Scenario(1, 200_000, 10, 1000, 1, STORM, 4, 10).countPartitions());
        assertThrows(IllegalArgumentException.class, () -> new Scenario(7, 100_000, 1000, 100, 10, STORM, 12, 24).countPartitions());
        Scenario large = new Scenario(7, 20_000, 1000, 100, 10, STORM, 12, 24);
        assertThrows(IllegalArgumentException.class, large::countPartitions);
        assertTrue(large.countPartitions(2 * Scenario.WORKER_HEAP) > 1, "larger workers can take larger runs");
        // Little state, but thousands of checkpoints that each take along the flow of 8192 steps.
        assertThrows(IllegalArgumentException.class, SoleWorker.scenario("8896", "1000", "100000", "900", "4448", "2048")::countPartitions);
        // Little of anything, but half a million reaches, each with a summary in the last checkpoint.
        assertThrows(IllegalArgumentException.class, SoleWorker.scenario("505000", "1000", "10", "86400", "1000", "24")::countPartitions);
    }

    /**
     * The estimate behind that limit, held against a real process that has as much memory as the shipped image gives a worker, and
     * the collector that a JVM picks in so small a container.
     */
    @Test
    void whatIsAcceptedFitsIntoOneWorker() throws Exception {
        for (String size : List.of("180000 1 480 900 12 24", "8500 1000 480 10 1 24", "1450 1 100000 900 12 10000", "500 1000 400000 900 136 20000",
                "5700 1000 100000 900 2850 2048", "470000 1000 10 86400 1000 24")) {
            String[] args = size.split(" ");
            Scenario s = SoleWorker.scenario(args);
            s.countPartitions();
            assertThrows(IllegalArgumentException.class, () -> s.countPartitions(Scenario.WORKER_HEAP / 10 * 9), size + " is not near the limit, so this shows little");
            List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx" + (Scenario.WORKER_HEAP >> 20) + "m", "-XX:+UseSerialGC", "-cp", System.getProperty("java.class.path"), SoleWorker.class.getName()));
            command.addAll(List.of(args));
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), size + ": " + output);
        }
    }
}
