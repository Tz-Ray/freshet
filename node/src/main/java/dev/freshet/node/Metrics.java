package dev.freshet.node;

import dev.freshet.engine.Coordinator;
import dev.freshet.engine.Worker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.function.ToDoubleFunction;

/** Everything a node counts, in Prometheus's format. */
final class Metrics implements Worker.Listener {
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final Counter reachSteps = registry.counter("freshet.reach.steps");
    private final Counter checkpoints = registry.counter("freshet.checkpoints");
    private final Counter checkpointBytes = registry.counter("freshet.checkpoint.bytes");
    private final Counter resumed = registry.counter("freshet.partitions.resumed");
    private final Counter diverged = registry.counter("freshet.partitions.diverged");
    private final Counter sent = registry.counter("freshet.messages", "direction", "out");
    private final Counter received = registry.counter("freshet.messages", "direction", "in");
    private final Counter dropped = registry.counter("freshet.messages.dropped");

    Metrics() {
        new JvmMemoryMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new UptimeMetrics().bindTo(registry);
        // Closeable, but it lives as long as the process does.
        @SuppressWarnings("resource")
        JvmGcMetrics gc = new JvmGcMetrics();
        gc.bindTo(registry);
    }

    String scrape() {
        return registry.scrape();
    }

    /** What a coordinator last said about itself. Written on its thread, read by scrapes. */
    record CoordinatorStats(boolean leading, long term, int liveWorkers, int running, int complete, int diverged) {
        static final CoordinatorStats NONE = new CoordinatorStats(false, 0, 0, 0, 0, 0);
    }

    private volatile CoordinatorStats coordinator = CoordinatorStats.NONE;
    private volatile int held;

    void watchCoordinator() {
        gauge("freshet.raft.leader", m -> m.coordinator.leading ? 1 : 0);
        gauge("freshet.raft.term", m -> m.coordinator.term);
        gauge("freshet.workers.live", m -> m.coordinator.liveWorkers);
        Gauge.builder("freshet.runs", this, m -> m.coordinator.running).tag("state", "running").register(registry);
        Gauge.builder("freshet.runs", this, m -> m.coordinator.complete).tag("state", "complete").register(registry);
        Gauge.builder("freshet.runs", this, m -> m.coordinator.diverged).tag("state", "diverged").register(registry);
    }

    void watchWorker() {
        gauge("freshet.partitions.held", m -> m.held);
    }

    private void gauge(String name, ToDoubleFunction<Metrics> value) {
        Gauge.builder(name, this, value).register(registry);
    }

    void update(Coordinator c) {
        coordinator = new CoordinatorStats(c.isLeader(), c.term(), c.liveWorkers().size(), c.countRuns(dev.freshet.engine.RunView.State.RUNNING),
                c.countRuns(dev.freshet.engine.RunView.State.COMPLETE), c.countRuns(dev.freshet.engine.RunView.State.DIVERGED));
    }

    void update(Worker w) {
        held = w.partitionsHeld();
    }

    void sent() {
        sent.increment();
    }

    void received() {
        received.increment();
    }

    void dropped() {
        dropped.increment();
    }

    @Override
    public void computed(int count) {
        reachSteps.increment(count);
    }

    @Override
    public void saved(int bytes) {
        checkpoints.increment();
        checkpointBytes.increment(bytes);
    }

    @Override
    public void resumed(String run, int partition, int step) {
        resumed.increment();
        System.getLogger("freshet").log(System.Logger.Level.INFO, "resumed {0} partition {1} from step {2}", run, partition, step);
    }

    @Override
    public void diverged(String run, int partition, int step) {
        diverged.increment();
        System.getLogger("freshet").log(System.Logger.Level.ERROR, "DIVERGED: {0} partition {1} by step {2}", run, partition, step);
    }
}
