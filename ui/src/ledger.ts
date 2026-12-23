import type { Part } from './api.ts';

export interface Span {
    /** Null when the page was not yet watching. */
    worker: string | null;
    from: number;
}

/** Remembers which worker computed which steps of each partition, as far as this page has seen. */
export class Ledger {
    readonly spans: Span[][];
    /** Steps saved per partition. Never falls, although the reported number does while a partition has no living owner. */
    readonly saved: Int32Array;
    readonly #epochs: Float64Array;
    #seen = false;

    constructor(partitions: number) {
        this.spans = Array.from({ length: partitions }, () => []);
        this.saved = new Int32Array(partitions);
        this.#epochs = new Float64Array(partitions);
    }

    /** Takes in a fresh report. Returns the partitions that changed hands since the last one. */
    observe(parts: readonly Part[], steps: number): number[] {
        const moved: number[] = [];
        parts.forEach((part, p) => {
            const spans = this.spans[p];
            if (!spans) return;
            this.saved[p] = part.done ? steps : Math.max(this.saved[p], part.savedSteps);
            if (!part.worker || part.epoch <= this.#epochs[p]) return;
            const last = spans.at(-1);
            if (!last) {
                if (part.epoch > 1 && this.saved[p] > 0) spans.push({ worker: null, from: 0 });
                spans.push({ worker: part.worker, from: part.epoch > 1 ? this.saved[p] : 0 });
            } else if (last.worker !== part.worker) {
                if (last.from === this.saved[p]) spans.pop(); // it saved nothing before losing the partition
                if (spans.at(-1)?.worker !== part.worker) spans.push({ worker: part.worker, from: this.saved[p] });
            }
            if (this.#seen) moved.push(p);
            this.#epochs[p] = part.epoch;
        });
        this.#seen = true;
        return moved;
    }
}
