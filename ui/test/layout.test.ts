import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createLayout, crosses, type Layout } from '../src/layout.ts';
import { buildRiver, type River } from '../src/network.ts';
import { generateBasin } from '../mock/basin.mjs';
import { randomRiver } from './rivers.ts';

function crossings({ down }: River, { x, y }: Layout): number {
    let count = 0;
    for (let i = 0; i < down.length; i++) {
        const a = down[i];
        for (let j = i + 1; j < down.length; j++) {
            const b = down[j];
            if (a < 0 || b < 0 || a === b || a === j || b === i) continue;
            if (crosses(x[i], y[i], x[a], y[a], x[j], y[j], x[b], y[b])) count++;
        }
    }
    return count;
}

/** The river the mock and the real server generate for a seed. */
function basin(size: number, seed: number): River {
    const b = generateBasin(seed, size, 1);
    return buildRiver(Array.from({ length: size }, (_, id) => ({
        id, downstream: b.down[id]!, x: b.x[id]!, y: b.y[id]!, drainageKm2: b.drained[id]!, partition: 0, gauge: true,
    })));
}

for (const [size, seed] of [[60, 9], [500, 3], [1000, 7], [1000, 42]] as const) {
    test(`next to nothing crosses in a generated basin of ${size} reaches (seed ${seed})`, () => {
        const river = basin(size, seed);
        const layout = createLayout(river, 1.8);
        const before = crossings(river, layout);
        assert.equal(layout.step(Infinity), true);
        const after = crossings(river, layout);
        assert.ok(Math.max(before, after) <= Math.ceil(size * 0.01), `${before} crossings before, ${after} after`);
    });
}

test('other trees stay readable too, if not as clean', () => {
    for (const [size, seed] of [[60, 1], [400, 2], [900, 3]] as const) {
        const river = randomRiver(size, seed);
        const layout = createLayout(river, 1.8);
        layout.step(Infinity);
        const after = crossings(river, layout);
        assert.ok(after <= size * 0.04, `${after} crossings among ${size} reaches`);
    }
});

test('spreads reaches out: neighbours end up about one reach length apart', () => {
    const river = randomRiver(500, 4);
    const layout = createLayout(river, 1.8);
    layout.step(Infinity);
    const lengths = Array.from(river.down, (d, i) => (d < 0 ? 1 : Math.hypot(layout.x[i] - layout.x[d], layout.y[i] - layout.y[d]))).sort((a, b) => a - b);
    assert.ok(lengths.every(Number.isFinite));
    assert.ok(lengths[250]! > 0.6 && lengths[250]! < 1.6, `median length ${lengths[250]}`);
});

test('is wider than tall when asked to be, with the outlet at the downstream end', () => {
    const river = randomRiver(500, 5);
    const layout = createLayout(river, 2.4);
    layout.step(Infinity);
    const xs = [...layout.x];
    const ys = [...layout.y];
    const wide = Math.max(...xs) - Math.min(...xs);
    const tall = Math.max(...ys) - Math.min(...ys);
    assert.ok(wide > 1.3 * tall, `${wide} by ${tall}`);
    assert.ok(layout.x[river.outlet] > Math.max(...xs) - 0.1 * wide);
});

test('gives the same picture every time', () => {
    const [a, b] = [0, 1].map(() => {
        const l = createLayout(randomRiver(200, 6), 1.5);
        l.step(Infinity);
        return [...l.x, ...l.y];
    });
    assert.deepEqual(a, b);
});

test('copes with a single reach, a straight river and two rivers', () => {
    const tree = (down: number[], order: number[]) => ({ down: Int32Array.from(down), order: Int32Array.from(order) });
    for (const t of [tree([-1], [0]), tree([-1, 0, 1, 2], [0, 1, 2, 3]), tree([-1, -1, 0, 1], [0, 1, 2, 3])]) {
        const layout = createLayout(t, 2);
        layout.step(Infinity);
        assert.ok([...layout.x, ...layout.y].every(Number.isFinite));
    }
});
