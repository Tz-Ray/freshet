// One machine. It computes the partitions it is told to and sends what it has every few steps. When somebody ends this thread, the
// rest is gone.
import type { Scenario } from '../src/api.ts';
import type { FromMachine, Task, ToMachine } from './messages.ts';
import { Piece } from './piece.ts';

const TICK = 50;
/** Milliseconds of each tick that may go into preparing what was taken over. */
const PREPARING = 25;
/** With four machines, a run should take about this long, so that one can watch and stop some of them. */
const RUN_SECONDS = 30;
const MACHINES = 4;

interface Work {
    task: Task;
    scenario: Scenario;
    piece: Piece;
    credit: number;
}

const work = new Map<string, Work>();
const key = (run: string, partition: number): string => `${run}/${partition}`;
const send = (message: FromMachine): void => postMessage(message);

addEventListener('message', ({ data }: MessageEvent<ToMachine>) => {
    if (data.kind === 'take') {
        const { task, scenario, river, start, inflows } = data;
        const piece = new Piece(scenario, river, task.partition, start);
        for (const { from, first, flows } of inflows) piece.give(from, first, flows);
        work.set(key(task.run, task.partition), { task, scenario, piece, credit: 0 });
    } else if (data.kind === 'inflow') {
        const { from, first, flows } = data.inflow;
        work.get(key(data.run, data.partition))?.piece.give(from, first, flows);
    } else if (data.partition !== undefined) {
        work.delete(key(data.run, data.partition));
    } else {
        for (const [name, { task }] of work) if (task.run === data.run) work.delete(name);
    }
});

setInterval(() => {
    send({ kind: 'alive' });
    let budget = (TICK / 1000 / RUN_SECONDS / MACHINES) * 1.4; // some of it goes unused while a partition waits for water
    const until = performance.now() + PREPARING;
    for (const { piece } of work.values()) while (performance.now() < until && !piece.prepare());
    const waiting = [...work.values()].sort((a, b) => a.piece.step - b.piece.step);
    for (let moved = true; moved && budget > 0; ) {
        moved = false;
        for (const one of waiting) {
            const { task, scenario, piece } = one;
            if (budget <= 0 || !piece.ready) continue;
            const price = piece.size / (scenario.reaches * scenario.steps);
            one.credit += Math.min(budget, price);
            budget -= price;
            moved = true;
            if (one.credit < price) continue;
            one.credit = 0;
            piece.advance();
            if (piece.step % scenario.checkpointEvery === 0 || piece.done) send({ kind: 'saved', task, saved: piece.save() });
        }
    }
}, TICK);
