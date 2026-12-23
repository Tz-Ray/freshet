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
import { generateBasin, partition } from './basin.mjs';

const env = (name, fallback) => Number(process.env[name] ?? fallback);
const PORT = env('PORT', 8080);
const RATE = env('MOCK_RATE', 8000);
const CHAOS = env('MOCK_CHAOS', 1) !== 0;
const TICK = 50;
const DEAD_AFTER = 1500;
const ELECTION = 1200;
const STATIC = fileURLToPath(new URL('../dist/', import.meta.url));

const coordinators = new Map([0, 1, 2].map((i) => [`coordinator-${i}`, { up: true }]));
const workers = new Map(
    Array.from({ length: env('MOCK_WORKERS', 4) }, (_, i) => [`worker-${i}`, { up: true, heardAt: Date.now() }]),
);
const runs = new Map();
let leader = 'coordinator-0';
let term = 1;
let electedAt = 0;
let majorityAt = 0;
let rebalancedAt = 0;

const DEFAULTS = {
    seed: 7, reaches: 2000, gaugeEvery: 1, steps: 480, dtSeconds: 900, partitions: 12, checkpointEvery: 24,
    storm: { depthMm: 110, centreX: 0, centreY: 0, radiusKm: 40, speedKmh: 20, headingDeg: 45 },
};

class HttpError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

const alive = (w) => Date.now() - w.heardAt < DEAD_AFTER;

function readScenario(body) {
    const s = { ...DEFAULTS, ...body, storm: { ...DEFAULTS.storm, ...body.storm } };
    delete s.id;
    const range = (name, min, max) => {
        if (!Number.isInteger(s[name]) || s[name] < min || s[name] > max) {
            throw new HttpError(400, `${name} must be between ${min} and ${max}, got ${s[name]}`);
        }
    };
    range('reaches', 1, 5_000_000);
    range('gaugeEvery', 1, 2 ** 31 - 1);
    range('steps', 1, 1_000_000);
    range('partitions', 1, 10_000);
    range('checkpointEvery', 1, 100_000);
    if (!(s.storm.depthMm >= 0) || !(s.storm.radiusKm > 0) || !(s.storm.speedKmh >= 0)) {
        throw new HttpError(400, `bad storm: depth ${s.storm.depthMm}, radius ${s.storm.radiusKm}, speed ${s.storm.speedKmh}`);
    }
    return s;
}

function submit(body) {
    const scenario = readScenario(body);
    const id = body.id ?? `run-${runs.size + 1}`;
    if (!/^[A-Za-z0-9][\w.-]{0,63}$/.test(id)) throw new HttpError(400, 'id must be 1 to 64 letters, digits, dots, dashes or underscores');
    const known = runs.get(id);
    if (known) {
        if (JSON.stringify(known.scenario) !== JSON.stringify(scenario)) {
            throw new HttpError(409, `run ${id} exists with a different scenario`);
        }
        return { id };
    }
    const basin = generateBasin(scenario.seed, scenario.reaches, scenario.gaugeEvery);
    const plan = partition(basin, scenario.partitions);
    const size = new Int32Array(plan.count);
    for (const p of plan.partitionOf) size[p]++;
    const parts = Array.from(size, () => ({ worker: '', epoch: 0, step: 0, saved: 0, done: false }));
    const run = { id, scenario, basin, plan, size, parts, state: 'RUNNING', flows: null, fingerprint: null };
    runs.set(id, run);
    const { seed, reaches, steps, dtSeconds, storm } = scenario;
    new Worker(new URL('./flows.mjs', import.meta.url), { workerData: { seed, reaches, steps, dtSeconds, storm } }).on(
        'message',
        (m) => Object.assign(run, { flows: m.flows, finalFingerprint: m.fingerprint }),
    );
    return { id };
}

function assign(part, worker) {
    part.worker = worker;
    part.epoch++;
    part.step = part.saved; // a new owner starts from the newest checkpoint
}

function review() {
    const load = new Map([...workers].filter(([, w]) => alive(w)).map(([id]) => [id, 0]));
    if (!load.size) return;
    const active = [...runs.values()].filter((r) => r.state === 'RUNNING');
    const homeless = [];
    for (const r of active) {
        for (const p of r.parts) {
            if (load.has(p.worker)) load.set(p.worker, load.get(p.worker) + 1);
            else homeless.push(p);
        }
    }
    const ranked = () => [...load].sort((a, b) => a[1] - b[1] || (a[0] < b[0] ? -1 : 1));
    for (const p of homeless) {
        const [target] = ranked()[0];
        load.set(target, load.get(target) + 1);
        assign(p, target);
    }
    const order = ranked();
    const [least, most] = [order[0], order.at(-1)];
    if (!homeless.length && most[1] - least[1] >= 2 && Date.now() - rebalancedAt > 1000) {
        const movable = active.flatMap((r) => r.parts).findLast((p) => p.worker === most[0] && !p.done);
        if (movable) {
            rebalancedAt = Date.now();
            assign(movable, least[0]);
        }
    }
}

function compute(name) {
    let budget = (RATE * TICK) / 1000;
    const mine = [];
    for (const r of runs.values()) {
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
    const now = Date.now();
    for (const [name, w] of workers) {
        if (!w.up) continue;
        w.heardAt = now;
        compute(name);
    }
    if ([...coordinators.values()].filter((c) => c.up).length > coordinators.size / 2) majorityAt = now;
    else if (leader && now - majorityAt > DEAD_AFTER) leader = ''; // out of touch with the majority, it steps down
    if (leader && now - electedAt > DEAD_AFTER) review();
    for (const r of runs.values()) {
        if (r.state !== 'RUNNING') continue;
        if (r.parts.every((p) => p.done)) Object.assign(r, { state: 'COMPLETE', fingerprint: r.finalFingerprint });
        else if (r.id.includes('diverge') && progressOf(r) > 0.5) r.state = 'DIVERGED';
    }
}, TICK);

const progressOf = (r) => r.parts.reduce((sum, p) => sum + p.saved, 0) / (r.scenario.steps * r.parts.length);

function elect() {
    leader = '';
    setTimeout(() => {
        const up = [...coordinators].filter(([, c]) => c.up).map(([id]) => id);
        if (leader || up.length <= coordinators.size / 2) return;
        leader = up[Math.floor(Math.random() * up.length)];
        term++;
        electedAt = Date.now();
    }, ELECTION);
}

function chaos(node, action) {
    const target = coordinators.get(node) ?? workers.get(node);
    if (!target) throw new HttpError(404, 'no such node or action');
    target.up = action === 'restart';
    if (coordinators.has(node) && (node === leader || (!leader && target.up))) elect();
    return { ok: true };
}

function cancel(id) {
    const r = runOf(id);
    if (r.state === 'RUNNING') r.state = 'CANCELLED';
    return { id };
}

function runOf(id) {
    const r = runs.get(id);
    if (!r) throw new HttpError(404, 'no such run');
    return r;
}

const flowAt = (r, reach, step) =>
    step < r.parts[r.plan.partitionOf[reach]].saved ? r.flows[reach * r.scenario.steps + step] : null;

const GET = [
    [/^\/api\/runs$/, () => [...runs.values()].map((r) => ({
        id: r.id, state: r.state, partitions: r.parts.length, partitionsDone: r.parts.filter((p) => p.done).length,
        progress: progressOf(r), steps: r.scenario.steps, reaches: r.scenario.reaches,
    }))],
    [/^\/api\/runs\/([^/]+)$/, ([id]) => {
        const r = runOf(id);
        return {
            id, state: r.state, scenario: r.scenario, fingerprint: r.fingerprint, progress: progressOf(r),
            parts: r.parts.map((p) => ({ worker: p.worker || null, epoch: p.epoch, savedSteps: p.saved, done: p.done })),
        };
    }],
    [/^\/api\/runs\/([^/]+)\/network$/, ([id]) => {
        const { basin: b, plan, scenario } = runOf(id);
        if (b.n > 20_000) throw new HttpError(400, `${b.n} reaches are too many to list`);
        return {
            reaches: Array.from({ length: b.n }, (_, i) => ({
                id: i, downstream: b.down[i], x: b.x[i], y: b.y[i], drainageKm2: b.drained[i],
                partition: plan.partitionOf[i], gauge: i % scenario.gaugeEvery === 0,
            })),
        };
    }],
    [/^\/api\/runs\/([^/]+)\/gauges\/(\d+)$/, ([id, reachText]) => {
        const r = runOf(id);
        const reach = Number(reachText);
        if (reach >= r.basin.n) throw new HttpError(400, `reach must be a whole number from 0 to ${r.basin.n - 1}`);
        const saved = reach % r.scenario.gaugeEvery ? 0 : r.parts[r.plan.partitionOf[reach]].saved;
        return { reach, dtSeconds: r.scenario.dtSeconds, firstStep: 0, flows: Array.from({ length: saved }, (_, s) => flowAt(r, reach, s)) };
    }],
    [/^\/api\/runs\/([^/]+)\/frames$/, ([id], query) => {
        const r = runOf(id);
        const whole = (name, fallback, min, max) => {
            const v = Number(query.get(name) ?? fallback);
            if (Number.isInteger(v) && v >= min && v <= max) return v;
            throw new HttpError(400, `${name} must be a whole number from ${min} to ${max}`);
        };
        const from = whole('from', 0, 0, r.scenario.steps);
        const to = whole('to', r.scenario.steps, from, r.scenario.steps);
        const stride = whole('stride', 1, 1, 1_000_000);
        const steps = [];
        for (let s = from; s < to; s += stride) steps.push(s);
        const gauges = Array.from({ length: Math.ceil(r.basin.n / r.scenario.gaugeEvery) }, (_, k) => k * r.scenario.gaugeEvery);
        if (steps.length * gauges.length > 200_000) throw new HttpError(400, 'more than 200000 values asked for');
        return { steps, gauges, flows: steps.map((s) => gauges.map((g) => flowAt(r, g, s))) };
    }],
    [/^\/api\/runs\/([^/]+)\/peaks$/, ([id], query) => {
        const r = runOf(id);
        const { steps, dtSeconds } = r.scenario;
        const out = [];
        for (let i = 0; i < r.basin.n; i++) {
            if (!r.parts[r.plan.partitionOf[i]].done) continue;
            const row = r.flows.subarray(i * steps, (i + 1) * steps);
            const peakFlow = Math.max(...row);
            out.push({ reach: i, peakFlow, peakStep: row.indexOf(peakFlow), volume: row.reduce((a, b) => a + b, 0) * dtSeconds });
        }
        out.sort((a, b) => b.peakFlow - a.peakFlow);
        return out.slice(0, Number(query.get('limit') ?? 20)).map((p, k) => ({ ...p, rank: k + 1 }));
    }],
    [/^\/api\/cluster$/, () => ({
        self: leader, leader: leader || null, term, coordinators: [...coordinators.keys()],
        workers: [...workers].filter(([, w]) => leader && alive(w)).map(([id]) => ({
            id, partitions: [...runs.values()].filter((r) => r.state === 'RUNNING').flatMap((r) => r.parts).filter((p) => p.worker === id).length,
        })),
        ...(CHAOS && { killable: [...coordinators, ...workers].map(([id, node]) => ({ id, running: node.up })) }),
    })],
];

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
        const chaosPath = CHAOS && /^\/api\/chaos\/([^/]+)\/(kill|restart)$/.exec(url.pathname);
        if (chaosPath) {
            if (request.method !== 'POST') throw new HttpError(405, 'use POST');
            return json(200, chaos(decodeURIComponent(chaosPath[1]), chaosPath[2]));
        }
        if (url.pathname.startsWith('/api/')) {
            if (!leader && url.pathname !== '/api/cluster') throw new HttpError(503, 'no leader at the moment');
            if (request.method === 'POST' && url.pathname === '/api/runs') return json(202, submit(await body(request)));
            const cancelled = /^\/api\/runs\/([^/]+)\/cancel$/.exec(url.pathname);
            if (cancelled) {
                if (request.method !== 'POST') throw new HttpError(405, 'use POST');
                return json(200, cancel(decodeURIComponent(cancelled[1])));
            }
            for (const [pattern, handler] of GET) {
                const m = request.method === 'GET' && pattern.exec(url.pathname);
                if (m) return json(200, handler(m.slice(1).map(decodeURIComponent), url.searchParams));
            }
            throw new HttpError(404, `nothing at ${url.pathname}`);
        }
        return await file(url.pathname, response);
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

if (env('MOCK_DEMO', 1)) submit({ id: 'demo' });
const server = createServer(answer);
server.listen(PORT, 'localhost', () => console.log(`mock cluster at http://localhost:${server.address().port}`));
