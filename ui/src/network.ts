import type { ReachJson } from './api.ts';

/** The river as arrays, one entry per reach. A reach is known here by its position, not by its id. */
export interface River {
    readonly size: number;
    readonly id: Int32Array;
    /** Position of the reach below, or -1 at an outlet. */
    readonly down: Int32Array;
    /** Positions of the reaches above, the one draining most land first. */
    readonly up: readonly (readonly number[])[];
    /** Every reach, each one after the reach below it. */
    readonly order: Int32Array;
    readonly x: Float64Array;
    readonly y: Float64Array;
    readonly drainage: Float64Array;
    readonly partition: Int32Array;
    readonly partitions: number;
    /** The gauge that speaks for each reach: itself, or the nearest one downstream. -1 if there is none. */
    readonly gauge: Int32Array;
    readonly gaugeCount: number;
    readonly outlet: number;
    readonly indexOf: ReadonlyMap<number, number>;
}

export function buildRiver(reaches: readonly ReachJson[]): River {
    const size = reaches.length;
    if (size === 0) throw new Error('the river has no reaches');
    const id = Int32Array.from(reaches, (r) => r.id);
    const indexOf = new Map<number, number>();
    id.forEach((v, i) => indexOf.set(v, i));
    const down = Int32Array.from(reaches, (r) => (r.downstream === null ? -1 : (indexOf.get(r.downstream) ?? -1)));
    const drainage = Float64Array.from(reaches, (r) => r.drainageKm2);
    const partition = Int32Array.from(reaches, (r) => r.partition);

    const up: number[][] = Array.from({ length: size }, () => []);
    const outlets: number[] = [];
    down.forEach((d, i) => (d < 0 ? outlets : up[d]!).push(i));
    const byDrainage = (a: number, b: number) => drainage[b] - drainage[a] || id[a] - id[b];
    outlets.sort(byDrainage);
    for (const above of up) above.sort(byDrainage);

    const order = new Int32Array(size);
    let tail = 0;
    for (const o of outlets) order[tail++] = o;
    for (let head = 0; head < tail; head++) for (const u of up[order[head]]!) order[tail++] = u;
    if (tail !== size) throw new Error(`${size - tail} reaches never drain to an outlet`);

    const gauge = new Int32Array(size).fill(-1);
    let gaugeCount = 0;
    for (const i of order) {
        if (reaches[i]!.gauge) {
            gauge[i] = i;
            gaugeCount++;
        } else if (down[i] >= 0) {
            gauge[i] = gauge[down[i]];
        }
    }
    return {
        size, id, down, up, order, drainage, partition, gauge, gaugeCount, indexOf,
        x: Float64Array.from(reaches, (r) => r.x),
        y: Float64Array.from(reaches, (r) => r.y),
        partitions: partition.reduce((m, p) => Math.max(m, p + 1), 0),
        outlet: order[0],
    };
}

/** Partitions from headwaters to outlet: those with the most reaches between them and the outlet come first. */
export function partitionsUpstreamFirst(river: River): number[] {
    const depth = new Int32Array(river.size);
    const nearest = new Int32Array(river.partitions).fill(-1);
    for (const i of river.order) {
        depth[i] = river.down[i] < 0 ? 0 : depth[river.down[i]] + 1;
        // The first reach met in this order is the one the partition drains through.
        if (nearest[river.partition[i]] < 0) nearest[river.partition[i]] = depth[i];
    }
    return Array.from(nearest, (_, p) => p).sort((a, b) => nearest[b] - nearest[a] || a - b);
}

/** Reaches whose water crosses into another partition. */
export function cuts(river: River): number[] {
    return Array.from(river.order).filter(
        (i) => river.down[i] >= 0 && river.partition[river.down[i]] !== river.partition[i],
    );
}
