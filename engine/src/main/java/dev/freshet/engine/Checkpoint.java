package dev.freshet.engine;

import dev.freshet.runtime.WireWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;

/**
 * Everything needed to carry on a partition elsewhere, plus the results produced since the previous checkpoint.
 *
 * @param step steps completed
 * @param state the reaches' state. The same for every attempt
 * @param carryFrom first step of {@code carry}
 * @param carry outlet flows that the partition below had not yet durably used. Depends on timing, so attempts may differ
 * @param gauges hydrograph rows since the previous checkpoint
 * @param summaries one per reach, only in the final checkpoint
 */
public record Checkpoint(
        String run, int partition, int step, byte[] state, int carryFrom, double[] carry, List<Gauge> gauges, List<Summary> summaries) {

    public record Gauge(int reach, int firstStep, double[] flows) {}

    public record Summary(int reach, double peakFlow, int peakStep, double flowSum, long fingerprint) {
        /** Memory for one, with its place in the list. */
        static final int BYTES = 56;
    }

    /** SHA-256 of everything that must be equal between two attempts at the same step. */
    public byte[] digest() {
        WireWriter w = new WireWriter().str(run).i32(partition).i32(step).bytes(state).i32(gauges.size());
        for (Gauge g : gauges) {
            w.i32(g.reach).i32(g.firstStep).doubles(g.flows);
        }
        for (Summary s : summaries) {
            w.i32(s.reach).f64(s.peakFlow).i32(s.peakStep).f64(s.flowSum).i64(s.fingerprint);
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(w.toBytes());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform has SHA-256
        }
    }

    public boolean sameAs(Checkpoint other) {
        return Arrays.equals(digest(), other.digest());
    }
}
