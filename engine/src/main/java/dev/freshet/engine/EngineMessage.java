package dev.freshet.engine;

import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;
import java.util.ArrayList;
import java.util.List;

/** What coordinators and workers say to each other. */
sealed interface EngineMessage {
    /** First byte of every engine message. Raft's messages on the same connection start with {@link #RAFT}. */
    int ENGINE = 1;
    int RAFT = 0;

    record Holding(String run, int partition, long epoch, boolean finished, boolean diverged, long fingerprint) {}

    /**
     * Worker to every coordinator: I am alive, here is where I can be reached and what I hold.
     *
     * @param cluster id of the cluster whose plan this worker follows, or 0. Another cluster's runs mean nothing to the leader,
     *     even if they have the same names
     * @param planTerm term of the latest plan that reached the worker, or -1
     * @param planSentAt that plan's {@code sentAt}. It tells the leader that the way there works too, not only the way back
     */
    record Heartbeat(long cluster, String address, long planTerm, long planSentAt, List<Holding> holdings) implements EngineMessage {}

    record Slot(String worker, long epoch) {}

    record RunPlan(String run, Scenario scenario, List<Slot> slots) {}

    record Address(String worker, String address) {}

    /**
     * Leader to worker: every unfinished run and who computes what. Within one cluster, ordered by (term, version).
     *
     * @param cluster see {@link ControlState#cluster}
     * @param sentAt on the leader's clock
     */
    record Plan(long cluster, long term, long version, long sentAt, List<RunPlan> runs, List<Address> addresses) implements EngineMessage {}

    /**
     * Upstream to downstream: the flow leaving a partition at consecutive steps.
     *
     * @param kept first step the sender still has. A receiver that needs an earlier one has been overtaken
     */
    record Flow(long cluster, String run, int partition, int kept, int firstStep, double[] flows) implements EngineMessage {}

    /**
     * Downstream to upstream, about the upstream partition.
     *
     * @param next first step whose value is missing
     * @param saved steps the downstream partition has durably finished; earlier values can be forgotten
     * @param resend whether to send from {@code next} again, rather than only take note of {@code saved}
     */
    record Need(long cluster, String run, int partition, int next, int saved, boolean resend) implements EngineMessage {}

    /*
     * The kinds 1 to 4 were these messages without the cluster's id. A node of that version refuses the new ones, and this one the
     * old ones, instead of reading them wrongly.
     */

    default byte[] encode() {
        WireWriter w = new WireWriter().u8(ENGINE);
        switch (this) {
            case Heartbeat m -> {
                w.u8(5).i64(m.cluster).str(m.address).i64(m.planTerm).i64(m.planSentAt).i32(m.holdings.size());
                for (Holding h : m.holdings) {
                    w.str(h.run).i32(h.partition).i64(h.epoch).bool(h.finished).bool(h.diverged).i64(h.fingerprint);
                }
            }
            case Plan m -> {
                w.u8(6).i64(m.cluster).i64(m.term).i64(m.version).i64(m.sentAt).i32(m.runs.size());
                for (RunPlan p : m.runs) {
                    w.str(p.run);
                    p.scenario.write(w);
                    w.i32(p.slots.size());
                    for (Slot s : p.slots) {
                        w.str(s.worker).i64(s.epoch);
                    }
                }
                w.i32(m.addresses.size());
                for (Address a : m.addresses) {
                    w.str(a.worker).str(a.address);
                }
            }
            case Flow m -> w.u8(7).i64(m.cluster).str(m.run).i32(m.partition).i32(m.kept).i32(m.firstStep).doubles(m.flows);
            case Need m -> w.u8(8).i64(m.cluster).str(m.run).i32(m.partition).i32(m.next).i32(m.saved).bool(m.resend);
        }
        return w.toBytes();
    }

    static EngineMessage decode(byte[] data) {
        WireReader r = new WireReader(data);
        r.u8();
        EngineMessage m = switch (r.u8()) {
            case 5 -> {
                long cluster = r.i64();
                String address = r.str();
                long planTerm = r.i64();
                long planSentAt = r.i64();
                List<Holding> holdings = new ArrayList<>();
                for (int n = r.count(26); n > 0; n--) {
                    holdings.add(new Holding(r.str(), r.i32(), r.i64(), r.bool(), r.bool(), r.i64()));
                }
                yield new Heartbeat(cluster, address, planTerm, planSentAt, holdings);
            }
            case 6 -> {
                long cluster = r.i64();
                long term = r.i64();
                long version = r.i64();
                long sentAt = r.i64();
                List<RunPlan> runs = new ArrayList<>();
                for (int n = r.count(80); n > 0; n--) {
                    String run = r.str();
                    Scenario scenario = Scenario.read(r);
                    List<Slot> slots = new ArrayList<>();
                    for (int k = r.count(12); k > 0; k--) {
                        slots.add(new Slot(r.str(), r.i64()));
                    }
                    runs.add(new RunPlan(run, scenario, slots));
                }
                List<Address> addresses = new ArrayList<>();
                for (int n = r.count(8); n > 0; n--) {
                    addresses.add(new Address(r.str(), r.str()));
                }
                yield new Plan(cluster, term, version, sentAt, runs, addresses);
            }
            case 7 -> new Flow(r.i64(), r.str(), r.i32(), r.i32(), r.i32(), r.doubles());
            case 8 -> new Need(r.i64(), r.str(), r.i32(), r.i32(), r.i32(), r.bool());
            default -> throw new WireReader.MalformedException("unknown engine message");
        };
        r.end();
        return m;
    }
}
