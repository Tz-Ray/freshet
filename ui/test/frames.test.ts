import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { FramesJson } from '../src/api.ts';
import { chooseStride, Frames, type FrameRequest, LEAST_FULL_FLOW } from '../src/frames.ts';
import { randomRiver } from './rivers.ts';

/** Answers like the API: reach `g` flows at `(g + 1) * step`, and null from the step its partition has not saved. */
function serve(request: FrameRequest, gauges: number, saved: number[], per: number): FramesJson {
    const steps: number[] = [];
    for (let s = request.from; s < request.to; s += request.stride) steps.push(s);
    const ids = Array.from({ length: gauges }, (_, g) => g);
    return { steps, gauges: ids, flows: steps.map((s) => ids.map((g) => (s < saved[Math.floor(g / per)]! ? (g + 1) * s : null))) };
}

function loadAll(frames: Frames, gauges: number, saved: number[], per: number, step = 0): number {
    let requests = 0;
    for (let r = frames.next(saved, step); r; r = frames.next(saved, step)) {
        assert.ok(((r.to - r.from) / r.stride) * gauges <= 200_000, 'asks for no more than the API allows');
        frames.store(r, serve(r, gauges, saved, per));
        assert.ok(++requests < 100, 'keeps asking for the same thing');
    }
    return requests;
}

test('loads every step of a small run and thins out a large one', () => {
    assert.equal(chooseStride(100, 50), 1);
    assert.equal(chooseStride(480, 2000), 2);
    assert.equal(chooseStride(480, 10_000), 6);
    assert.equal(chooseStride(1_000_000, 1), Math.ceil(1_000_000 / 240));
    assert.ok(chooseStride(480, 20_000) <= 12);
});

test('asks only for what is saved, first for what is on screen', () => {
    const river = randomRiver(20, 1, 10);
    const frames = new Frames(river, 200);
    assert.equal(frames.next([0, 0], 0), null, 'nothing is saved');
    const request = frames.next([200, 200], 150)!;
    assert.ok(request.from <= 150 && 150 < request.to);
    loadAll(frames, 20, [96, 24], 10);
    assert.equal(frames.next([96, 24], 0), null, 'nothing new');
    const more = frames.next([96, 48], 0)!;
    assert.equal(more.from, 0);
});

test('interpolates between loaded rows and knows what it does not know', () => {
    const river = randomRiver(20, 1, 10);
    const frames = new Frames(river, 960);
    assert.equal(frames.stride, 4);
    loadAll(frames, 20, [960, 480], 10);
    assert.equal(frames.flow(3, 100), 400);
    assert.equal(frames.flow(3, 102), 408);
    assert.ok(Number.isNaN(frames.flow(15, 500)));
});

test('shares are of the own highest flow, with a floor so that a trickle is not a flood', () => {
    const river = randomRiver(20, 1, 10);
    const frames = new Frames(river, 100);
    const saved = [100, 50];
    loadAll(frames, 20, saved, 10);
    const out = new Float32Array(20);
    frames.shares(40, saved, out);
    const full = Math.max(4 * 99, LEAST_FULL_FLOW * river.drainage[3]);
    assert.ok(Math.abs(out[3] - 160 / full) < 1e-6);
    frames.shares(60, saved, out);
    assert.ok(Number.isNaN(out[15]), 'not computed yet');

    const vast = randomRiver(20, 1, 10);
    vast.drainage.fill(1e6);
    const trickle = new Frames(vast, 100);
    loadAll(trickle, 20, saved, 10);
    trickle.shares(99, saved, out);
    assert.ok(out[0] > 0 && out[0] < 0.001, 'the highest so far, and still nearly nothing');
});

test('asks again for values that were promised but missing', () => {
    const river = randomRiver(20, 1, 10);
    const frames = new Frames(river, 100);
    const request = frames.next([48, 48], 0)!;
    frames.store(request, serve(request, 20, [48, 24], 10));
    const again = frames.next([48, 48], 0);
    assert.equal(again?.from, 0);
    frames.store(again!, serve(again!, 20, [48, 48], 10));
    assert.equal(frames.next([48, 48], 0), null);
});
