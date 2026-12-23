package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.engine.Checkpoint;
import dev.freshet.engine.Checkpoint.Gauge;
import dev.freshet.engine.Checkpoint.Summary;
import dev.freshet.engine.RunStore.Saved;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PostgresStorageTest {
    private static EmbeddedPostgres server;
    private static PostgresStorage storage;

    @BeforeAll
    static void start() throws Exception {
        server = EmbeddedPostgres.start();
        storage = new PostgresStorage(server.getJdbcUrl("postgres", "postgres"), "postgres", "postgres");
    }

    @AfterAll
    static void stop() throws Exception {
        storage.close();
        server.close();
    }

    private static Checkpoint at(String run, int step, int state, double... flows) {
        List<Summary> end = step == 6 ? List.of(new Summary(4, 9.5, 2, 20, 77), new Summary(5, 11, 3, 30, 78)) : List.of();
        return new Checkpoint(run, 0, step, new byte[] {(byte) state}, step - 1, new double[] {0.1 + 0.2}, List.of(new Gauge(4, step - 3, flows)), end);
    }

    @Test
    void keepsTheNewestCheckpointAndAllResults() throws Exception {
        assertTrue(storage.find("a", 0).isEmpty());
        assertEquals(Saved.OK, storage.put(at("a", 3, 1, 1, 2, 3)));
        assertEquals(Saved.OK, storage.put(at("a", 6, 2, 4, 5, 6)));
        Checkpoint c = storage.find("a", 0).orElseThrow();
        assertEquals(6, c.step());
        assertArrayEquals(new byte[] {2}, c.state());
        assertArrayEquals(new double[] {0.1 + 0.2}, c.carry());
        assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6}, storage.series("a", 4));
        assertArrayEquals(new double[] {2, 4, 6}, storage.frames("a", 1, 6, 2).get(4));
        assertArrayEquals(new double[] {5, Double.NaN}, storage.frames("a", 4, 12, 4).get(4));
        assertEquals(List.of(5, 4), storage.peaks("a", 10).stream().map(Results.Peak::reach).toList());
        assertEquals(0, storage.series("a", 99).length);
        assertEquals(Map.of(0, 6), storage.savedSteps("a"));
    }

    @Test
    void acceptsRepeatsAndReportsContradictions() throws Exception {
        assertEquals(Saved.OK, storage.put(at("b", 3, 1, 1, 2, 3)));
        assertEquals(Saved.OK, storage.put(at("b", 3, 1, 1, 2, 3)));
        assertEquals(Saved.DIVERGED, storage.put(at("b", 3, 9, 1, 2, 3)));
        assertEquals(Saved.DIVERGED, storage.put(at("b", 3, 1, 1, 2, Math.nextUp(3))));
        assertArrayEquals(new double[] {1, 2, 3}, storage.series("b", 4));
        assertEquals(1, storage.find("b", 0).orElseThrow().state()[0]);
    }

    /** A slow former owner saves an old step after its replacement has moved on. */
    @Test
    void aLateSaveDoesNotTurnBackTime() throws Exception {
        assertEquals(Saved.OK, storage.put(at("c", 6, 2, 4, 5, 6)));
        assertEquals(Saved.OK, storage.put(at("c", 3, 1, 1, 2, 3)));
        assertEquals(6, storage.find("c", 0).orElseThrow().step());
        assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6}, storage.series("c", 4));
    }

    @Test
    void simultaneousSavesOfOneStepAreCompared() throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 50; round++) {
                String run = "race" + round;
                List<Callable<Saved>> attempts = new ArrayList<>();
                for (int k = 0; k < 4; k++) {
                    int state = k == 3 ? 9 : 1;
                    attempts.add(() -> storage.put(at(run, 3, state, 1, 2, 3)));
                }
                int ok = 0;
                for (Future<Saved> f : threads.invokeAll(attempts)) {
                    ok += f.get() == Saved.OK ? 1 : 0;
                }
                assertTrue(ok == 3 || ok == 1, ok + " of 4 were accepted"); // whichever version came first wins alone
                assertArrayEquals(new double[] {1, 2, 3}, storage.series(run, 4));
            }
        }
    }
}
