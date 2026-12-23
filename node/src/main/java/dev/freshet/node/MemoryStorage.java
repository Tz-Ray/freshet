package dev.freshet.node;

import dev.freshet.engine.Checkpoint;
import dev.freshet.engine.RunStore;
import dev.freshet.runtime.Env;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Keeps everything in memory, for {@code freshet dev}. It outlives the nodes that use it, but not the process. */
final class MemoryStorage implements Storage {
    private record PartKey(String run, int partition) {}

    private record GaugeKey(String run, int reach) {}

    private final Map<PartKey, Checkpoint> latest = new HashMap<>();
    private final Map<PartKey, Map<Integer, byte[]>> digests = new HashMap<>();
    private final Map<GaugeKey, double[]> flows = new HashMap<>();
    private final Map<String, List<Peak>> peaks = new HashMap<>();

    @Override
    public RunStore forNode(Env env) {
        return new RunStore() {
            @Override
            public void latest(String run, int partition, Consumer<Loaded> done) {
                Loaded found = new Loaded(find(run, partition));
                env.schedule(1, () -> done.accept(found));
            }

            @Override
            public void save(Checkpoint c, Consumer<Saved> done) {
                Saved result = put(c);
                env.schedule(1, () -> done.accept(result));
            }
        };
    }

    private synchronized Optional<Checkpoint> find(String run, int partition) {
        return Optional.ofNullable(latest.get(new PartKey(run, partition)));
    }

    private synchronized RunStore.Saved put(Checkpoint c) {
        PartKey key = new PartKey(c.run(), c.partition());
        byte[] digest = c.digest();
        byte[] kept = digests.computeIfAbsent(key, k -> new HashMap<>()).putIfAbsent(c.step(), digest);
        if (kept != null) {
            return Arrays.equals(kept, digest) ? RunStore.Saved.OK : RunStore.Saved.DIVERGED;
        }
        latest.merge(key, c, (a, b) -> a.step() >= b.step() ? a : b);
        for (Checkpoint.Gauge g : c.gauges()) {
            GaugeKey gauge = new GaugeKey(c.run(), g.reach());
            double[] old = flows.getOrDefault(gauge, new double[0]);
            double[] all = Arrays.copyOf(old, Math.max(old.length, g.firstStep() + g.flows().length));
            System.arraycopy(g.flows(), 0, all, g.firstStep(), g.flows().length);
            flows.put(gauge, all);
        }
        for (Checkpoint.Summary s : c.summaries()) {
            peaks.computeIfAbsent(c.run(), k -> new ArrayList<>()).add(new Peak(s.reach(), s.peakFlow(), s.peakStep(), s.flowSum()));
        }
        return RunStore.Saved.OK;
    }

    @Override
    public synchronized Map<Integer, Integer> savedSteps(String run) {
        Map<Integer, Integer> out = new HashMap<>();
        latest.forEach((key, c) -> {
            if (key.run.equals(run)) {
                out.put(key.partition, c.step());
            }
        });
        return out;
    }

    @Override
    public synchronized double[] series(String run, int reach) {
        return flows.getOrDefault(new GaugeKey(run, reach), new double[0]).clone();
    }

    @Override
    public synchronized Map<Integer, double[]> frames(String run, int from, int to, int stride) {
        Map<Integer, double[]> out = new TreeMap<>();
        int count = (to - from + stride - 1) / stride;
        flows.forEach((key, all) -> {
            if (key.run.equals(run)) {
                double[] row = new double[count];
                for (int i = 0; i < count; i++) {
                    int step = from + i * stride;
                    row[i] = step < all.length ? all[step] : Double.NaN;
                }
                out.put(key.reach, row);
            }
        });
        return out;
    }

    @Override
    public synchronized List<Peak> peaks(String run, int limit) {
        return peaks.getOrDefault(run, List.of()).stream()
                .sorted(Comparator.comparingDouble(Peak::peakFlow).reversed().thenComparingInt(Peak::reach)).limit(limit).toList();
    }
}
