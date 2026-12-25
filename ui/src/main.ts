import { Api } from './api.ts';
import { CancelControl } from './cancel.ts';
import { byId, h, placeTip, setText } from './dom.ts';
import { StartForm } from './form.ts';
import { Machines } from './machines.ts';
import { RiverMap, type Scene } from './map.ts';
import { LEAST_FULL_FLOW } from './frames.ts';
import type { River } from './network.ts';
import { noMajority } from './nodes.ts';
import { renderResult } from './result.ts';
import { formatNumber, Slots } from './scales.ts';
import { freeName } from './scenario.ts';
import { Session } from './session.ts';
import { openTables } from './tables.ts';
import { isDark, readColours, toggleTheme, watchTheme, WORKER_SLOTS, type Colours } from './theme.ts';
import { advance, formatHours, hoursAt } from './time.ts';
import { Timeline } from './timeline.ts';

/** How long playing a whole run takes. */
const PLAY_SECONDS = 36;

const calm = matchMedia('(prefers-reduced-motion: reduce)');
const slots = new Slots(WORKER_SLOTS);
const slotOf = (worker: string | null) => (worker ? slots.of(worker) : -1);

let step = 0;
let playing = !calm.matches;
let dirty = true;
let share = new Float32Array(0);
let selected = -1;
let hovered = -1;
let highlightWorker: string | null = null;
let highlightPartition = -1;
let colourBy: Scene['colourBy'] = 'flow';
let colours: Colours;

const redraw = () => {
    dirty = true;
};

// The published page brings a cluster of its own. Any other build asks the server it came from, and does not contain this one.
const cluster = import.meta.env.MODE === 'demo' ? (await import('../demo/start.ts')).startCluster() : undefined;
const session = new Session(new Api('', cluster), (what, moved) => {
    if (what === 'river') onRiver();
    if (what === 'cluster' || what === 'run') {
        slots.learn(session.workers);
        const now = performance.now();
        for (const p of moved ?? []) map.pulse(p, now);
        machines.render();
        renderResult(session, (run) => void again(run.scenario));
        cancelling.render();
        renderChrome();
        renderWave();
        renderLegend();
        renderGaugeTitle();
    }
    if (what === 'gauge') {
        timeline.drawGauge(session.gauge?.reach === gaugeOf(selected) ? session.gauge.data : null);
        renderGaugeTitle();
    }
    if (what === 'log') renderLog();
    redraw();
});

const canvas = byId<HTMLCanvasElement>('river');
const map = new RiverMap(canvas, () => calm.matches, redraw);
const timeline = new Timeline({
    seek: (s) => {
        playing = false;
        moveTo(s);
        renderChrome();
    },
    partition: (p) => {
        highlightPartition = p;
        redraw();
    },
});
const machines = new Machines(session, slotOf, (worker) => {
    highlightWorker = worker;
    redraw();
});
const cancelling = new CancelControl(session);
const form = new StartForm((id, scenario) => session.start(id, scenario));

function gaugeOf(reach: number): number {
    return reach < 0 ? -1 : session.river!.gauge[reach];
}

function onRiver(): void {
    const { river, run } = session;
    moveTo(0);
    hovered = -1;
    share = new Float32Array(river?.size ?? 0);
    playing = !calm.matches && run?.state !== 'DIVERGED';
    timeline.show(river, run?.scenario ?? null); // first, because its height decides how much is left for the map
    map.resize();
    map.show(river);
    select(river ? river.outlet : -1);
    renderWave();
    renderLegend();
    renderChrome();
    if (session.runId) history.replaceState(null, '', `#${encodeURIComponent(session.runId)}`);
}

function moveTo(s: number): void {
    step = s;
    session.step = Math.floor(s);
    timeline.moveTo(s);
    redraw();
}

function select(reach: number): void {
    selected = reach;
    const river = session.river;
    if (river && reach >= 0) {
        session.watchGauge(gaugeOf(reach));
        const size = river.size.toLocaleString('en-GB');
        const drained = formatNumber(river.drainage[reach]);
        canvas.setAttribute('aria-label', `River of ${size} reaches. Selected: reach ${river.id[reach]}, draining ${drained} square kilometres.`);
        reachInput.value = String(river.id[reach]);
        reachInput.setCustomValidity('');
    }
    renderGaugeTitle();
    redraw();
}

async function again(scenario: Parameters<Session['start']>[1]): Promise<void> {
    try {
        await session.start(freeName(session.runs ?? []), scenario);
    } catch (e) {
        session.note(`Could not start the run again: ${e instanceof Error ? e.message : e}.`);
    }
}

// --- Drawing

const owner = (p: number) => {
    const name = session.run?.parts[p]?.worker || '';
    return { name, slot: slotOf(name), alive: session.isAlive(name) };
};

const ownerless = (p: number) => session.run?.state === 'RUNNING' && !session.run.parts[p]?.done && !owner(p).alive;

function highlight(river: River): ReadonlySet<number> | null {
    if (highlightPartition >= 0) return new Set([highlightPartition]);
    if (!highlightWorker) return null;
    const mine = Array.from({ length: river.partitions }, (_, p) => p).filter((p) => session.run?.parts[p]?.worker === highlightWorker);
    return mine.length ? new Set(mine) : null;
}

const running = () => session.run?.state === 'RUNNING';

/** The step at which playing ends. A run that was cancelled or diverged gets no further than it got. */
function lastStep(): number {
    const { run, reach } = session;
    return run?.state === 'RUNNING' ? run.scenario.steps - 1 : Math.max(0, reach.farthest - 1);
}

let before = performance.now();
function frame(now: number): void {
    const elapsed = Math.min(500, now - before); // after a pause in the background, playback goes on where it was
    before = now;
    const { river, frames, ledger, run } = session;
    if (playing && run && river && map.ready) {
        const { steps } = run.scenario;
        const next = advance(step, elapsed, steps / PLAY_SECONDS, Math.max(0, session.reach.farthest - 1));
        if (next !== step) moveTo(next);
        if (next >= lastStep()) {
            playing = false;
            renderChrome();
        }
    }
    if (dirty) {
        dirty = false;
        if (river && frames && ledger) frames.shares(step, ledger.saved, share);
        const moving = map.draw({
            colourBy, share, owner, selected, hovered,
            computed: (p) => (ledger?.saved[p] ?? 0) > step,
            highlight: river ? highlight(river) : null,
        }, now);
        if (moving) dirty = true;
        renderClock();
    }
    requestAnimationFrame(frame);
}

function renderWave(): void {
    timeline.update(session.ledger, slotOf, ownerless);
}

/** What is missing from a run that has ended will stay missing. */
const yet = () => (running() ? ' yet' : '');

function renderClock(): void {
    const { run, gauge, reach } = session;
    let text = '';
    if (run?.state === 'RUNNING' || run?.state === 'CANCELLED') {
        const at = (s: number) => formatHours(hoursAt(s - 1, run.scenario.dtSeconds));
        text = reach.farthest === 0 ? `Nothing computed${yet()}`
            : reach.everywhere === 0 ? `Headwaters computed to ${at(reach.farthest)}, the outlet not${running() ? ' yet' : ' at all'}`
            : `Computed everywhere to ${at(reach.everywhere)}${reach.farthest > reach.everywhere ? `, farthest to ${at(reach.farthest)}` : ''}`;
        if (running() && playing && step >= reach.farthest - 1 && reach.farthest > 0) text += '. Waiting for more';
    } else if (session.ledger?.spans.some((spans) => spans[0]?.worker === null)) {
        text = 'Grey bars: computed before this page was watching';
    }
    setText(byId('reached'), text);
    const flow = gauge ? timeline.flowNow : null;
    const saved = session.river ? (session.ledger?.saved[session.river.partition[selected]] ?? 0) : 0;
    setText(gaugeNow, flow !== null ? `${formatNumber(flow)} m³/s now` : !gauge ? '' : saved > step ? 'not loaded yet' : `not computed${yet()}`);
}

function renderChrome(): void {
    const { runs, runId, freshness, lastAnswer, river, riverError, refusal, nodes } = session;
    const play = byId<HTMLButtonElement>('play');
    const end = lastStep();
    setText(play, playing ? 'Pause' : end > 0 && step >= end ? 'Play again' : 'Play');
    play.disabled = !river || end <= 0;

    const choice = byId<HTMLSelectElement>('run-select');
    const wanted = (runs ?? []).map((r) => `${r.id} ${r.state}`).join('\n');
    if (choice.dataset.shown !== wanted || choice.value !== runId) {
        choice.dataset.shown = wanted;
        choice.replaceChildren(...(runs ?? []).map((r) => h('option', { value: r.id, selected: r.id === runId }, `${r.id}, ${r.state.toLowerCase()}`)));
        if (!runs?.length) choice.append(h('option', { value: '' }, 'none yet'));
    }
    choice.disabled = !runs?.length;

    document.body.dataset.link = freshness;
    const unreachable = refusal ? `The server says: ${refusal}. Still trying.`
        : cluster ? 'Starting a cluster in your browser. On a slow connection this takes a moment.'
        : 'No coordinator answers at this address. Still trying.';
    const since = lastAnswer ? lastAnswer.toLocaleTimeString('en-GB') : '';
    const silent = freshness === 'late' || freshness === 'lost';
    const stuck = noMajority(nodes);
    setText(byId('link'), stuck ? `${silent && lastAnswer ? `No answer since ${since}. ` : ''}${stuck}`
        : !silent ? ''
        : !lastAnswer ? unreachable
        : freshness === 'late' ? `No answer since ${since}. A change of leader takes a second or two.`
        : `No answer since ${since}. This is what was known then. Still trying.`);

    const note = byId<HTMLElement>('map-note');
    const message = !runs ? (stuck || (freshness === 'lost' ? unreachable : 'Connecting…'))
        : !runs.length ? 'Nothing has been simulated yet. Start a run to see a river here.'
        : riverError ? `The river cannot be drawn: ${riverError}. The run itself goes on.`
        : !river ? 'Loading the river…' : '';
    setText(note, message);
    note.hidden = !message;
    byId('legend').toggleAttribute('hidden', !river);
}

function renderLegend(): void {
    const { river, ledger, run } = session;
    const box = byId<HTMLElement>('legend');
    if (!river || !run) return;
    const partial = !!ledger && Math.min(...ledger.saved) < run.scenario.steps;
    const thin = `Thin: not computed up to this time${yet()}${session.freshness === 'live' ? '' : ', or not loaded'}`;
    const missing = partial ? [h('p', {}, h('span', { class: 'thread' }), thin)] : [];
    if (colourBy === 'flow') {
        const every = run.scenario.gaugeEvery;
        box.replaceChildren(
            h('p', {}, '0', h('span', { class: 'bar' }), `100%: the reach's own highest flow${!partial ? '' : running() ? ' so far' : ' computed'}, at least ${LEAST_FULL_FLOW} m³/s per km²`),
            ...(every > 1 ? [h('p', {}, `One reach in ${every} is gauged; the others take the colour of the next gauge downstream`)] : []),
            ...missing,
        );
    } else {
        box.replaceChildren(
            h('p', {}, h('span', { class: 'cut' }), 'Flow passes from one partition to the next'),
            ...(slots.names.some((w) => slotOf(w) < 0) ? [h('p', {}, h('span', { class: 'dot' }), 'Seventh worker and later, told apart by name')] : []),
            ...(run.parts.some((_, p) => ownerless(p)) ? [h('p', {}, h('span', { class: 'dashes' }), 'No machine at the moment')] : []),
            ...missing,
        );
    }
}

// --- The selected reach

const reachInput = h('input', { type: 'number', id: 'reach-input', min: '0', step: '1', title: 'Type a number, or click a reach on the map' });
const gaugeDetail = h('span', { class: 'gauge-detail' });
const gaugeNow = h('span', { class: 'gauge-now' });
byId('gauge-title').append(h('label', { htmlFor: 'reach-input' }, 'Reach'), reachInput, gaugeDetail, gaugeNow);
reachInput.addEventListener('change', () => {
    const i = session.river?.indexOf.get(reachInput.valueAsNumber);
    reachInput.setCustomValidity(i === undefined ? 'There is no reach with this number' : '');
    if (!reachInput.reportValidity()) return;
    select(i!);
    map.reveal(i!);
});

function renderGaugeTitle(): void {
    const river = session.river;
    if (!river || selected < 0) {
        setText(gaugeDetail, '');
        return;
    }
    const p = river.partition[selected];
    const g = gaugeOf(selected);
    const who = owner(p);
    const did = { RUNNING: 'computed', COMPLETE: 'finished', DIVERGED: 'last held', CANCELLED: 'last held' }[session.run?.state ?? 'RUNNING'];
    const worker = who.alive ? `${did} by ${who.name}` : running() ? 'waiting for a machine' : 'never handed out';
    setText(gaugeDetail, [
        selected === river.outlet ? 'the outlet, ' : '',
        `drains ${formatNumber(river.drainage[selected])} km², partition ${p}, ${worker}`,
        g < 0 ? '. No gauge here or below' : g !== selected ? `. No gauge here: showing reach ${river.id[g]} downstream` : '',
    ].join(''));
}

function renderLog(): void {
    byId('log').replaceChildren(...session.log.map(({ at, text }) =>
        h('li', {}, h('time', { dateTime: at.toISOString() }, at.toLocaleTimeString('en-GB')), h('span', {}, text))));
}

// --- Input

let pressed = { x: 0, y: 0 };
canvas.addEventListener('pointerdown', (e) => {
    pressed = { x: e.clientX, y: e.clientY };
});
const mapTip = byId<HTMLElement>('map-tip');
const pickAt = (e: MouseEvent) => {
    const box = canvas.getBoundingClientRect();
    return map.pick(e.clientX - box.left, e.clientY - box.top);
};
canvas.addEventListener('click', (e) => {
    if (Math.hypot(e.clientX - pressed.x, e.clientY - pressed.y) > 6) return;
    const i = pickAt(e);
    if (i >= 0) select(i);
});
canvas.addEventListener('pointermove', (e) => {
    if (e.pointerType === 'touch') return;
    const i = e.buttons ? -1 : pickAt(e);
    if (i !== hovered) redraw();
    hovered = i;
    const { river, frames, ledger } = session;
    mapTip.hidden = i < 0;
    if (i < 0 || !river || !frames || !ledger) return;
    const g = river.gauge[i];
    const known = g >= 0 && step < ledger.saved[river.partition[g]];
    const flow = known ? frames.flow(g, step) : NaN;
    mapTip.replaceChildren(
        h('strong', {}, Number.isNaN(flow) ? `Not computed${yet()}` : `${formatNumber(flow)} m³/s`),
        h('div', {}, `Reach ${river.id[i]}, drains ${formatNumber(river.drainage[i])} km²`),
        h('div', {}, `Partition ${river.partition[i]}, ${owner(river.partition[i]).name || 'no machine'}`),
    );
    const box = canvas.getBoundingClientRect();
    placeTip(mapTip, e.clientX - box.left, e.clientY - box.top);
});
canvas.addEventListener('pointerleave', () => {
    hovered = -1;
    mapTip.hidden = true;
    redraw();
});
canvas.addEventListener('dblclick', (e) => {
    const box = canvas.getBoundingClientRect();
    map.zoomBy(2, e.clientX - box.left, e.clientY - box.top);
});
canvas.addEventListener('keydown', (e) => {
    const river = session.river;
    if (!river || e.ctrlKey || e.metaKey || e.altKey) return;
    const below = river.down[selected];
    const siblings = below >= 0 ? river.up[below]! : [selected];
    const beside = (by: number) => siblings[(siblings.indexOf(selected) + by + siblings.length) % siblings.length]!;
    const moves: Record<string, () => void> = {
        ArrowDown: () => below >= 0 && select(below),
        ArrowUp: () => river.up[selected]!.length > 0 && select(river.up[selected]![0]!),
        ArrowLeft: () => select(beside(-1)),
        ArrowRight: () => select(beside(1)),
        '+': () => map.zoomBy(1.5),
        '=': () => map.zoomBy(1.5),
        '-': () => map.zoomBy(1 / 1.5),
        '0': () => map.zoomToFit(),
    };
    const act = moves[e.key];
    if (!act) return;
    e.preventDefault();
    act();
    if (e.key.startsWith('Arrow')) map.reveal(selected);
});

byId('zoom-in').addEventListener('click', () => map.zoomBy(1.5));
byId('zoom-out').addEventListener('click', () => map.zoomBy(1 / 1.5));
byId('zoom-fit').addEventListener('click', () => map.zoomToFit());
byId('tables').addEventListener('click', () => openTables(session));
byId('new-run').addEventListener('click', () => form.open(session.runs ?? []));
byId<HTMLSelectElement>('run-select').addEventListener('change', (e) => {
    session.select((e.target as HTMLSelectElement).value);
    void session.poll();
});
byId('play').addEventListener('click', () => {
    playing = !playing;
    if (playing && step >= lastStep()) moveTo(0);
    renderChrome();
});
for (const radio of document.querySelectorAll<HTMLInputElement>('input[name=colour]')) {
    radio.addEventListener('change', () => {
        colourBy = radio.value as Scene['colourBy'];
        renderLegend();
        redraw();
    });
}
for (const radio of document.querySelectorAll<HTMLInputElement>('input[name=layout]')) {
    radio.addEventListener('change', () => (map.mode = radio.value as 'basin' | 'coordinates'));
}

function applyTheme(): void {
    colours = readColours();
    map.colours = colours;
    timeline.colours = colours;
    setText(byId('theme'), isDark() ? 'Light' : 'Dark');
}
watchTheme(applyTheme);
byId('theme').addEventListener('click', () => {
    toggleTheme();
    applyTheme();
});

new ResizeObserver(() => {
    map.resize();
    timeline.resize();
    redraw();
}).observe(canvas.parentElement!);

function fromHash(): string {
    try {
        return decodeURIComponent(location.hash.slice(1));
    } catch {
        return ''; // a % that stands for nothing names no run
    }
}
window.addEventListener('hashchange', () => session.select(fromHash()));

applyTheme();
renderChrome();
if (fromHash()) session.select(fromHash());
requestAnimationFrame(frame);
void session.watch();
setInterval(renderChrome, 1000); // so that silence is noticed even while a request hangs
