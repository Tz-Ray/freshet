import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Api, ApiError, type Fetch } from '../src/api.ts';
import { DEFAULTS } from '../src/scenario.ts';

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });

/** An API whose answers are scripted; a thrown error stands for a dead connection. */
function scripted(...answers: (() => Response)[]): { api: Api; calls: { url: string; init: RequestInit }[] } {
    const calls: { url: string; init: RequestInit }[] = [];
    const fetcher: Fetch = async (url, init = {}) => {
        calls.push({ url, init });
        return answers[Math.min(calls.length, answers.length) - 1]!();
    };
    return { api: new Api('http://host/', fetcher), calls };
}

const dead = () => {
    throw new TypeError('fetch failed');
};

test('builds the documented paths', async () => {
    const { api, calls } = scripted(() => json(200, { steps: [], gauges: [], flows: [], reaches: [] }));
    await api.frames('a b', 0, 96, 4);
    await api.network('demo');
    await api.gauge('demo', 12);
    assert.deepEqual(calls.map((c) => c.url), [
        'http://host/api/runs/a%20b/frames?from=0&to=96&stride=4',
        'http://host/api/runs/demo/network',
        'http://host/api/runs/demo/gauges/12',
    ]);
});

test('passes on what the server says is wrong', async () => {
    const { api } = scripted(() => json(409, { error: 'run demo exists' }));
    await assert.rejects(api.start('demo', DEFAULTS), (e: ApiError) => e.status === 409 && e.message === 'run demo exists' && !e.temporary);
    const plain = scripted(() => new Response('<h1>Bad gateway</h1>', { status: 502, statusText: 'Bad Gateway' }));
    await assert.rejects(plain.api.runs(), (e: ApiError) => e.temporary && e.message === '502 Bad Gateway');
});

test('starting a run repeats itself, with the same id, through a leader change', async () => {
    const { api, calls } = scripted(dead, () => json(503, { error: 'no leader' }), () => json(202, { id: 'x' }));
    await api.start('x', DEFAULTS, 5, 1);
    assert.equal(calls.length, 3);
    assert.equal(new Set(calls.map((c) => c.init.body)).size, 1);
    assert.equal(JSON.parse(String(calls[0]!.init.body)).id, 'x');
    const never = scripted(dead);
    await assert.rejects(never.api.start('x', DEFAULTS, 3, 1), (e: ApiError) => e.status === 0);
    assert.equal(never.calls.length, 3);
});

test('a worker may report its partitions as a number or as a list', async () => {
    const { api } = scripted(() => json(200, { self: 'c1', leader: 'c1', term: 1, coordinators: ['c1'], workers: [{ id: 'w1', partitions: 3 }, { id: 'w2', partitions: [4, 5] }] }));
    assert.deepEqual((await api.cluster()).workers, [{ id: 'w1', partitions: 3 }, { id: 'w2', partitions: 2 }]);
});
