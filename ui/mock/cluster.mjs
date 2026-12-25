// What a freshet cluster answers, who leads it, and who computes what, as described in docs/api.md. It does not compute anything:
// `server.mjs` pretends to, and `demo/hub.worker.ts` has threads of the browser that really do.
import { generateBasin, partition } from './basin.mjs';

const ELECTION = 1200;

const DEFAULTS = {
    seed: 7, reaches: 2000, gaugeEvery: 1, steps: 480, dtSeconds: 900, partitions: 12, checkpointEvery: 24,
    storm: { depthMm: 110, centreX: 0, centreY: 0, radiusKm: 40, speedKmh: 20, headingDeg: 45 },
};

export class HttpError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

/**
 * `started(run)`, `assigned(run, p, before)` and `ended(run)` say what has just happened to a run, `killed(name)` and
 * `restarted(name)` what a person did to a worker. The owner sets `run.flows`, a row of steps for each reach, moves `saved` and `done`
 * of each part, and gives `run.finalFingerprint`. It calls `heard(name)` while a worker lives, and `tick()` often.
 *
 * @param {{
 *     workerCount?: number, chaosAllowed?: boolean, deadAfter?: number, most?: { reaches: number, flows: number, partitions: number },
 *     started?: (run: any) => void, assigned?: (run: any, p: number, before: string) => void, ended?: (run: any) => void,
 *     killed?: (name: string) => void, restarted?: (name: string) => void,
 * }} [options]
 */
export function createCluster({
    workerCount = 4, chaosAllowed = true, deadAfter = 1500,
    most = { reaches: 5_000_000, flows: Infinity, partitions: 10_000 },
    started = () => {}, assigned = () => {}, ended = () => {}, killed = () => {}, restarted = () => {},
} = {}) {
    const coordinators = new Map([0, 1, 2].map((i) => [`coordinator-${i}`, { up: true }]));
    const workers = new Map(Array.from({ length: workerCount }, (_, i) => [`worker-${i}`, { up: true, heardAt: Date.now() }]));
    const runs = new Map();
    let leader = 'coordinator-0';
    let term = 1;
    let electedAt = 0;
    let majorityAt = 0;
    let rebalancedAt = 0;

    const alive = (w) => Date.now() - w.heardAt < deadAfter;

    function readScenario(body) {
        const s = { ...DEFAULTS, ...body, storm: { ...DEFAULTS.storm, ...body.storm } };
        delete s.id;
        const range = (name, min, max) => {
            if (!Number.isInteger(s[name]) || s[name] < min || s[name] > max) {
                throw new HttpError(400, `${name} must be between ${min} and ${max}, got ${s[name]}`);
            }
        };
        range('reaches', 1, most.reaches);
        range('gaugeEvery', 1, 2 ** 31 - 1);
        range('steps', 1, 1_000_000);
        if (s.reaches * s.steps > most.flows) throw new HttpError(400, `${s.reaches} reaches times ${s.steps} steps is more than this can hold`);
        range('partitions', 1, most.partitions);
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
        const basin = generateBasin(scenario.seed, scenario.reaches);
        const plan = partition(basin, scenario.partitions);
        const size = new Int32Array(plan.count);
        for (const p of plan.partitionOf) size[p]++;
        const parts = Array.from(size, () => ({ worker: '', epoch: 0, step: 0, saved: 0, done: false }));
        const run = { id, scenario, basin, plan, size, parts, state: 'RUNNING', flows: null, fingerprint: null };
        runs.set(id, run);
        started(run);
        return { id };
    }

    function assign(run, p, worker) {
        const part = run.parts[p];
        const before = part.worker;
        part.worker = worker;
        part.epoch++;
        part.step = part.saved; // a new owner starts from the newest checkpoint
        assigned(run, p, before);
    }

    function review() {
        const load = new Map([...workers].filter(([, w]) => alive(w)).map(([id]) => [id, 0]));
        if (!load.size) return;
        const active = [...runs.values()].filter((r) => r.state === 'RUNNING');
        const homeless = [];
        for (const r of active) {
            r.parts.forEach((part, p) => {
                if (load.has(part.worker)) load.set(part.worker, load.get(part.worker) + 1);
                else homeless.push([r, p]);
            });
        }
        const ranked = () => [...load].sort((a, b) => a[1] - b[1] || (a[0] < b[0] ? -1 : 1));
        for (const [r, p] of homeless) {
            const [target] = ranked()[0];
            load.set(target, load.get(target) + 1);
            assign(r, p, target);
        }
        const order = ranked();
        const [idlest, busiest] = [order[0], order.at(-1)];
        if (!homeless.length && busiest[1] - idlest[1] >= 2 && Date.now() - rebalancedAt > 1000) {
            const movable = active.flatMap((r) => r.parts.map((part, p) => [r, p, part])).findLast(([, , part]) => part.worker === busiest[0] && !part.done);
            if (movable) {
                rebalancedAt = Date.now();
                assign(movable[0], movable[1], idlest[0]);
            }
        }
    }

    /** To be called often. */
    function tick() {
        const now = Date.now();
        if ([...coordinators.values()].filter((c) => c.up).length > coordinators.size / 2) majorityAt = now;
        else if (leader && now - majorityAt > deadAfter) leader = ''; // out of touch with the majority, it steps down
        if (leader && now - electedAt > deadAfter) review();
        for (const r of runs.values()) {
            if (r.state !== 'RUNNING') continue;
            if (r.finalFingerprint && r.parts.every((p) => p.done)) Object.assign(r, { state: 'COMPLETE', fingerprint: r.finalFingerprint });
            else if (r.id.includes('diverge') && progressOf(r) > 0.5) r.state = 'DIVERGED';
            if (r.state !== 'RUNNING') ended(r);
        }
    }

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
        const up = action === 'restart';
        if (workers.has(node) && up !== target.up) (up ? restarted : killed)(node);
        target.up = up;
        if (coordinators.has(node) && (node === leader || (!leader && target.up))) elect();
        return { ok: true };
    }

    function cancel(id) {
        const r = runOf(id);
        if (r.state === 'RUNNING') {
            r.state = 'CANCELLED';
            ended(r);
        }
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
                id, state: r.state, scenario: r.scenario, fingerprint: r.fingerprint, ...(r.reference && { reference: r.reference }), progress: progressOf(r),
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
            ...(chaosAllowed && { killable: [...coordinators, ...workers].map(([id, node]) => ({ id, running: node.up })) }),
        })],
    ];

    /** The answer to a request, or an HttpError. `body` is what was sent, already read, or a promise of it. */
    async function answer(method, path, query, body) {
        const chaosPath = chaosAllowed && /^\/api\/chaos\/([^/]+)\/(kill|restart)$/.exec(path);
        if (chaosPath) {
            if (method !== 'POST') throw new HttpError(405, 'use POST');
            return [200, chaos(decodeURIComponent(chaosPath[1]), chaosPath[2])];
        }
        if (!leader && path !== '/api/cluster') throw new HttpError(503, 'no leader at the moment');
        if (method === 'POST' && path === '/api/runs') return [202, submit(await body())];
        const cancelled = /^\/api\/runs\/([^/]+)\/cancel$/.exec(path);
        if (cancelled) {
            if (method !== 'POST') throw new HttpError(405, 'use POST');
            return [200, cancel(decodeURIComponent(cancelled[1]))];
        }
        for (const [pattern, handler] of GET) {
            const m = method === 'GET' && pattern.exec(path);
            if (m) return [200, handler(m.slice(1).map(decodeURIComponent), query)];
        }
        throw new HttpError(404, `nothing at ${path}`);
    }

    /** Takes away what a worker had, for one that has come back without its memory. */
    function forget(name) {
        for (const r of runs.values()) if (r.state === 'RUNNING') for (const p of r.parts) if (p.worker === name && !p.done) p.worker = '';
    }

    const heard = (name) => (workers.get(name).heardAt = Date.now());

    return { answer, submit, tick, heard, forget, runs, workers };
}
