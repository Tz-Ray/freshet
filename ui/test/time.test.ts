import assert from 'node:assert/strict';
import { test } from 'node:test';
import { advance, formatHours, freshness, hoursAt, hourTicks, stepAt } from '../src/time.ts';

test('steps and hours convert both ways', () => {
    assert.equal(hoursAt(0, 900), 0.25);
    assert.equal(hoursAt(479, 900), 120);
    assert.equal(stepAt(hoursAt(77, 900), 900), 77);
});

test('hours read naturally', () => {
    assert.deepEqual([0.25, 1, 31.5, 119.999].map(formatHours), ['15 min', '1 h', '31 h 30 min', '120 h']);
});

test('the axis marks round hours, however long the run', () => {
    assert.deepEqual(hourTicks(120, 5), [0, 24, 48, 72, 96, 120]);
    assert.deepEqual(hourTicks(2, 4), [0, 0.5, 1, 1.5, 2]);
    assert.ok(hourTicks(24_000_000, 10).length <= 11);
});

test('the playhead stops where the computed flow ends, but is not dragged back', () => {
    assert.equal(advance(10, 1000, 5, 100), 15);
    assert.equal(advance(98, 1000, 5, 100), 100);
    assert.equal(advance(50, 1000, 5, 20), 50);
});

test('short silences pass without comment, long ones do not', () => {
    assert.equal(freshness(null, 0, 1000), 'waiting');
    assert.equal(freshness(null, 0, 5000), 'lost');
    assert.equal(freshness(10_000, 0, 11_500), 'live');
    assert.equal(freshness(10_000, 0, 14_000), 'late');
    assert.equal(freshness(10_000, 0, 30_000), 'lost');
});
