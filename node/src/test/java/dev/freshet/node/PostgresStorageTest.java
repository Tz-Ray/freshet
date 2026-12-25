package dev.freshet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.freshet.engine.Checkpoint;
import dev.freshet.engine.Checkpoint.Gauge;
import dev.freshet.engine.Checkpoint.Summary;
import dev.freshet.engine.RunStore.Saved;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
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
import org.junit.jupiter.api.Timeout;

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

    /** A frozen node holds its row locks. The server has to end its session, or its successor waits for as long as it sleeps. */
    @Test
    @Timeout(40)
    void aFrozenOwnerDoesNotBlockItsSuccessor() throws Exception {
        try (Connection frozen = storage.connect()) {
            frozen.setAutoCommit(false);
            try (Statement s = frozen.createStatement()) {
                s.execute("insert into checkpoint (run, partition, step, digest, carry_from) values ('frozen', 0, 3, '', 0)");
            }
            assertEquals(Saved.OK, storage.put(at("frozen", 3, 1, 1, 2, 3)));
            assertThrows(SQLException.class, frozen::commit);
        } catch (SQLException e) {
            // closing a session that the server has ended may complain
        }
        assertArrayEquals(new double[] {1, 2, 3}, storage.series("frozen", 4));
    }

    /** Checks the clever query against the obvious one. */
    @Test
    void framesPickTheRightSteps() throws Exception {
        java.util.Random random = new java.util.Random(3);
        double[] all = random.doubles(500).toArray();
        int first = 0;
        for (int part = 0; first < all.length - 60; part++) {
            int length = 1 + random.nextInt(60);
            double[] flows = java.util.Arrays.copyOfRange(all, first, first + length);
            storage.put(new Checkpoint("frames", 0, first + length, new byte[0], 0, new double[0], List.of(new Gauge(4, first, flows)), List.of()));
            first += length;
        }
        for (int round = 0; round < 300; round++) {
            int from = random.nextInt(480);
            int to = from + 1 + random.nextInt(500 - from);
            int stride = 1 + random.nextInt(random.nextBoolean() ? 5 : 200);
            double[] expected = new double[(to - from + stride - 1) / stride];
            for (int i = 0; i < expected.length; i++) {
                int step = from + i * stride;
                expected[i] = step < first ? all[step] : Double.NaN;
            }
            double[] got = storage.frames("frames", from, to, stride).get(4);
            if (got == null) {
                assertTrue(java.util.Arrays.stream(expected).allMatch(Double::isNaN));
            } else {
                assertArrayEquals(expected, got, from + " to " + to + " by " + stride);
            }
        }
        for (int step = 0; step < 100; step++) {
            assertTrue(storage.frames("frames", step, step, 4).isEmpty(), "nothing lies between step " + step + " and itself");
        }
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
