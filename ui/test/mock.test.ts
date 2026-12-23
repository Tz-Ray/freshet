import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { Api, ApiError } from '../src/api.ts';
import { DEFAULTS } from '../src/scenario.ts';

const mock = spawn(process.execPath, [fileURLToPath(new URL('../mock/server.mjs', import.meta.url))], {
    env: { ...process.env, PORT: '0', MOCK_DEMO: '0' },
    stdio: ['ignore', 'pipe', 'inherit'],
});
let base = '';
let api: Api;

before(async () => {
    const [line] = (await once(mock.stdout, 'data')) as [Buffer];
    base = `${/http:\S+/.exec(String(line))![0]}/`;
    api = new Api(base, undefined, 30_000);
});
after(() => mock.kill());

test('the mock refuses a POST that does not say it is JSON', async () => {
    for (const path of ['api/runs', 'api/runs/x/cancel', 'api/chaos/worker-1/kill']) {
        assert.equal((await fetch(base + path, { method: 'POST' })).status, 415, path);
        assert.equal((await fetch(base + path, { method: 'POST', body: '{}' })).status, 415, path);
    }
    assert.equal((await api.cluster()).killable!.every((n) => n.running), true);
});

test('the mock cancels a run and keeps what it had', async () => {
    await assert.rejects(api.cancel('nobody'), (e: ApiError) => e.status === 404);
    await api.start('long', { ...DEFAULTS, reaches: 200, steps: 5000 });
    let run = await api.run('long');
    while (run.progress === 0) {
        await new Promise((resolve) => setTimeout(resolve, 50));
        run = await api.run('long');
    }
    await api.cancel('long');
    const cancelled = await api.run('long');
    assert.equal(cancelled.state, 'CANCELLED');
    assert.equal(cancelled.fingerprint, null);
    assert.ok(cancelled.progress >= run.progress);
    assert.ok(cancelled.parts.every((p) => p.worker), 'its last owners are still named');
    const saved = cancelled.parts.findIndex((p) => p.savedSteps > 0);
    const reach = (await api.network('long')).find((r) => r.partition === saved)!;
    assert.equal((await api.gauge('long', reach.id)).flows.length, cancelled.parts[saved]!.savedSteps);

    await api.cancel('long');
    assert.deepEqual(await api.run('long'), cancelled, 'cancelling again changes nothing');
});
