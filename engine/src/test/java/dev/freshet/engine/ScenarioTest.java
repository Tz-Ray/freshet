package dev.freshet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.freshet.hydro.Storm;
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
    }
}
