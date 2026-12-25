import assert from 'node:assert/strict';
import { test } from 'node:test';
import { digest } from '../demo/digest.ts';
import { type Checkpoint, cut, Piece, reachesOf } from '../demo/piece.ts';
import { runoff, simulate } from '../mock/basin.mjs';
import { DEFAULTS } from '../src/scenario.ts';

/** Machines that forget everything at any moment, except for what they have saved. */
for (const [seed, partitions, checkpointEvery] of [[1, 1, 24], [2, 7, 10], [3, 40, 1], [4, 300, 77]] as const)
    test(`${partitions} partitions, saved every ${checkpointEvery} steps, come out the same to the last bit`, async () => {
        const scenario = { ...DEFAULTS, seed, reaches: 300, steps: 200, partitions, checkpointEvery };
        const { steps } = scenario;
        const river = cut(scenario);
        const flows = new Float64Array(scenario.reaches * steps);
        const start = new Map<number, Checkpoint>();
        const pieces = new Map<number, Piece>();
        let random = seed;
        const chance = (one: number): boolean => (random = (random * 48271) % 2147483647) % one === 0;
        const row = (p: number): number => reachesOf(river, p).at(-1)! * steps;
        let killed = 0;
        while ([...Array(river.plan.count).keys()].some((p) => (start.get(p)?.step ?? 0) < steps)) {
            for (let p = 0; p < river.plan.count; p++) {
                if (chance(50)) killed += Number(pieces.delete(p));
                if (!pieces.has(p)) {
                    pieces.set(p, new Piece(scenario, river, p, start.get(p)));
                    for (const u of river.plan.upstream[p]!) pieces.get(p)!.give(u, 0, flows.slice(row(u), row(u) + (start.get(u)?.step ?? 0)));
                }
                const piece = pieces.get(p)!;
                while (!piece.prepare());
                if (!piece.ready) continue;
                piece.advance();
                if (piece.step % checkpointEvery !== 0 && !piece.done) continue;
                const saved = piece.save();
                const width = saved.step - saved.from;
                reachesOf(river, p).forEach((reach, k) => flows.set(saved.flows.subarray(k * width, (k + 1) * width), reach * steps + saved.from));
                start.set(p, saved);
                const below = river.plan.downstream[p]!;
                if (below >= 0) pieces.get(below)?.give(p, saved.from, flows.slice(row(p) + saved.from, row(p) + saved.step));
            }
        }
        assert.ok(killed > 0);
        assert.equal(await digest(flows), await digest(simulate(river.basin, scenario.storm, steps, scenario.dtSeconds)));
    });

test('the rain on one reach is worked out in small stretches, to the same bits', () => {
    const scenario = { ...DEFAULTS, reaches: 1, partitions: 1, steps: 1_000_000 };
    const piece = new Piece(scenario, cut(scenario), 0);
    let calls = 1;
    while (!piece.prepare()) calls++;
    assert.ok(calls > 500, `${scenario.steps} steps took only ${calls} calls, in which the machine says nothing`);

    const { basin } = cut(scenario);
    const [whole, pieces] = [new Float64Array(50_000), new Float64Array(50_000)];
    runoff(basin, 0, scenario.storm, 1, whole)(whole.length);
    const rain = runoff(basin, 0, scenario.storm, 1, pieces);
    while (!rain(777));
    assert.ok(whole.at(-1)! > 0);
    assert.deepEqual(pieces, whole);
});
