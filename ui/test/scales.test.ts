import assert from 'node:assert/strict';
import { test } from 'node:test';
import { binOf, formatNumber, lineWidth, parseHex, ramp, Slots, ticks, toOklab } from '../src/scales.ts';

test('line width grows with the square root of the area drained', () => {
    assert.equal(lineWidth(100, 100, 1, 9), 9);
    assert.equal(lineWidth(25, 100, 1, 9), 5);
    assert.equal(lineWidth(0, 100, 1, 9), 1);
});

test('bins cover 0 to 1 and forgive what lies outside', () => {
    assert.deepEqual([-1, 0, 0.49, 0.5, 1, 2].map((v) => binOf(v, 4)), [0, 0, 1, 2, 3, 3]);
});

test('ticks are round and reach the top', () => {
    assert.deepEqual(ticks(5231, 3), [0, 2000, 4000, 6000]);
    assert.deepEqual(ticks(0.03, 3), [0, 0.01, 0.02, 0.03]);
    assert.deepEqual(ticks(0, 3), [0, 1]);
});

test('numbers get three significant digits', () => {
    assert.deepEqual([0, 0.004, 0.0512, 3.14159, 42.42, 5230.7].map(formatNumber), ['0', '<0.01', '0.0512', '3.14', '42.4', '5,231']);
});

test('the ramp keeps its ends and never gets lighter on the way to dark', () => {
    const colours = ramp(['#a0c4d4', '#69a8c8', '#267fb4', '#00528d', '#072b54'], 24);
    assert.equal(colours[0], '#a0c4d4');
    assert.equal(colours[23], '#072b54');
    const light = colours.map((c) => toOklab(c)[0]);
    assert.ok(light.every((l, i) => i === 0 || l < light[i - 1]!));
    assert.throws(() => parseHex('red'));
});

test('a worker keeps its colour when it dies and when others join', () => {
    const slots = new Slots(3);
    slots.learn(['w10', 'w2', 'w1']);
    assert.deepEqual(['w1', 'w2', 'w10'].map((w) => slots.of(w)), [0, 1, 2]);
    slots.learn(['w0', 'w1']);
    assert.equal(slots.of('w1'), 0);
    assert.equal(slots.of('w0'), -1, 'more workers than colours');
    assert.equal(slots.of('nobody'), -1);
});
