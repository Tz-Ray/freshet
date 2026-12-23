import { byId, h, setText } from './dom.ts';
import type { Session } from './session.ts';

/**
 * Cancels the run on show, after asking once more. It stands beside the result instead of in it, because the result is
 * drawn anew every moment while a run goes on, and that would take the focus away.
 */
export class CancelControl {
    readonly #session: Session;
    readonly #root = byId<HTMLElement>('cancel');
    readonly #open = h('button', { type: 'button', class: 'plain' }, 'Cancel this run');
    readonly #question = h('p', { id: 'cancel-question' });
    readonly #keep = h('button', { type: 'button' }, 'Keep it running');
    readonly #sure = h('button', { type: 'button', class: 'grave' });
    readonly #ask = h('div', { role: 'group', hidden: true }, this.#question, h('p', { class: 'actions' }, this.#keep, this.#sure));
    readonly #problem = h('p', { class: 'problem', role: 'alert' });
    #runId = '';
    #sending = false;

    constructor(session: Session) {
        this.#session = session;
        this.#ask.setAttribute('aria-labelledby', this.#question.id);
        this.#root.append(this.#open, this.#ask, this.#problem);
        this.#open.addEventListener('click', () => this.#show(true));
        this.#keep.addEventListener('click', () => this.#show(false));
        this.#sure.addEventListener('click', () => void this.#cancel());
        this.#ask.addEventListener('keydown', (e) => {
            if (e.key === 'Escape') this.#show(false);
        });
    }

    render(): void {
        const { run } = this.#session;
        const id = run?.state === 'RUNNING' ? run.id : '';
        if (id === this.#runId) return;
        const focused = this.#root.contains(document.activeElement);
        this.#runId = id;
        this.#sending = false;
        this.#root.hidden = !id;
        this.#ask.hidden = true;
        this.#open.hidden = false;
        setText(this.#problem, '');
        this.#question.replaceChildren(h('strong', {}, `Cancel ${id}?`), ' It cannot be continued later. What is saved so far stays readable.');
        this.#label();
        if (focused && !id) byId<HTMLElement>('result').focus(); // the buttons are gone; this says what came of it
    }

    /** Asks, or goes back. The harmless answer gets the focus, so pressing Enter twice cancels nothing. */
    #show(asking: boolean): void {
        if (this.#sending) return;
        this.#ask.hidden = !asking;
        this.#open.hidden = asking;
        setText(this.#problem, '');
        (asking ? this.#keep : this.#open).focus();
    }

    async #cancel(): Promise<void> {
        const id = this.#runId;
        if (this.#sending || !id) return;
        this.#sending = true;
        this.#label();
        setText(this.#problem, '');
        try {
            await this.#session.cancel(id); // the buttons stay as they are until the run is seen to have ended
        } catch (e) {
            if (id !== this.#runId) return;
            this.#sending = false;
            this.#label();
            setText(this.#problem, `Could not cancel ${id}: ${e instanceof Error ? e.message : e}.`);
        }
    }

    #label(): void {
        setText(this.#sure, this.#sending ? 'Cancelling…' : `Cancel ${this.#runId}`);
        for (const b of [this.#keep, this.#sure]) b.setAttribute('aria-disabled', String(this.#sending));
    }
}
