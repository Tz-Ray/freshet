package dev.freshet.engine;

import dev.freshet.raft.StateMachine;
import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The part of the cluster's state that must outlive any coordinator: runs, who owns what, and what is finished. */
final class ControlState implements StateMachine {
    static final byte DONE = 1;
    static final byte IGNORED = 0;
    static final byte CONFLICT = 2;

    private static final int SUBMIT = 1;
    private static final int ASSIGN = 2;
    private static final int FINISH = 3;
    private static final int DIVERGE = 4;
    private static final int CANCEL = 5;
    private static final int NAME = 6;

    static final class Run {
        final Scenario scenario;
        final String[] owner;
        final long[] epoch;
        final boolean[] done;
        long fingerprint;
        boolean diverged;
        boolean cancelled;
        private int unfinished;

        Run(Scenario scenario, int partitions) {
            this.scenario = scenario;
            owner = new String[partitions];
            Arrays.fill(owner, "");
            epoch = new long[partitions];
            done = new boolean[partitions];
            unfinished = partitions;
        }

        void finish(int partition) {
            done[partition] = true;
            unfinished--;
        }

        RunView.State state() {
            return diverged ? RunView.State.DIVERGED
                    : cancelled ? RunView.State.CANCELLED
                    : unfinished == 0 ? RunView.State.COMPLETE
                    : RunView.State.RUNNING;
        }

        boolean active() {
            return state() == RunView.State.RUNNING;
        }
    }

    final Map<String, Run> runs = new TreeMap<>();
    /**
     * A random number that stands for this log, or 0 until the first leader has chosen one. If all coordinators lose their logs,
     * the next cluster gets another, and the workers that are still there know that what they hold belongs to the old one.
     */
    long cluster;

    static byte[] submit(String run, Scenario scenario, int partitions) {
        WireWriter w = new WireWriter().u8(SUBMIT).str(run).i32(partitions);
        scenario.write(w);
        return w.toBytes();
    }

    /** @param epoch must be one more than the current one, so that of two competing decisions only the first counts */
    static byte[] assign(String run, int partition, long epoch, String worker) {
        return new WireWriter().u8(ASSIGN).str(run).i32(partition).i64(epoch).str(worker).toBytes();
    }

    static byte[] finish(String run, int partition, long fingerprint) {
        return new WireWriter().u8(FINISH).str(run).i32(partition).i64(fingerprint).toBytes();
    }

    static byte[] diverge(String run) {
        return new WireWriter().u8(DIVERGE).str(run).toBytes();
    }

    /** Its name stays taken: checkpoints under it may still arrive, and must never be mistaken for another run's. */
    static byte[] cancel(String run) {
        return new WireWriter().u8(CANCEL).str(run).toBytes();
    }

    /** Of several proposals the first one counts. */
    static byte[] name(long cluster) {
        return new WireWriter().u8(NAME).i64(cluster).toBytes();
    }

    @Override
    public byte[] apply(long index, byte[] command) {
        WireReader r = new WireReader(command);
        int kind = r.u8();
        if (kind == NAME) {
            long proposed = r.i64();
            boolean first = cluster == 0;
            cluster = first ? proposed : cluster;
            return new byte[] {first ? DONE : IGNORED};
        }
        String id = r.str();
        Run run = runs.get(id);
        byte result;
        if (kind == SUBMIT) {
            int partitions = r.i32();
            Scenario scenario = Scenario.read(r);
            if (run == null) {
                runs.put(id, new Run(scenario, partitions));
                result = DONE;
            } else {
                result = run.scenario.equals(scenario) ? IGNORED : CONFLICT;
            }
        } else if (run == null) {
            result = IGNORED;
        } else {
            result = switch (kind) {
                case ASSIGN -> assign(run, r.i32(), r.i64(), r.str());
                case FINISH -> finish(run, r.i32(), r.i64());
                case DIVERGE -> {
                    run.diverged = true;
                    yield DONE;
                }
                case CANCEL -> {
                    run.cancelled |= run.active();
                    yield DONE;
                }
                default -> throw new WireReader.MalformedException("unknown command " + kind);
            };
        }
        return new byte[] {result};
    }

    private static byte assign(Run run, int partition, long epoch, String worker) {
        if (epoch != run.epoch[partition] + 1) {
            return IGNORED;
        }
        run.epoch[partition] = epoch;
        run.owner[partition] = worker;
        return DONE;
    }

    private static byte finish(Run run, int partition, long fingerprint) {
        if (run.done[partition]) {
            return IGNORED;
        }
        run.finish(partition);
        run.fingerprint += fingerprint;
        return DONE;
    }

    @Override
    public byte[] snapshot() {
        WireWriter w = new WireWriter().i32(runs.size());
        runs.forEach((id, run) -> {
            w.str(id);
            run.scenario.write(w);
            w.bool(run.diverged).bool(run.cancelled).i64(run.fingerprint).i32(run.owner.length);
            for (int p = 0; p < run.owner.length; p++) {
                w.str(run.owner[p]).i64(run.epoch[p]).bool(run.done[p]);
            }
        });
        return w.i64(cluster).toBytes();
    }

    @Override
    public void restore(byte[] snapshot) {
        runs.clear();
        WireReader r = new WireReader(snapshot);
        for (int n = r.count(80); n > 0; n--) {
            String id = r.str();
            Scenario scenario = Scenario.read(r);
            boolean diverged = r.bool();
            boolean cancelled = r.bool();
            long fingerprint = r.i64();
            Run run = new Run(scenario, r.count(13));
            run.diverged = diverged;
            run.cancelled = cancelled;
            run.fingerprint = fingerprint;
            for (int p = 0; p < run.owner.length; p++) {
                run.owner[p] = r.str();
                run.epoch[p] = r.i64();
                if (r.bool()) {
                    run.finish(p);
                }
            }
            runs.put(id, run);
        }
        cluster = r.atEnd() ? 0 : r.i64(); // snapshots of earlier versions have none
        r.end();
    }

    RunView view(String id) {
        Run run = runs.get(id);
        if (run == null) {
            return null;
        }
        List<RunView.Part> parts = new ArrayList<>();
        for (int p = 0; p < run.owner.length; p++) {
            parts.add(new RunView.Part(run.owner[p], run.epoch[p], run.done[p]));
        }
        return new RunView(id, run.scenario, run.state(), parts, run.fingerprint);
    }
}
