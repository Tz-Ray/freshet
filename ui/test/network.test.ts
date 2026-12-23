import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { ReachJson } from '../src/api.ts';
import { buildRiver, cuts, partitionsUpstreamFirst } from '../src/network.ts';

const reach = (id: number, downstream: number | null, drainageKm2: number, partition = 0, gauge = true): ReachJson => ({
    id, downstream, x: id, y: 0, drainageKm2, partition, gauge,
});

/** 10 is the outlet; 20 and 30 join above it; 40 flows into 30. Ids are neither dense nor sorted. */
const small = [reach(40, 30, 3, 0), reach(10, -1, 9, 2), reach(30, 10, 5, 0), reach(20, 10, 2, 1)];

test('orders reaches from the outlet up, whatever order they arrive in', () => {
    const river = buildRiver(small);
    assert.deepEqual(Array.from(river.order, (i) => river.id[i]), [10, 30, 20, 40]);
    assert.equal(river.id[river.outlet], 10);
    assert.deepEqual(river.up[river.indexOf.get(10)!]!.map((i) => river.id[i]), [30, 20], 'the larger tributary comes first');
});

test('accepts null as well as -1 for "flows nowhere"', () => {
    assert.equal(buildRiver([reach(0, null, 1)]).outlet, 0);
});

test('a reach without a gauge is spoken for by the next gauge downstream', () => {
    const river = buildRiver([reach(0, -1, 4), reach(1, 0, 3, 0, false), reach(2, 1, 2, 0, false), reach(3, 2, 1)]);
    assert.deepEqual([...river.gauge], [0, 0, 0, 3]);
    assert.equal(river.gaugeCount, 2);
});

test('refuses reaches that never reach an outlet', () => {
    assert.throws(() => buildRiver([reach(0, -1, 1), reach(1, 2, 1), reach(2, 1, 1)]), /2 reaches never drain/);
    assert.throws(() => buildRiver([]), /no reaches/);
});

test('lists partitions from headwaters to outlet, and the reaches that cross between them', () => {
    const river = buildRiver([
        reach(0, -1, 9, 2), reach(1, 0, 8, 2), reach(2, 1, 7, 1), reach(3, 2, 6, 1), reach(4, 3, 5, 0), reach(5, 0, 1, 3),
    ]);
    assert.deepEqual(partitionsUpstreamFirst(river), [0, 1, 3, 2]);
    assert.deepEqual(cuts(river).map((i) => river.id[i]).sort(), [2, 4, 5]);
});
