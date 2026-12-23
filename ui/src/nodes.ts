import type { Cluster } from './api.ts';
import { byName } from './scales.ts';

/** The machines as last seen. */
export interface Nodes {
    coordinators: string[];
    /** The nodes that can be killed and restarted from here. Empty where the cluster does not allow it. */
    killable: { id: string; running: boolean }[];
}

export const NO_NODES: Nodes = { coordinators: [], killable: [] };

export function nodesOf(cluster: Cluster): Nodes {
    return { coordinators: cluster.coordinators, killable: cluster.killable ?? [] };
}

export function withRunning(nodes: Nodes, id: string, running: boolean): Nodes {
    return { ...nodes, killable: nodes.killable.map((n) => (n.id === id ? { id, running } : n)) };
}

/** Whether a node runs, or undefined where the cluster does not tell. */
export function isRunning(nodes: Nodes, id: string): boolean | undefined {
    return nodes.killable.find((n) => n.id === id)?.running;
}

export function killableWorkers({ coordinators, killable }: Nodes): string[] {
    return killable.map((n) => n.id).filter((id) => !coordinators.includes(id)).sort(byName);
}

/** Says so if too many coordinators are down for the rest to choose a leader, otherwise ''. */
export function noMajority(nodes: Nodes): string {
    const all = nodes.coordinators.length;
    const down = nodes.coordinators.filter((id) => isRunning(nodes, id) === false).length;
    if (!down || all - down > all / 2) return '';
    const missing = Math.floor(all / 2) + 1 - (all - down);
    return `${down} of ${all} coordinators are down. Only a majority can choose a leader, so restart ${missing > 1 ? `at least ${missing}` : 'one'}.`;
}
