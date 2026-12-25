import type { RunDetail } from './api.ts';
import { byId, h } from './dom.ts';
import { handovers, plural } from './events.ts';
import { compareRuns, groupDigits } from './scenario.ts';
import type { Session } from './session.ts';

const root = byId<HTMLElement>('result');
const alarm = byId<HTMLElement>('alarm');
let shown = '';

/** Says how the run stands and, once it is over, what its fingerprint proves. */
export function renderResult(session: Session, again: (run: RunDetail) => void): void {
    const { run } = session;
    const { same, different } = run ? compareRuns(run, session.finished.values()) : { same: [], different: [] };
    const done = run?.parts.filter((p) => p.done).length ?? 0;
    const percent = Math.floor((run?.progress ?? 0) * 100);
    const moves = run ? handovers(run.parts) : 0;
    const key = JSON.stringify([run?.id, run?.state, percent, done, moves, same.map((r) => r.id), different.map((r) => r.id)]);
    if (key === shown) return;
    const sameRun = run && shown.startsWith(JSON.stringify([run.id, run.state]).slice(0, -1));
    shown = key;
    document.body.dataset.state = run?.state ?? 'NONE';
    renderAlarm(run, different);
    if (!run) {
        root.replaceChildren();
        return;
    }
    // While it runs only the numbers change; reading them all out again would drown everything else.
    root.setAttribute('aria-live', run.state === 'RUNNING' && sameRun ? 'off' : 'polite');

    if (run.state === 'RUNNING') {
        root.replaceChildren(
            h('h2', {}, `Running, ${percent}%`),
            h('p', {}, `${done} of ${plural(run.parts.length, 'partition')} finished. `, movesText(moves, 'so far')),
            h('p', { class: 'quiet' }, 'The fingerprint of all the flows appears here at the end.'),
        );
        return;
    }
    if (run.state === 'DIVERGED') {
        root.replaceChildren(
            h('h2', { class: 'bad' }, 'Diverged'),
            h('p', {}, 'No fingerprint. Two machines computed different values for the same step, so nothing this run produced can be trusted.'),
        );
        return;
    }
    if (run.state === 'CANCELLED') {
        root.replaceChildren(
            h('h2', {}, `Cancelled at ${percent}%`),
            h('p', {}, `${done} of ${plural(run.parts.length, 'partition')} finished. `, movesText(moves, 'until then')),
            h('p', {}, 'There is no fingerprint, because that takes all the flows. Those that were saved can still be looked at.'),
            h('p', { class: 'actions' }, button('Run it again', () => again(run))),
        );
        return;
    }
    const { reaches, steps } = run.scenario;
    const values = (reaches * steps).toLocaleString('en-GB');
    root.replaceChildren(
        h('h2', {}, 'Complete'),
        h('p', { class: 'fingerprint' }, groupDigits(run.fingerprint ?? 'not given')),
        h('p', {},
            `The run's fingerprint, computed from all ${values} flows. If one bit of one of them were different, so would these digits be. `,
            movesText(moves, 'on the way')),
        ...(same.length ? [h('p', { class: 'match' }, `Identical to ${names(same, withHandovers)}, which computed the same scenario.`)] : []),
        ...(different.length ? [h('p', { class: 'bad' }, `Different from ${names(different)}, although the scenario is the same. That is a fault.`)] : []),
        ...checked(run),
        h('p', { class: 'actions' }, download(run), button('Run it again', () => again(run))),
    );
}

function checked({ reference, fingerprint }: RunDetail): HTMLElement[] {
    if (reference === undefined)
        return [
            h('p', {}, 'To check it, compute the same scenario on one thread. It must print the same digits:'),
            h('pre', {}, h('code', {}, 'java -jar freshet.jar reference scenario.json')),
        ];
    if (reference === fingerprint)
        return [
            h('p', { class: 'match' }, 'Meanwhile one thread has computed the same scenario alone, and got the same digits.'),
            h('p', { class: 'quiet' }, 'The Java program prints other digits for this scenario. It computes the same flood, but rounds the last bits differently and has another way to make a fingerprint.'),
        ];
    return [h('p', { class: 'bad' }, `One thread that computed the same scenario alone got ${groupDigits(reference)}. That is a fault.`)];
}

function renderAlarm(run: RunDetail | null, different: RunDetail[]): void {
    alarm.hidden = run?.state !== 'DIVERGED' && !different.length;
    if (alarm.hidden) return;
    alarm.replaceChildren(
        h('strong', {}, run!.state === 'DIVERGED' ? 'DIVERGED' : 'FINGERPRINTS DIFFER'),
        h('span', {}, run!.state === 'DIVERGED'
            ? `Two machines computed different values for the same step of ${run!.id}. The run was stopped. Do not use its results.`
            : `${run!.id} and ${names(different)} had the same scenario and gave different answers. At least one of them is wrong.`),
    );
}

function movesText(moves: number, when: string): string {
    if (moves === 0) return 'No partition changed machines.';
    return moves === 1 ? `One partition changed machines ${when}.` : `Partitions changed machines ${moves} times ${when}.`;
}

function withHandovers(run: RunDetail): string {
    const n = handovers(run.parts);
    return `${run.id} (${n ? plural(n, 'handover') : 'no handovers'})`;
}

function names(runs: RunDetail[], describe: (run: RunDetail) => string = (r) => r.id): string {
    const ids = runs.map(describe);
    if (ids.length > 3) return `${ids.slice(0, 2).join(', ')} and ${ids.length - 2} others`;
    return ids.length > 1 ? `${ids.slice(0, -1).join(', ')} and ${ids.at(-1)}` : ids[0]!;
}

function download(run: RunDetail): HTMLAnchorElement {
    const json = JSON.stringify(run.scenario, null, 2);
    return h('a', { href: `data:application/json,${encodeURIComponent(json)}`, download: 'scenario.json' }, 'Download scenario.json');
}

function button(text: string, act: () => void): HTMLButtonElement {
    const b = h('button', { type: 'button' }, text);
    b.addEventListener('click', act);
    return b;
}
