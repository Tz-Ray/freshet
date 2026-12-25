// The rest of the cluster: the store, the network between the machines, and three coordinators, of which only the behaviour is imitated.
import { createCluster } from '../mock/cluster.mjs';
import type { Scenario } from '../src/api.ts';
import { digest } from './digest.ts';
import type { FromMachine, Inflow, ToMachine } from './messages.ts';
import { type Checkpoint, type Cut, cut, reachesOf } from './piece.ts';

interface Part {
    worker: string;
    epoch: number;
    saved: number;
    done: boolean;
}

interface Run {
    id: string;
    scenario: Scenario;
    parts: Part[];
    flows: Float64Array;
    finalFingerprint?: string;
    /** What one thread makes of the same scenario. */
    reference?: string;
    river: Cut;
    checkpoints: Map<number, Checkpoint>;
}

export interface Question {
    id: number;
    method: string;
    url: string;
    body: string;
}

const machines = new Map<string, Worker>();
const tell = (name: string, message: ToMachine): void => machines.get(name)?.postMessage(message);

const cluster = createCluster({
    most: { reaches: 20_000, flows: 10_000_000, partitions: 200 }, // every partition is sent with a copy of the whole river
    deadAfter: 2500, // a browser on a busy computer can be slow to give a thread its turn
    started(run: Run) {
        run.flows = new Float64Array(run.scenario.reaches * run.scenario.steps);
        run.river = cut(run.scenario);
        run.checkpoints = new Map();
        const alone = new Worker(new URL('./alone.worker.ts', import.meta.url), { type: 'module' });
        alone.onmessage = ({ data }: MessageEvent<string>) => {
            run.reference = data;
            alone.terminate();
        };
        alone.postMessage(run.scenario);
    },
    assigned(run: Run, p: number, before: string) {
        const part = run.parts[p]!;
        if (before) tell(before, { kind: 'drop', run: run.id, partition: p });
        tell(part.worker, {
            kind: 'take',
            task: { run: run.id, partition: p, epoch: part.epoch },
            scenario: run.scenario,
            river: run.river,
            start: run.checkpoints.get(p),
            inflows: run.river.plan.upstream[p]!.map((from: number) => outflow(run, from, 0, run.parts[from]!.saved)),
        });
    },
    ended(run: Run) {
        for (const name of machines.keys()) tell(name, { kind: 'drop', run: run.id });
    },
    killed(name: string) {
        machines.get(name)?.terminate();
        machines.delete(name);
    },
    restarted(name: string) {
        cluster.forget(name);
        begin(name);
    },
});

/** What left partition `p` between two steps. */
function outflow(run: Run, p: number, first: number, end: number): Inflow {
    const last = reachesOf(run.river, p).at(-1)! * run.scenario.steps;
    return { from: p, first, flows: run.flows.slice(last + first, last + end) };
}

function begin(name: string): void {
    const machine = new Worker(new URL('./machine.worker.ts', import.meta.url), { type: 'module', name });
    machines.set(name, machine);
    machine.onmessage = ({ data }: MessageEvent<FromMachine>) => {
        if (data.kind === 'alive') return void cluster.heard(name);
        const { task, saved } = data;
        const run = cluster.runs.get(task.run) as (Run & { state: string }) | undefined;
        const part = run?.parts[task.partition];
        if (!run || !part || run.state !== 'RUNNING' || part.epoch !== task.epoch || part.saved !== saved.from) return;
        const { from, step } = saved;
        reachesOf(run.river, task.partition).forEach((reach, k) =>
            run.flows.set(saved.flows.subarray(k * (step - from), (k + 1) * (step - from)), reach * run.scenario.steps + from));
        run.checkpoints.set(task.partition, { step, state: saved.state });
        part.saved = step;
        part.done = step === run.scenario.steps;
        const below = run.river.plan.downstream[task.partition]!;
        if (below >= 0) tell(run.parts[below]!.worker, { kind: 'inflow', run: run.id, partition: below, inflow: outflow(run, task.partition, from, step) });
        if (run.parts.every((p) => p.done)) void finish(run);
    };
}

/** The run is over when all flows are there and one thread has computed them too, so that they can be compared. */
async function finish(run: Run): Promise<void> {
    const fingerprint = await digest(run.flows);
    while (!run.reference) await new Promise((resolve) => setTimeout(resolve, 100));
    run.finalFingerprint = fingerprint;
}

for (const name of cluster.workers.keys()) begin(name);
cluster.submit({ id: 'demo' });
let ticked = Date.now();
setInterval(() => {
    // After a pause of our own, the signs of life that came in meanwhile have to be read before anybody is given up.
    const late = Date.now() - ticked > 500;
    ticked = Date.now();
    if (!late) cluster.tick();
}, 50);

addEventListener('message', async ({ data }: MessageEvent<Question>) => {
    const { pathname, searchParams } = new URL(data.url, 'http://cluster');
    try {
        const [status, value] = await cluster.answer(data.method, pathname, searchParams, async () => JSON.parse(data.body || '{}'));
        postMessage({ id: data.id, status, value });
    } catch (e) {
        postMessage({ id: data.id, status: (e as { status?: number }).status ?? 500, value: { error: (e as Error).message } });
    }
});
