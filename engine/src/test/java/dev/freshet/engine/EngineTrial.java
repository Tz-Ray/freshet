package dev.freshet.engine;

import dev.freshet.hydro.Hydrology;
import dev.freshet.hydro.SequentialRun;
import dev.freshet.hydro.Storm;
import dev.freshet.raft.RaftNode;
import dev.freshet.runtime.Env;
import dev.freshet.simkit.Chaos;
import dev.freshet.simkit.SimJournal;
import dev.freshet.simkit.SimWorld;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** A whole cluster simulating rivers while its machines fail, judged against the same rivers computed in one loop. */
final class EngineTrial {
    private static final int CHAOS_MILLIS = 20_000;
    /** Names of all lengths, since a message with a short one must get through as well. */
    private static final List<String> RUNS = List.of("a", "b1", "run-2");
    /** A run that somebody gives up on along the way. */
    private static final String UNWANTED = "x";

    final SimWorld world;
    int resumed;
    int restarted;
    long lateness;

    private final List<String> coordinatorIds = List.of("c0", "c1", "c2");
    private final Map<String, Coordinator> coordinators = new HashMap<>();
    private final SimRunStore store;
    private final Map<String, Scenario> scenarios = new HashMap<>();
    private final Map<String, RunView> finished = new HashMap<>();

    EngineTrial(long seed, Function<SimWorld, SimRunStore> makeStore) {
        world = new SimWorld(seed);
        store = makeStore.apply(world);
        List<String> all = new ArrayList<>(coordinatorIds);
        for (String id : coordinatorIds) {
            world.add(id, env -> {
                Coordinator c = new Coordinator(id, coordinatorIds, env, world.journal(id, SimJournal::new),
                        Coordinator.Config.DEFAULT, RaftNode.Listener.NONE);
                coordinators.put(id, c);
                return c;
            });
        }
        world.offloadMillis(pick(5, 100, 2000));
        int turn = pick(60, 500, 3000);
        int workers = world.random().nextInt(2, 6);
        for (int w = 0; w < workers; w++) {
            String id = "w" + w;
            all.add(id);
            world.add(id, env -> new Worker(id, id, coordinatorIds, env, store.as(env), new Worker.Config(200, turn, 0, 200), watch(id)));
        }
        new Chaos(world, all, CHAOS_MILLIS);
        for (int r = 0; r < RUNS.size(); r++) {
            submit(RUNS.get(r), scenario(), 200 + r * 4000);
        }
        submit(UNWANTED, scenario(), 3000);
        cancel(3000 + world.random().nextInt(8000));
        world.runUntil(CHAOS_MILLIS);
        while (finished.size() < scenarios.size() && world.time() < CHAOS_MILLIS + 120_000) {
            scenarios.keySet().forEach(this::poll);
            world.runUntil(world.time() + 500);
        }
        lateness = world.time() - CHAOS_MILLIS;
        require(finished.size() == scenarios.size(), "only " + finished.keySet() + " finished two minutes after the last fault");
        scenarios.forEach(this::judge);
    }

    private int pick(int... choices) {
        return choices[world.random().nextInt(choices.length)];
    }

    private Scenario scenario() {
        return new Scenario(world.random().nextLong(), world.random().nextInt(5, 90), 7, world.random().nextInt(150, 400), 900,
                new Storm(90, 0, 0, 30, 25, 40), world.random().nextInt(1, 12), world.random().nextInt(3, 30));
    }

    private Worker.Listener watch(String worker) {
        return new Worker.Listener() {
            /** Computing takes time, during which the worker hears and says nothing. */
            @Override
            public void computed(int reachSteps) {
                world.busy(worker, Math.max(1, reachSteps / 5));
            }

            @Override
            public void resumed(String run, int partition, int step) {
                resumed++;
            }

            @Override
            public void diverged(String run, int partition, int step) {
                throw new AssertionError(run + " partition " + partition + " diverged by step " + step);
            }
        };
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    /** Keeps asking until some leader confirms, as a real client would. */
    private void submit(String run, Scenario s, long delay) {
        scenarios.put(run, s);
        world.at(delay, () -> {
            boolean[] accepted = {false};
            world.at(700, () -> { // first, because the coordinator may die while it is being asked
                if (!accepted[0]) {
                    submit(run, s, 0);
                }
            });
            coordinators.forEach((id, c) -> {
                if (world.isUp(id) && c.isLeader()) {
                    c.submit(run, s, s.countPartitions(), r -> accepted[0] |= r == Coordinator.Submitted.ACCEPTED);
                }
            });
        });
    }

    private void cancel(long delay) {
        world.at(delay, () -> {
            boolean[] accepted = {false};
            world.at(700, () -> {
                if (!accepted[0]) {
                    cancel(0);
                }
            });
            coordinators.forEach((id, c) -> {
                if (world.isUp(id) && c.isLeader()) {
                    c.cancel(UNWANTED, r -> accepted[0] |= r == Coordinator.Cancelled.ACCEPTED);
                }
            });
        });
    }

    private void poll(String run) {
        coordinators.forEach((id, c) -> {
            if (world.isUp(id) && c.isLeader()) {
                c.run(run, (known, view) -> {
                    if (known && view != null && view.state() != RunView.State.RUNNING) {
                        finished.put(run, view);
                    }
                });
            }
        });
    }

    private void judge(String run, Scenario s) {
        RunView view = finished.get(run);
        if (run.equals(UNWANTED) && view.state() == RunView.State.CANCELLED) {
            return;
        }
        require(view.state() == RunView.State.COMPLETE, run + " ended as " + view.state());
        view.parts().forEach(p -> restarted += (int) p.epoch() - 1);
        Hydrology h = s.build();
        SequentialRun expected = new SequentialRun(h, s.steps());
        require(view.fingerprint() == expected.fingerprint(), run + " has a different fingerprint than the sequential run");
        // The fingerprint covers what was computed. This covers what was stored: every row once, none missing, same bits.
        Map<Integer, double[]> series = new HashMap<>();
        int summaries = 0;
        for (int p = 0; p < view.parts().size(); p++) {
            for (Checkpoint c : store.checkpoints.get(SimRunStore.key(s.storedAs(run), p)).values()) {
                for (Checkpoint.Gauge g : c.gauges()) {
                    double[] row = series.computeIfAbsent(g.reach(), k -> {
                        double[] empty = new double[s.steps()];
                        java.util.Arrays.fill(empty, Double.NaN);
                        return empty;
                    });
                    for (int i = 0; i < g.flows().length; i++) {
                        require(Double.isNaN(row[g.firstStep() + i]), "a hydrograph row was stored twice");
                        row[g.firstStep() + i] = g.flows()[i];
                    }
                }
                for (Checkpoint.Summary sum : c.summaries()) {
                    summaries++;
                    require(sum.fingerprint() == expected.state(sum.reach()).fingerprint(), "summary of reach " + sum.reach());
                }
            }
        }
        require(summaries == s.reaches(), summaries + " summaries for " + s.reaches() + " reaches");
        series.forEach((reach, row) -> require(java.util.Arrays.equals(row, expected.series(reach)), "hydrograph of reach " + reach));
        require(series.size() == (s.reaches() + 6) / 7, "hydrographs for " + series.size() + " gauges");
    }
}
