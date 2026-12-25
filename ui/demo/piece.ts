import type { Scenario } from '../src/api.ts';
import { generateBasin, partition, routing, runoff, tributaries } from '../mock/basin.mjs';

/** A river and how it is cut. It goes from thread to thread, so there can be no functions in it. */
export interface Cut {
    basin: ReturnType<typeof generateBasin>;
    plan: ReturnType<typeof partition>;
    above: number[][];
}

export function cut(scenario: Scenario): Cut {
    const basin = generateBasin(scenario.seed, scenario.reaches);
    return { basin, plan: partition(basin, scenario.partitions), above: tributaries(basin) };
}

/** The reaches of partition `p`, from the headwaters down. The last one flows out of it. */
export function reachesOf({ plan }: Cut, p: number): number[] {
    const reaches: number[] = [];
    for (let i = plan.partitionOf.length - 1; i >= 0; i--) if (plan.partitionOf[i] === p) reaches.push(i);
    return reaches;
}

/** What a machine needs to go on with a partition, and all that it knows of it. */
export interface Checkpoint {
    step: number;
    /** What went into and came out of each section of each reach at the step before. */
    state: Float64Array;
}

/** Everything a machine computed since its last checkpoint: the flows, a row for each reach, and where it stands. */
export interface Saved extends Checkpoint {
    from: number;
    flows: Float64Array;
}

/** Steps of rain that are worked out in one go. With steps of a second, each of them can spread over thousands of later ones. */
const STRETCH = 1000;

/** One partition of the river, computed one step after the other. */
export class Piece {
    readonly size: number;
    step: number;
    readonly #steps: number;
    readonly #scenario: Scenario;
    readonly #river: Cut;
    readonly #reaches: number[];
    readonly #runoff: Float64Array[] = [];
    /** Works out the next row of it. */
    #rain: ReturnType<typeof runoff> | undefined;
    #row = new Float64Array(0);
    readonly #coefficients: ReturnType<typeof routing>[];
    /** Where the water comes from: another row of this piece, or the outflow of another one. */
    readonly #sources: { row: number; from: number }[][];
    readonly #flows: Float64Array[];
    readonly #state: Float64Array;
    readonly #inflow = new Map<number, { flows: Float64Array; known: number }>();
    #saved: number;

    constructor(scenario: Scenario, river: Cut, p: number, start?: Checkpoint) {
        const reaches = reachesOf(river, p);
        this.#scenario = scenario;
        this.#river = river;
        this.#reaches = reaches;
        const rowOf = new Map(reaches.map((reach, row) => [reach, row]));
        this.#steps = scenario.steps;
        this.size = reaches.length;
        this.#coefficients = reaches.map((i) => routing(river.basin, i, scenario.dtSeconds));
        this.#sources = reaches.map((i) => river.above[i]!.map((u) => ({ row: rowOf.get(u) ?? -1, from: river.plan.partitionOf[u]! })));
        this.#flows = reaches.map(() => new Float64Array(scenario.steps));
        for (const from of river.plan.upstream[p]!) this.#inflow.set(from, { flows: new Float64Array(scenario.steps), known: 0 });
        this.step = this.#saved = start?.step ?? 0;
        this.#state = start ? start.state.slice() : new Float64Array(2 * this.#coefficients.reduce((sum, c) => sum + c.sections, 0));
    }

    /**
     * Works out a little more of what the rain brings to each reach. True once that is done for all. It takes far longer than the
     * rest, and a machine that did it in one go would not be heard from meanwhile and be taken for dead.
     */
    prepare(): boolean {
        const reach = this.#reaches[this.#runoff.length];
        if (reach === undefined) return true;
        if (!this.#rain) {
            this.#row = new Float64Array(this.#steps);
            this.#rain = runoff(this.#river.basin, reach, this.#scenario.storm, this.#scenario.dtSeconds, this.#row);
        }
        if (this.#rain(STRETCH)) {
            this.#runoff.push(this.#row);
            this.#rain = undefined;
        }
        return false;
    }

    /** What flows out of partition `from`, beginning with step `first`. */
    give(from: number, first: number, flows: Float64Array): void {
        const inflow = this.#inflow.get(from)!;
        inflow.flows.set(flows, first);
        inflow.known = first + flows.length;
    }

    get done(): boolean {
        return this.step === this.#steps;
    }

    /** Whether all that flows in at the next step is known. */
    get ready(): boolean {
        return !this.done && this.#runoff.length === this.size && [...this.#inflow.values()].every((i) => i.known > this.step);
    }

    advance(): void {
        const s = this.step;
        const state = this.#state;
        let at = 0;
        for (let row = 0; row < this.size; row++) {
            let flow = this.#runoff[row]![s]!;
            for (const { row: above, from } of this.#sources[row]!) flow += above >= 0 ? this.#flows[above]![s]! : this.#inflow.get(from)!.flows[s]!;
            const { sections, c1, c2, c3 } = this.#coefficients[row]!;
            for (let j = 0; j < sections; j++, at += 2) {
                const out = c1 * flow + c2 * state[at]! + c3 * state[at + 1]!;
                state[at] = flow;
                state[at + 1] = out;
                flow = out;
            }
            this.#flows[row]![s] = flow;
        }
        this.step++;
    }

    save(): Saved {
        const [from, step] = [this.#saved, this.step];
        const flows = new Float64Array(this.size * (step - from));
        this.#flows.forEach((row, k) => flows.set(row.subarray(from, step), k * (step - from)));
        this.#saved = step;
        return { from, step, state: this.#state.slice(), flows };
    }
}
