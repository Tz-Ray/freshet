import assert from 'node:assert/strict';
import { test } from 'node:test';
import { thin } from '../src/timeline.ts';

test('a hydrograph with more steps than pixels keeps its peak and its order', () => {
    const flows = Array.from({ length: 10_000 }, (_, i) => (i === 7_003 ? 500 : Math.sin(i / 900) + 1));
    const points = thin(flows, 0, 300);
    assert.ok(points.length <= 1200, `${points.length} points`);
    assert.ok(points.some(([step, flow]) => step === 7_003 && flow === 500));
    assert.equal(points[0]![0], 0);
    assert.ok(points.every(([step], i) => i === 0 || step >= points[i - 1]![0]), 'in order');
});

test('a short one is drawn as it is', () => {
    assert.deepEqual(thin([1, 2, 3], 5, 300), [[5, 1], [6, 2], [7, 3]]);
});
