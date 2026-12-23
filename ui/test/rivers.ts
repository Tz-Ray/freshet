import type { ReachJson } from '../src/api.ts';
import { buildRiver, type River } from '../src/network.ts';

/** A random tree of `n` reaches cut into partitions of about `per` consecutive ids. Repeatable. */
export function randomRiver(n: number, seed = 1, per = n): River {
    let state = seed;
    const random = () => {
        state = (state * 48271) % 2147483647;
        return state / 2147483647;
    };
    const reaches: ReachJson[] = [];
    const above = new Array<number>(n).fill(0);
    for (let i = 0; i < n; i++) {
        let d = -1;
        if (i > 0) do d = Math.max(0, i - 1 - Math.floor(random() * 20)); while (above[d]! >= 2);
        if (d >= 0) above[d]!++;
        reaches.push({ id: i, downstream: d, x: i, y: -i, drainageKm2: 1, partition: Math.floor(i / per), gauge: true });
    }
    for (let i = n - 1; i > 0; i--) reaches[reaches[i]!.downstream!]!.drainageKm2 += reaches[i]!.drainageKm2;
    return buildRiver(reaches);
}
