import { ApiError, type RunSummary, type Scenario } from './api.ts';
import { byId, h, setText } from './dom.ts';
import { DEFAULTS, freeName, MOST_REACHES } from './scenario.ts';

interface Field {
    name: string;
    label: string;
    unit?: string;
    min: number;
    max: number;
    whole?: boolean;
    value: number;
}

const s = DEFAULTS;
const MAIN: Field[] = [
    { name: 'reaches', label: 'Reaches', min: 1, max: MOST_REACHES, whole: true, value: s.reaches },
    { name: 'partitions', label: 'Partitions', min: 1, max: 10_000, whole: true, value: s.partitions },
    { name: 'steps', label: 'Steps', min: 1, max: 1_000_000, whole: true, value: s.steps },
    { name: 'depthMm', label: 'Rain under the storm', unit: 'mm', min: 0, max: 1000, value: s.storm.depthMm },
    { name: 'seed', label: 'Basin number (seed)', min: 0, max: Number.MAX_SAFE_INTEGER, whole: true, value: s.seed },
];
const MORE: Field[] = [
    { name: 'dtSeconds', label: 'Length of a step', unit: 's', min: 1, max: 86_400, value: s.dtSeconds },
    { name: 'checkpointEvery', label: 'Steps between checkpoints', min: 1, max: 100_000, whole: true, value: s.checkpointEvery },
    { name: 'gaugeEvery', label: 'One gauge every … reaches', min: 1, max: 1_000_000, whole: true, value: s.gaugeEvery },
    { name: 'radiusKm', label: 'Storm radius', unit: 'km', min: 0.1, max: 10_000, value: s.storm.radiusKm },
    { name: 'speedKmh', label: 'Storm speed', unit: 'km/h', min: 0, max: 1000, value: s.storm.speedKmh },
    { name: 'headingDeg', label: 'Storm heading, from east', unit: '°', min: -360, max: 360, value: s.storm.headingDeg },
    { name: 'centreX', label: 'Storm centre, east', unit: 'km', min: -100_000, max: 100_000, value: s.storm.centreX },
    { name: 'centreY', label: 'Storm centre, north', unit: 'km', min: -100_000, max: 100_000, value: s.storm.centreY },
];

/** The dialog that starts a run. */
export class StartForm {
    readonly #dialog = byId<HTMLDialogElement>('start');
    readonly #id = h('input', {
        type: 'text', name: 'id', required: true, autocomplete: 'off', spellcheck: false,
        pattern: '[A-Za-z0-9][A-Za-z0-9._\\-]{0,63}',
        title: 'Letters, digits, dots, dashes and underscores, starting with a letter or digit',
    });
    readonly #problem = h('p', { class: 'problem', role: 'alert' } as Partial<HTMLParagraphElement>);
    readonly #submit = h('button', { type: 'submit', class: 'strong' }, 'Start');
    readonly #form: HTMLFormElement;

    constructor(start: (id: string, scenario: Scenario) => Promise<void>) {
        const cancel = h('button', { type: 'button' }, 'Cancel');
        cancel.addEventListener('click', () => this.#dialog.close());
        this.#form = h(
            'form', { method: 'dialog' },
            h('h2', { id: 'start-title' }, 'Start a run'),
            h('p', { class: 'quiet' }, 'A made-up river basin, a 24-hour storm drifting across it, and the flood that follows.'),
            h('div', { class: 'fields' }, h('label', {}, h('span', {}, 'Name'), h('span', { class: 'entry' }, this.#id)), ...MAIN.map(input)),
            h('details', {}, h('summary', {}, 'More settings'), h('div', { class: 'fields' }, ...MORE.map(input))),
            this.#problem,
            h('p', { class: 'actions' }, this.#submit, cancel),
        );
        // A field that fails its check must be visible, or the browser cannot point at it.
        this.#form.addEventListener('invalid', () => (this.#form.querySelector('details')!.open = true), true);
        this.#form.addEventListener('submit', (e) => {
            e.preventDefault();
            void this.#send(start);
        });
        this.#dialog.append(this.#form);
    }

    open(runs: readonly RunSummary[]): void {
        this.#id.value = freeName(runs);
        setText(this.#problem, '');
        this.#dialog.showModal();
        this.#id.select();
    }

    async #send(start: (id: string, scenario: Scenario) => Promise<void>): Promise<void> {
        this.#submit.disabled = true;
        setText(this.#submit, 'Starting…');
        setText(this.#problem, '');
        try {
            await start(this.#id.value, this.#read());
            this.#dialog.close();
        } catch (e) {
            const why = e instanceof Error ? e.message : String(e);
            const lost = e instanceof ApiError && e.temporary;
            setText(this.#problem, lost ? 'The cluster does not answer. Try again: the same request cannot start two runs.' : `Not started: ${why}.`);
        } finally {
            this.#submit.disabled = false;
            setText(this.#submit, 'Start');
        }
    }

    #read(): Scenario {
        const v = (name: string) => (this.#form.elements.namedItem(name) as HTMLInputElement).valueAsNumber;
        return {
            seed: v('seed'), reaches: v('reaches'), gaugeEvery: v('gaugeEvery'), steps: v('steps'), dtSeconds: v('dtSeconds'),
            partitions: v('partitions'), checkpointEvery: v('checkpointEvery'),
            storm: {
                depthMm: v('depthMm'), centreX: v('centreX'), centreY: v('centreY'),
                radiusKm: v('radiusKm'), speedKmh: v('speedKmh'), headingDeg: v('headingDeg'),
            },
        };
    }
}

function input(f: Field): HTMLLabelElement {
    return h(
        'label', {}, h('span', {}, f.label),
        h('span', { class: 'entry' },
            h('input', { type: 'number', name: f.name, required: true, min: String(f.min), max: String(f.max), step: f.whole ? '1' : 'any', value: String(f.value) }),
            f.unit ? h('span', { class: 'unit' }, f.unit) : null),
    );
}
