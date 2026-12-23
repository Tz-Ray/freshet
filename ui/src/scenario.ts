import type { RunDetail, RunSummary, Scenario } from './api.ts';

/** The defaults of docs/api.md. */
export const DEFAULTS: Scenario = {
    seed: 7, reaches: 2000, gaugeEvery: 1, steps: 480, dtSeconds: 900, partitions: 12, checkpointEvery: 24,
    storm: { depthMm: 110, centreX: 0, centreY: 0, radiusKm: 40, speedKmh: 20, headingDeg: 45 },
};

/** The largest network the API hands out whole, and so the largest this page can draw. */
export const MOST_REACHES = 20_000;

/** Only what decides the flows. Partitions, checkpoints and gauges change how a run is done, not what comes out. */
export function physics(s: Scenario): string {
    const { depthMm, centreX, centreY, radiusKm, speedKmh, headingDeg } = s.storm;
    return JSON.stringify([
        s.seed, s.reaches, s.steps, s.dtSeconds, depthMm, centreX, centreY, radiusKm, speedKmh, headingDeg,
    ]);
}

/** Splits other finished runs of the same scenario by whether they agree with this one. */
export function compareRuns(run: RunDetail, others: Iterable<RunDetail>): { same: RunDetail[]; different: RunDetail[] } {
    const same: RunDetail[] = [];
    const different: RunDetail[] = [];
    if (run.state === 'COMPLETE' && run.fingerprint) {
        for (const o of others) {
            if (o.id === run.id || o.state !== 'COMPLETE' || !o.fingerprint || physics(o.scenario) !== physics(run.scenario)) continue;
            (o.fingerprint === run.fingerprint ? same : different).push(o);
        }
    }
    return { same, different };
}

/** The first of run-1, run-2, ... that is not taken. */
export function freeName(runs: readonly RunSummary[]): string {
    const taken = new Set(runs.map((r) => r.id));
    let n = runs.length + 1;
    while (taken.has(`run-${n}`)) n++;
    return `run-${n}`;
}

export function groupDigits(fingerprint: string): string {
    return fingerprint.replace(/(.{4})(?=.)/g, '$1 ');
}
