import type { FramesJson } from './api.ts';
import type { River } from './network.ts';

const MOST_ROWS = 240;
const MOST_VALUES = 800_000;
const VALUES_PER_REQUEST = 100_000; // half of what the API allows, so that one answer stays small
const ROWS_PER_REQUEST = 48;

/**
 * The least flow that counts as 100%, in m3/s per km2 drained. Without it a trickle would look like a flood wherever the
 * flood has not arrived yet or the storm never came. It is the yield for which the model sizes its channels.
 */
export const LEAST_FULL_FLOW = 0.3;

/** Every how many steps to load a row, so that a run of any size fits in memory. Flow in between is interpolated. */
export function chooseStride(steps: number, gauges: number): number {
    const rows = Math.max(2, Math.min(MOST_ROWS, Math.floor(MOST_VALUES / Math.max(1, gauges))));
    return Math.max(1, Math.ceil(steps / rows));
}

export interface FrameRequest {
    from: number;
    to: number;
    stride: number;
    chunk: number;
    /** Rows each partition had when the request was made. */
    expected: Int32Array;
}

/** Flow at every gauge through time, loaded piece by piece as the run saves it. */
export class Frames {
    readonly stride: number;
    readonly rows: number;
    readonly #river: River;
    readonly #steps: number;
    readonly #column: Int32Array;
    readonly #partitionOfColumn: Int32Array;
    readonly #flow: Float32Array;
    readonly #peak: Float32Array;
    readonly #chunkRows: number;
    /** For each chunk and partition, the row up to which flow has been loaded. */
    readonly #loaded: Int32Array;

    constructor(river: River, steps: number) {
        this.#river = river;
        this.#steps = steps;
        this.stride = chooseStride(steps, river.gaugeCount);
        this.rows = Math.ceil(steps / this.stride);
        this.#column = new Int32Array(river.size).fill(-1);
        this.#partitionOfColumn = new Int32Array(river.gaugeCount);
        let column = 0;
        for (let i = 0; i < river.size; i++) {
            if (river.gauge[i] !== i) continue;
            this.#column[i] = column;
            this.#partitionOfColumn[column++] = river.partition[i];
        }
        this.#flow = new Float32Array(this.rows * river.gaugeCount).fill(NaN);
        this.#peak = new Float32Array(river.gaugeCount);
        this.#chunkRows = Math.max(
            1,
            Math.min(ROWS_PER_REQUEST, Math.floor(VALUES_PER_REQUEST / Math.max(1, river.gaugeCount))),
        );
        this.#loaded = new Int32Array(this.chunks * river.partitions);
        for (let i = 0; i < this.#loaded.length; i++) {
            this.#loaded[i] = Math.floor(i / river.partitions) * this.#chunkRows;
        }
    }

    get chunks(): number {
        return Math.ceil(this.rows / this.#chunkRows);
    }

    /**
     * What to load next: the piece at `step`, then those after it, then those before. Null when nothing new is saved.
     *
     * @param saved steps saved per partition
     */
    next(saved: ArrayLike<number>, step: number): FrameRequest | null {
        const first = Math.min(this.chunks - 1, Math.floor(step / this.stride / this.#chunkRows));
        for (let k = 0; k < this.chunks; k++) {
            const chunk = (first + k) % this.chunks;
            const start = chunk * this.#chunkRows;
            const end = Math.min(this.rows, start + this.#chunkRows);
            const expected = new Int32Array(this.#river.partitions);
            let news = false;
            for (let p = 0; p < expected.length; p++) {
                expected[p] = Math.max(start, Math.min(end, Math.ceil((saved[p] ?? 0) / this.stride)));
                news ||= expected[p] > this.#loaded[chunk * expected.length + p];
            }
            if (news) {
                return { from: start * this.stride, to: Math.min(this.#steps, end * this.stride), stride: this.stride, chunk, expected };
            }
        }
        return null;
    }

    store(request: FrameRequest, answer: FramesJson): void {
        const gauges = this.#river.gaugeCount;
        const columns = answer.gauges.map((id) => {
            const i = this.#river.indexOf.get(id);
            return i === undefined ? -1 : this.#column[i];
        });
        const got = request.expected.slice();
        answer.steps.forEach((step, r) => {
            const row = step / this.stride;
            if (!Number.isInteger(row) || row >= this.rows) return;
            answer.flows[r]!.forEach((flow, c) => {
                const column = columns[c]!;
                if (column < 0) return;
                if (flow === null) {
                    // Promised but not there yet: remember to ask again.
                    const p = this.#partitionOfColumn[column];
                    got[p] = Math.min(got[p], row);
                    return;
                }
                this.#flow[row * gauges + column] = flow;
                if (flow > this.#peak[column]) this.#peak[column] = flow;
            });
        });
        const base = request.chunk * got.length;
        for (let p = 0; p < got.length; p++) this.#loaded[base + p] = Math.max(this.#loaded[base + p], got[p]);
    }

    /**
     * Fills `out` with each reach's flow at `step` as a share of the highest flow loaded for its gauge, or of
     * LEAST_FULL_FLOW if that is more. NaN where the flow is not known yet.
     */
    shares(step: number, saved: ArrayLike<number>, out: Float32Array): void {
        const { size, gauge, partition, drainage } = this.#river;
        for (let i = 0; i < size; i++) {
            const g = gauge[i];
            const known = g >= 0 && step < (saved[partition[g]] ?? 0);
            out[i] = known ? this.flow(g, step) / Math.max(this.#peak[this.#column[g]], LEAST_FULL_FLOW * drainage[g], 1e-9) : NaN;
        }
    }

    /** Flow at a gauge, interpolated between loaded rows. NaN if not loaded. */
    flow(reach: number, step: number): number {
        const column = this.#column[reach];
        if (column < 0) return NaN;
        const row = Math.min(this.rows - 1, Math.floor(step / this.stride));
        const at = row * this.#river.gaugeCount + column;
        const a = this.#flow[at];
        const b = row + 1 < this.rows ? this.#flow[at + this.#river.gaugeCount] : NaN;
        return Number.isNaN(b) ? a : a + (b - a) * (step / this.stride - row);
    }
}
