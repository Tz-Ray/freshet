import type { Part, RunState } from './api.ts';

/** What the page knew at one moment. */
export interface Snapshot {
    leader: string | null;
    term: number;
    workers: readonly string[];
    run: string;
    state: RunState | null;
    parts: readonly Part[];
    /** Steps saved per partition. */
    saved: ArrayLike<number>;
}

/** Tells, in words, what happened between two snapshots. */
export function describeChanges(before: Snapshot, after: Snapshot, everSeen: ReadonlySet<string>): string[] {
    const out: string[] = [];
    for (const w of before.workers) if (!after.workers.includes(w)) out.push(`${w} stopped answering.`);
    for (const w of after.workers) {
        if (!before.workers.includes(w)) out.push(everSeen.has(w) ? `${w} is back.` : `${w} joined.`);
    }
    if (after.leader && after.leader !== before.leader) out.push(`${after.leader} is now the leader (term ${after.term}).`);
    if (before.run !== after.run) return out;

    const moves = new Map<string, number[]>();
    let handedOut = 0;
    after.parts.forEach((part, p) => {
        const old = before.parts[p];
        if (!old || !part.worker || part.epoch === old.epoch || part.worker === old.worker) return;
        if (!old.worker) {
            handedOut++;
            return;
        }
        const key = JSON.stringify([old.worker, part.worker]);
        moves.set(key, [...(moves.get(key) ?? []), p]);
    });
    if (handedOut) out.push(`${plural(handedOut, 'partition')} handed out.`);
    for (const [key, partitions] of moves) {
        const [from, to] = JSON.parse(key) as [string, string];
        const steps = partitions.map((p) => after.saved[p] ?? 0);
        const low = Math.min(...steps);
        const high = Math.max(...steps);
        const where = high === 0 ? 'from the start' : low === high ? `from step ${low}` : `from steps ${low} to ${high}`;
        out.push(`${to} took over ${partitions.length > 1 ? 'partitions' : 'partition'} ${list(partitions)} from ${from}, ${where}.`);
    }
    if (before.state === 'RUNNING' && after.state === 'COMPLETE') out.push('The run is complete.');
    if (before.state === 'RUNNING' && after.state === 'DIVERGED') out.push('The run diverged and was stopped.');
    if (before.state === 'RUNNING' && after.state === 'CANCELLED') out.push('The run was cancelled.');
    return out;
}

/** How often partitions changed machines. The first time one is handed out does not count. */
export function handovers(parts: readonly Part[]): number {
    return parts.reduce((sum, p) => sum + Math.max(0, p.epoch - 1), 0);
}

export function plural(n: number, noun: string): string {
    return `${n.toLocaleString('en-GB')} ${noun}${n === 1 ? '' : 's'}`;
}

/** 1, 2, 3, 7 becomes "1 to 3, 7". */
export function list(numbers: readonly number[]): string {
    const sorted = [...numbers].sort((a, b) => a - b);
    const out: string[] = [];
    for (let i = 0; i < sorted.length; ) {
        let j = i;
        while (sorted[j + 1] === sorted[j]! + 1) j++;
        if (j - i >= 2) out.push(`${sorted[i]} to ${sorted[j]}`);
        else for (let k = i; k <= j; k++) out.push(String(sorted[k]));
        i = j + 1;
    }
    return out.join(', ');
}

