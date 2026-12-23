import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Part, RunDetail, RunState } from '../src/api.ts';
import { describeChanges, handovers, list, type Snapshot } from '../src/events.ts';
import { Ledger } from '../src/ledger.ts';
import { compareRuns, DEFAULTS, freeName, groupDigits } from '../src/scenario.ts';

const part = (worker: string, epoch: number, savedSteps = 0, done = false): Part => ({ worker, epoch, savedSteps, done });
const at = (over: Partial<Snapshot>): Snapshot => ({
    leader: 'c1', term: 1, workers: ['w1', 'w2'], run: 'demo', state: 'RUNNING', parts: [], saved: [], ...over,
});

test('tells what happened when a worker dies', () => {
    const before = at({ parts: [part('w1', 1), part('w2', 1), part('w2', 1), part('w2', 1)] });
    const after = at({
        workers: ['w1'], parts: [part('w1', 1), part('w1', 2), part('w1', 2), part('w3', 2)], saved: [0, 96, 96, 0],
    });
    assert.deepEqual(describeChanges(before, after, new Set(['w1', 'w2'])), [
        'w2 stopped answering.',
        'w1 took over partitions 1, 2 from w2, from step 96.',
        'w3 took over partition 3 from w2, from the start.',
    ]);
});

test('tells a newcomer from a worker that comes back, and names a new leader', () => {
    const told = describeChanges(at({}), at({ workers: ['w1', 'w2', 'w3', 'w4'], leader: 'c2', term: 5 }), new Set(['w1', 'w2', 'w3']));
    assert.deepEqual(told, ['w3 is back.', 'w4 joined.', 'c2 is now the leader (term 5).']);
});

test('says nothing when nothing changed, or when another run is shown', () => {
    const parts = [part('w1', 1)];
    assert.deepEqual(describeChanges(at({ parts }), at({ parts }), new Set()), []);
    assert.deepEqual(describeChanges(at({ parts }), at({ run: 'other', parts: [part('w2', 9)] }), new Set()), []);
});

test('tells how a run ended, once', () => {
    const told = (before: RunState, after: RunState) => describeChanges(at({ state: before }), at({ state: after }), new Set());
    assert.deepEqual(told('RUNNING', 'COMPLETE'), ['The run is complete.']);
    assert.deepEqual(told('RUNNING', 'DIVERGED'), ['The run diverged and was stopped.']);
    assert.deepEqual(told('RUNNING', 'CANCELLED'), ['The run was cancelled.']);
    assert.deepEqual(told('CANCELLED', 'CANCELLED'), []);
});

test('counts handovers, not the first assignment', () => {
    assert.equal(handovers([part('w1', 1), part('w1', 3), part('', 0)]), 2);
    assert.equal(list([7, 1, 2, 3, 9, 10]), '1 to 3, 7, 9, 10');
});

test('the ledger records who computed which steps', () => {
    const ledger = new Ledger(1);
    assert.deepEqual(ledger.observe([part('w1', 1, 0)], 480), []);
    ledger.observe([part('w1', 1, 48)], 480);
    ledger.observe([part('w1', 1, 0)], 480); // its owner died, so the leader no longer knows how far it was
    assert.equal(ledger.saved[0], 48, 'what is saved stays saved');
    assert.deepEqual(ledger.observe([part('w2', 2, 48)], 480), [0]);
    ledger.observe([part('w2', 2, 480, true)], 480);
    assert.deepEqual(ledger.spans[0], [{ worker: 'w1', from: 0 }, { worker: 'w2', from: 48 }]);
});

test('the ledger drops owners that saved nothing and admits what it missed', () => {
    const quick = new Ledger(1);
    quick.observe([part('w1', 1, 0)], 480);
    quick.observe([part('w2', 2, 0)], 480);
    quick.observe([part('w1', 3, 24)], 480);
    assert.deepEqual(quick.spans[0]!.map((s) => s.worker), ['w2', 'w1']);

    const late = new Ledger(1);
    assert.deepEqual(late.observe([part('w3', 4, 96)], 480), [], 'nothing moved while watching');
    assert.deepEqual(late.spans[0], [{ worker: null, from: 0 }, { worker: 'w3', from: 96 }]);
});

test('compares fingerprints only between runs that must agree', () => {
    const run = (id: string, over: Partial<RunDetail> = {}): RunDetail => ({
        id, state: 'COMPLETE', scenario: DEFAULTS, fingerprint: 'aaaaaaaaaaaaaaaa', progress: 1, parts: [], ...over,
    });
    const others = [
        run('a'),
        run('same'),
        run('split differently', { scenario: { ...DEFAULTS, partitions: 3, checkpointEvery: 7, gaugeEvery: 10 } }),
        run('wrong', { fingerprint: 'bbbbbbbbbbbbbbbb' }),
        run('other storm', { scenario: { ...DEFAULTS, storm: { ...DEFAULTS.storm, depthMm: 50 } }, fingerprint: 'cccccccccccccccc' }),
        run('unfinished', { state: 'RUNNING', fingerprint: null }),
        run('cancelled', { state: 'CANCELLED', fingerprint: null }),
    ];
    const { same, different } = compareRuns(run('a'), others);
    assert.deepEqual(same.map((r) => r.id), ['same', 'split differently']);
    assert.deepEqual(different.map((r) => r.id), ['wrong']);
    assert.deepEqual(compareRuns(run('b', { state: 'CANCELLED', fingerprint: null }), others), { same: [], different: [] });
});

test('suggests a free name and groups digits', () => {
    const summary = (id: string) => ({ id, state: 'COMPLETE' as const, partitions: 1, partitionsDone: 1, progress: 1, steps: 1, reaches: 1 });
    assert.equal(freeName([]), 'run-1');
    assert.equal(freeName(['demo', 'run-3'].map(summary)), 'run-4');
    assert.equal(groupDigits('0123456789abcdef'), '0123 4567 89ab cdef');
});
