// A stand-in for `freshet dev`: answers docs/api.md with a believable cluster, so the interface can be worked on alone.
//
//   node mock/server.mjs
//
//   PORT=8080           where to listen, on this machine only; 0 picks a free port
//   MOCK_RATE=8000      reach-steps per worker per second
//   MOCK_WORKERS=4      how many workers
//   MOCK_CHAOS=0        leave out `killable` and /api/chaos, as a real cluster does
//   MOCK_DEMO=0         start with no run
//
// A run whose id contains "diverge" diverges half way.
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Worker } from 'node:worker_threads';
import { createCluster, HttpError } from './cluster.mjs';

const env = (name, fallback) => Number(process.env[name] ?? fallback);
const PORT = env('PORT', 8080);
const RATE = env('MOCK_RATE', 8000);
const TICK = 50;
const STATIC = fileURLToPath(new URL(process.env.MOCK_PAGE ?? '../dist/', import.meta.url));

const cluster = createCluster({
    workerCount: env('MOCK_WORKERS', 4),
    chaosAllowed: env('MOCK_CHAOS', 1) !== 0,
    // Everything is computed at once, and then shown at the pace at which workers would do it.
    started(run) {
        const { seed, reaches, steps, dtSeconds, storm } = run.scenario;
        new Worker(new URL('./flows.mjs', import.meta.url), { workerData: { seed, reaches, steps, dtSeconds, storm } }).on(
            'message',
            (m) => Object.assign(run, { flows: m.flows, finalFingerprint: m.fingerprint }),
        );
    },
});

function compute(name) {
    let budget = (RATE * TICK) / 1000;
    const mine = [];
    for (const r of cluster.runs.values()) {
        if (r.state !== 'RUNNING' || !r.flows) continue;
        r.parts.forEach((part, p) => part.worker === name && !part.done && mine.push({ r, part, p }));
    }
    mine.sort((a, b) => a.part.step - b.part.step);
    for (let moved = true; moved && budget > 0; ) {
        moved = false;
        for (const { r, part, p } of mine) {
            const { steps, checkpointEvery } = r.scenario;
            const below = r.plan.downstream[p];
            const blocked = below >= 0 && part.step - r.parts[below].saved >= 4 * checkpointEvery;
            const starved = r.plan.upstream[p].some((u) => r.parts[u].step <= part.step);
            if (part.step >= steps || blocked || starved || budget <= 0) continue;
            part.credit = (part.credit ?? 0) + Math.min(budget, r.size[p]);
            budget -= r.size[p];
            if (part.credit < r.size[p]) continue;
            part.credit = 0;
            part.step++;
            moved = true;
            if (part.step % checkpointEvery === 0 || part.step === steps) part.saved = part.step;
            if (part.step === steps) part.done = true;
        }
    }
}

setInterval(() => {
    for (const [name, w] of cluster.workers) {
        if (!w.up) continue;
        cluster.heard(name);
        compute(name);
    }
    cluster.tick();
}, TICK);

async function body(request) {
    let text = '';
    for await (const chunk of request) text += chunk;
    try {
        return text ? JSON.parse(text) : {};
    } catch {
        throw new HttpError(400, 'the body is not JSON');
    }
}

async function answer(request, response) {
    const url = new URL(request.url, 'http://localhost');
    const json = (status, value) => {
        response.writeHead(status, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify(value));
    };
    try {
        // As the real server does, so that a page that forgets the header fails here first.
        const type = (request.headers['content-type'] ?? '').split(';')[0].trim().toLowerCase();
        if (request.method === 'POST' && type !== 'application/json') throw new HttpError(415, 'send Content-Type: application/json');
        if (!url.pathname.startsWith('/api/')) return await file(url.pathname, response);
        json(...(await cluster.answer(request.method, url.pathname, url.searchParams, () => body(request))));
    } catch (e) {
        json(e.status ?? 500, { error: e.message });
    }
}

// The real server sends the same, so a page that breaks it breaks here first.
const POLICY = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'";
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' };

async function file(path, response) {
    const name = normalize(join(STATIC, path === '/' ? 'index.html' : path));
    if (!name.startsWith(STATIC)) throw new HttpError(404, 'not found');
    const content = await readFile(name).catch(() => {
        throw new HttpError(404, 'not found');
    });
    response.writeHead(200, { 'Content-Type': TYPES[extname(name)] ?? 'application/octet-stream', 'Content-Security-Policy': POLICY });
    response.end(content);
}

if (env('MOCK_DEMO', 1)) cluster.submit({ id: 'demo' });
const server = createServer(answer);
server.listen(PORT, 'localhost', () => console.log(`mock cluster at http://localhost:${server.address().port}`));
