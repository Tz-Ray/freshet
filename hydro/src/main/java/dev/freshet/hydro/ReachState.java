package dev.freshet.hydro;

import dev.freshet.runtime.WireReader;
import dev.freshet.runtime.WireWriter;

/** What one reach remembers between steps, and the summary of what it has produced so far. */
public final class ReachState {
    /** Serialized size without the two arrays. */
    static final int FIXED_BYTES = 52;

    double excessMm;
    double inflow;
    final double[] pending;
    final double[] section;

    private double peakFlow;
    private int peakStep;
    private double flowSum;
    private long fingerprint = 0x9E3779B97F4A7C15L;

    ReachState(int unitHydrographSteps, int sections) {
        pending = new double[unitHydrographSteps];
        section = new double[sections];
    }

    void record(int first, double[] flows, int at, int count) {
        for (int i = 0; i < count; i++) {
            double flow = flows[at + i];
            if (flow > peakFlow) {
                peakFlow = flow;
                peakStep = first + i;
            }
            flowSum += flow;
            fingerprint = mix(fingerprint ^ Double.doubleToRawLongBits(flow));
        }
    }

    /** The 64-bit finalizer of SplitMix64: a bijection in which every input bit affects every output bit. */
    public static long mix(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public double peakFlow() {
        return peakFlow;
    }

    public int peakStep() {
        return peakStep;
    }

    /** Sum of the outflow over all steps. Times the step length, it is the volume that passed. */
    public double flowSum() {
        return flowSum;
    }

    /** Digest of every outflow so far, bit for bit and in order. Not cryptographic. */
    public long fingerprint() {
        return fingerprint;
    }

    /** This reach's share of a run's fingerprint. Shares are added, so how reaches are grouped does not matter. */
    public long share(int reach) {
        return mix(mix(reach) ^ fingerprint);
    }

    public void write(WireWriter out) {
        out.f64(excessMm).f64(inflow).doubles(pending).doubles(section);
        out.f64(peakFlow).i32(peakStep).f64(flowSum).i64(fingerprint);
    }

    public void read(WireReader in) {
        excessMm = in.f64();
        inflow = in.f64();
        copy(in.doubles(), pending);
        copy(in.doubles(), section);
        peakFlow = in.f64();
        peakStep = in.i32();
        flowSum = in.f64();
        fingerprint = in.i64();
    }

    private static void copy(double[] from, double[] to) {
        if (from.length != to.length) {
            throw new WireReader.MalformedException("state has " + from.length + " values, expected " + to.length);
        }
        System.arraycopy(from, 0, to, 0, to.length);
    }
}
