import type { Scenario } from '../src/api.ts';
import type { Checkpoint, Cut, Saved } from './piece.ts';

/** Where a piece of work belongs. A machine that was replaced still carries the old epoch, so nobody listens to it. */
export interface Task {
    run: string;
    partition: number;
    epoch: number;
}

export interface Inflow {
    from: number;
    first: number;
    flows: Float64Array;
}

export type ToMachine =
    | { kind: 'take'; task: Task; scenario: Scenario; river: Cut; start: Checkpoint | undefined; inflows: Inflow[] }
    | { kind: 'inflow'; run: string; partition: number; inflow: Inflow }
    | { kind: 'drop'; run: string; partition?: number };

export type FromMachine = { kind: 'alive' } | { kind: 'saved'; task: Task; saved: Saved };
