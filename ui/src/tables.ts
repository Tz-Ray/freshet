import { byId, h } from './dom.ts';
import { formatNumber } from './scales.ts';
import type { Session } from './session.ts';
import { formatHours, hoursAt } from './time.ts';

const MOST_ROWS = 2000;

/** The same numbers as the drawings, as plain tables. */
export function openTables(session: Session): void {
    const dialog = byId<HTMLDialogElement>('table-view');
    const { run, ledger, gauge, river } = session;
    const close = h('button', { type: 'button', class: 'strong' }, 'Close');
    close.addEventListener('click', () => dialog.close());
    const partitions = (run?.parts ?? []).slice(0, MOST_ROWS).map((p, k) => [
        String(k), p.worker || 'none', String(p.epoch), `${ledger?.saved[k] ?? 0} of ${run!.scenario.steps}`, p.done ? 'yes' : 'no',
    ]);
    const flows = gauge?.data.flows ?? [];
    const every = Math.max(1, Math.ceil(flows.length / MOST_ROWS));
    const hydrograph = flows.flatMap((f, i) => {
        if (i % every || f === null) return [];
        const step = i + gauge!.data.firstStep;
        return [[String(step), formatHours(hoursAt(step, gauge!.data.dtSeconds)), formatNumber(f)]];
    });
    dialog.replaceChildren(
        h('h2', { id: 'table-title' }, 'Tables'),
        table('Partitions', ['Partition', 'Machine', 'Times handed out', 'Steps saved', 'Finished'], partitions),
        table(gauge && river ? `Flow at reach ${river.id[gauge.reach]}${every > 1 ? `, every ${every} steps` : ''}` : 'Flow',
            ['Step', 'After the storm begins', 'Flow, m³/s'], hydrograph),
        h('p', { class: 'actions' }, close),
    );
    dialog.showModal();
}

function table(caption: string, head: string[], rows: string[][]): HTMLElement {
    return h('div', { class: 'scroll', tabIndex: 0 },
        h('table', {},
            h('caption', {}, caption),
            h('thead', {}, h('tr', {}, ...head.map((t) => h('th', { scope: 'col' }, t)))),
            h('tbody', {}, ...(rows.length ? rows.map((r) => h('tr', {}, ...r.map((t) => h('td', {}, t)))) : [h('tr', {}, h('td', { colSpan: head.length }, 'Nothing yet'))]))));
}
