import { byId, h, setText } from './dom.ts';
import { list, plural } from './events.ts';
import { isRunning } from './nodes.ts';
import { byName } from './scales.ts';
import type { Session } from './session.ts';

interface Row {
    root: HTMLLIElement;
    mark: HTMLSpanElement;
    detail: HTMLSpanElement;
    button: HTMLButtonElement;
}

/** The coordinators and workers, each with a button to kill or restart it where the cluster allows that. */
export class Machines {
    readonly #session: Session;
    readonly #root = byId<HTMLElement>('machines');
    readonly #rows = new Map<string, Row>();
    readonly #lists = new Map<string, HTMLUListElement>();
    readonly #problem = h('p', { class: 'problem', role: 'alert' } as Partial<HTMLParagraphElement>);
    readonly #pending = new Set<string>();
    readonly #slotOf: (worker: string) => number;
    readonly #hover: (worker: string | null) => void;

    constructor(session: Session, slotOf: (worker: string) => number, hover: (worker: string | null) => void) {
        this.#session = session;
        this.#slotOf = slotOf;
        this.#hover = hover;
    }

    render(): void {
        const { cluster, run, nodes } = this.#session;
        if (!cluster && !nodes.killable.length) return;
        if (!this.#lists.size) {
            for (const kind of ['Coordinators', 'Workers']) {
                const ul = h('ul');
                this.#lists.set(kind, ul);
                this.#root.append(h('h3', {}, kind), ul);
            }
            this.#root.append(this.#problem);
        }
        for (const id of nodes.coordinators) {
            const running = isRunning(nodes, id);
            const leads = cluster?.leader === id && running !== false;
            const row = this.#row('Coordinators', id);
            row.mark.className = `mark ${leads ? 'leader' : running === false ? 'down' : 'follower'}`;
            setText(row.detail, running === false ? 'down' : leads ? `leader, term ${cluster.term}` : cluster?.leader ? 'follower' : 'no leader known');
            this.#button(row, id, running);
        }
        const live = new Map(cluster?.workers.map((w) => [w.id, w.partitions]));
        for (const id of this.#session.workers) {
            const running = isRunning(nodes, id);
            const held = live.get(id);
            const row = this.#row('Workers', id);
            const slot = this.#slotOf(id);
            row.mark.className = `mark worker${(running ?? held !== undefined) ? '' : ' down'}`;
            row.mark.style.setProperty('--mark', slot < 0 ? 'var(--worker-other)' : `var(--worker-${slot + 1})`);
            const here = run?.state === 'RUNNING' ? run.parts.flatMap((p, k) => (p.worker === id ? [k] : [])) : [];
            setText(
                row.detail,
                running === false ? 'down'
                    : held === undefined ? (running ? 'not heard from yet' : 'not answering')
                    : here.length ? `${here.length > 1 ? 'partitions' : 'partition'} ${list(here)}`
                    : held > 0 ? plural(held, 'partition') : 'idle',
            );
            this.#button(row, id, running);
        }
    }

    #row(kind: string, id: string): Row {
        const known = this.#rows.get(id);
        if (known) return known;
        const mark = h('span', { class: 'mark' });
        const detail = h('span', { class: 'detail' });
        const button = h('button', { type: 'button' });
        const root = h('li', {}, mark, h('span', { class: 'name' }, id), detail, button);
        if (kind === 'Workers') {
            root.addEventListener('pointerenter', () => this.#hover(id));
            root.addEventListener('pointerleave', () => this.#hover(null));
            root.addEventListener('focusin', () => this.#hover(id));
            root.addEventListener('focusout', () => this.#hover(null));
        }
        button.addEventListener('click', () => void this.#act(id, button.dataset.action as 'kill' | 'restart'));
        const row = { root, mark, detail, button };
        this.#rows.set(id, row);
        const ul = this.#lists.get(kind)!;
        const after = [...ul.children].find((li) => byName(li.querySelector('.name')!.textContent!, id) > 0);
        ul.insertBefore(root, after ?? null);
        return row;
    }

    #button(row: Row, id: string, running: boolean | undefined): void {
        row.button.hidden = running === undefined;
        const text = running ? 'Kill' : 'Restart';
        row.button.dataset.action = running ? 'kill' : 'restart';
        row.button.setAttribute('aria-disabled', String(this.#pending.has(id)));
        row.button.setAttribute('aria-label', `${text} ${id}`);
        setText(row.button, text);
    }

    async #act(id: string, action: 'kill' | 'restart'): Promise<void> {
        if (this.#pending.has(id)) return;
        this.#pending.add(id);
        setText(this.#problem, '');
        try {
            await this.#session[action](id);
        } catch (e) {
            setText(this.#problem, `Could not ${action} ${id}: ${e instanceof Error ? e.message : e}.`);
        } finally {
            this.#pending.delete(id);
            this.render();
        }
    }
}
