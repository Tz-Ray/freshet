package dev.freshet.engine;

import dev.freshet.hydro.Hydrology;
import dev.freshet.hydro.Storm;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Holds everything that the last living worker of a run would have to hold, all at the same time. {@link ScenarioTest} starts it
 * in a process of its own, with as much memory as the shipped image gives a worker.
 */
final class SoleWorker {
    private SoleWorker() {}

    static Scenario scenario(String... args) {
        int[] n = Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        return new Scenario(7, n[0], n[1], n[2], n[3], new Storm(110, 0, 0, 40, 20, 45), n[4], n[5]);
    }

    /** @param args reaches, gaugeEvery, steps, dtSeconds, partitions and checkpointEvery */
    public static void main(String[] args) {
        Scenario s = scenario(args);
        Hydrology h = s.build();
        Partitioning parts = new Partitioning(h.network(), s.partitions());
        PartitionTask[] tasks = new PartitionTask[parts.count()];
        Checkpoint[] waiting = new Checkpoint[parts.count()];
        Arrays.setAll(tasks, p -> new PartitionTask("r", p, s, h, parts));
        for (int p = 0; p < tasks.length; p++) { // upstream first, each as far ahead as it may get
            for (int above : parts.upstream(p)) {
                tasks[p].offer(above, 0, tasks[above].outlet(0, tasks[above].outletTo()));
            }
            while (tasks[p].step() < 4 * s.checkpointEvery() && tasks[p].advance(1_000_000) > 0) {
                if (tasks[p].atCheckpoint()) {
                    waiting[p] = tasks[p].checkpoint().get();
                }
            }
        }
        for (int i = 0; i < 4; i++) {
            System.gc(); // the serial collector leaves small gaps alone, except every fourth time
        }
        long live = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        List<Checkpoint> largest = new ArrayList<>(List.of(waiting));
        largest.sort((a, b) -> Integer.compare(b.state().length, a.state().length));
        int digests = largest.subList(0, Math.min(Scenario.SAVED_AT_ONCE, largest.size())).parallelStream().mapToInt(c -> c.digest().length).sum();
        System.out.println("held " + tasks.length + " partitions and " + waiting.length + " checkpoints, " + digests + ", in " + (live >> 20) + " MiB");
        if (live > Scenario.WORKER_HEAP / 3 * 2) {
            System.exit(1); // it got through, but only because the JVM keeps some of it where new objects should go
        }
    }
}
