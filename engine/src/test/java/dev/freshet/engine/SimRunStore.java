package dev.freshet.engine;

import dev.freshet.runtime.Env;
import dev.freshet.simkit.SimWorld;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

/** A shared database that is slow, sometimes fails, and sometimes succeeds without managing to say so. */
class SimRunStore {
    final Map<String, TreeMap<Integer, Checkpoint>> checkpoints = new HashMap<>();
    double failures = 0.1;
    private final SimWorld world;

    SimRunStore(SimWorld world) {
        this.world = world;
    }

    static String key(String run, int partition) {
        return run + "/" + partition;
    }

    Checkpoint alter(Checkpoint c) {
        return c;
    }

    /** The store as one node sees it. */
    RunStore as(Env env) {
        return new RunStore() {
            @Override
            public void latest(String run, int partition, Consumer<Loaded> done) {
                world.at(delay(), () -> {
                    TreeMap<Integer, Checkpoint> all = checkpoints.get(key(run, partition));
                    Loaded answer = chance() ? new Loaded(null)
                            : new Loaded(all == null ? Optional.empty() : Optional.of(all.lastEntry().getValue()));
                    env.schedule(delay(), () -> done.accept(answer));
                });
            }

            @Override
            public void save(Checkpoint c, Consumer<Saved> done) {
                world.at(delay(), () -> {
                    Saved answer = Saved.FAILED;
                    if (!chance()) {
                        Checkpoint kept = checkpoints.computeIfAbsent(key(c.run(), c.partition()), k -> new TreeMap<>())
                                .putIfAbsent(c.step(), alter(c));
                        answer = kept == null || kept.sameAs(c) ? Saved.OK : Saved.DIVERGED;
                    }
                    if (answer == Saved.OK && chance()) {
                        answer = Saved.FAILED; // it worked, but the connection broke before the answer came back
                    }
                    Saved told = answer;
                    env.schedule(delay(), () -> done.accept(told));
                });
            }
        };
    }

    private boolean chance() {
        return world.random().nextDouble() < failures;
    }

    private int delay() {
        return world.random().nextInt(1, 25);
    }
}
