import type { GaugeJson, Scenario } from './api.ts';
import { byId, h, placeTip, setText, svg } from './dom.ts';
import type { Ledger } from './ledger.ts';
import { partitionsUpstreamFirst, type River } from './network.ts';
import { formatNumber, ticks } from './scales.ts';
import type { Colours } from './theme.ts';
import { formatHours, hourTicks, hoursAt, stepAt } from './time.ts';

const GAUGE_HEIGHT = 116;
const AXIS = 20;
const TOP = 20;

export interface TimelineEvents {
    seek(step: number): void;
    /** The pointer is on a partition's row, or has left (-1). */
    partition(p: number): void;
}

/** Everything that shares the time axis: the slider, the progress of each partition, and one hydrograph. */
export class Timeline {
    readonly #slider = byId<HTMLInputElement>('slider');
    readonly #wave = byId<HTMLCanvasElement>('wave');
    readonly #waveTip = byId<HTMLElement>('wave-tip');
    readonly #gauge = byId<SVGSVGElement>('gauge');
    readonly #gaugeTip = byId<HTMLElement>('gauge-tip');
    readonly #yAxis = byId<HTMLElement>('y-axis');
    readonly #playhead = byId<HTMLElement>('playhead');
    readonly #clock = byId<HTMLElement>('clock');
    #colours!: Colours;
    #scenario: Scenario | null = null;
    #rows: number[] = [];
    #width = 0;
    #step = 0;
    #data: GaugeJson | null = null;
    #ledger: Ledger | null = null;
    #slotOf: (worker: string | null) => number = () => -1;
    #ownerless: (p: number) => boolean = () => false;
    #dot: SVGElement | null = null;
    #yMax = 1;

    constructor(events: TimelineEvents) {
        this.#slider.addEventListener('input', () => events.seek(Number(this.#slider.value)));
        const seek = (e: MouseEvent) => events.seek(this.#stepAt(e));
        this.#wave.addEventListener('click', seek);
        this.#gauge.addEventListener('click', seek);
        this.#wave.addEventListener('pointermove', (e) => {
            const box = this.#wave.getBoundingClientRect();
            const row = Math.floor(((e.clientY - box.top) / box.height) * this.#rows.length);
            const p = this.#rows[Math.max(0, Math.min(this.#rows.length - 1, row))];
            if (p === undefined) return;
            events.partition(p);
            this.#waveTip.replaceChildren(...this.#describeRow(p));
            placeTip(this.#waveTip, e.clientX - box.left, e.clientY - box.top);
        });
        this.#wave.addEventListener('pointerleave', () => {
            this.#waveTip.hidden = true;
            events.partition(-1);
        });
        this.#gauge.addEventListener('pointermove', (e) => this.#point(e));
        this.#gauge.addEventListener('pointerleave', () => {
            this.#gaugeTip.hidden = true;
            this.#gauge.querySelector('.hairline')?.remove();
        });
    }

    set colours(c: Colours) {
        this.#colours = c;
        this.drawWave();
    }

    show(river: River | null, scenario: Scenario | null): void {
        this.#scenario = scenario;
        this.#rows = river ? partitionsUpstreamFirst(river) : [];
        this.#slider.max = String(Math.max(1, (scenario?.steps ?? 2) - 1));
        this.#slider.disabled = !scenario;
        this.#data = null;
        this.resize();
    }

    resize(): void {
        this.#width = this.#slider.parentElement!.getBoundingClientRect().width;
        const height = Math.max(20, Math.min(108, this.#rows.length * 9));
        const ratio = Math.min(2, devicePixelRatio || 1);
        this.#wave.style.height = `${height}px`;
        this.#wave.width = Math.round(this.#width * ratio);
        this.#wave.height = Math.round(height * ratio);
        this.#gauge.setAttribute('viewBox', `0 0 ${this.#width} ${GAUGE_HEIGHT + AXIS}`);
        this.#gauge.style.height = `${GAUGE_HEIGHT + AXIS}px`;
        this.drawWave();
        this.drawGauge(this.#data);
        this.moveTo(this.#step);
    }

    get #last(): number {
        return Math.max(1, (this.#scenario?.steps ?? 2) - 1);
    }

    #x(step: number): number {
        return (Math.max(0, Math.min(this.#last, step)) / this.#last) * this.#width;
    }

    #stepAt(e: MouseEvent): number {
        const box = this.#wave.getBoundingClientRect();
        return Math.round(Math.max(0, Math.min(1, (e.clientX - box.left) / box.width)) * this.#last);
    }

    moveTo(step: number): void {
        this.#step = step;
        const whole = Math.round(step);
        const dt = this.#scenario?.dtSeconds ?? 900;
        const time = formatHours(hoursAt(whole, dt));
        if (this.#slider.value !== String(whole)) this.#slider.value = String(whole);
        this.#slider.setAttribute('aria-valuetext', `${time} after the storm begins`);
        this.#playhead.style.setProperty('--x', `${this.#x(step)}px`);
        this.#playhead.hidden = !this.#scenario;
        setText(this.#clock, this.#scenario ? time : '');
        const flow = this.flowNow;
        this.#dot?.setAttribute('visibility', flow === null ? 'hidden' : 'visible');
        if (flow !== null) {
            this.#dot?.setAttribute('cx', String(this.#x(whole)));
            this.#dot?.setAttribute('cy', String(this.#y(flow)));
        }
    }

    get flowNow(): number | null {
        return this.#data?.flows[Math.round(this.#step) - this.#data.firstStep] ?? null;
    }

    update(ledger: Ledger | null, slotOf: (worker: string | null) => number, ownerless: (p: number) => boolean): void {
        this.#ledger = ledger;
        this.#slotOf = slotOf;
        this.#ownerless = ownerless;
        this.drawWave();
    }

    drawWave(): void {
        const g = this.#wave.getContext('2d')!;
        const ratio = this.#wave.width / Math.max(1, this.#width);
        const height = this.#wave.height / ratio;
        g.setTransform(ratio, 0, 0, ratio, 0, 0);
        g.clearRect(0, 0, this.#width, height);
        const ledger = this.#ledger;
        if (!ledger || !this.#rows.length || !this.#colours) return;
        const pitch = height / this.#rows.length;
        const gap = pitch >= 6 ? 2 : pitch >= 3 ? 1 : 0;
        this.#rows.forEach((p, row) => {
            const y = row * pitch;
            const thick = pitch - gap;
            g.globalAlpha = 0.3;
            g.fillStyle = this.#colours.faint;
            g.fillRect(0, y, this.#width, thick);
            g.globalAlpha = 1;
            const saved = ledger.saved[p];
            const spans = ledger.spans[p]!;
            spans.forEach((span, k) => {
                const from = this.#x(span.from) + (k ? 1 : 0);
                const to = this.#x(Math.min(saved, spans[k + 1]?.from ?? saved));
                if (to <= from) return;
                const slot = this.#slotOf(span.worker);
                g.fillStyle = slot < 0 ? this.#colours.other : this.#colours.workers[slot]!;
                g.fillRect(from, y, to - from, thick);
            });
            if (this.#ownerless(p)) {
                // Nobody works on this partition at the moment.
                g.strokeStyle = this.#colours.ink;
                g.lineWidth = 1;
                g.setLineDash([3, 3]);
                g.beginPath();
                g.moveTo(this.#x(saved) + 3, y + thick / 2);
                g.lineTo(this.#width, y + thick / 2);
                g.stroke();
                g.setLineDash([]);
            }
        });
        const { length } = this.#rows;
        const done = this.#rows.filter((p) => ledger.saved[p] >= (this.#scenario?.steps ?? Infinity)).length;
        this.#wave.setAttribute('aria-label', `Progress of ${length} partitions through time, upstream first. ${done} finished. The Tables button lists them.`);
    }

    #describeRow(p: number): Node[] {
        const saved = this.#ledger?.saved[p] ?? 0;
        const spans = this.#ledger?.spans[p] ?? [];
        const out: Node[] = [h('strong', {}, `Partition ${p}`)];
        out.push(h('div', {}, `Saved ${saved} of ${this.#scenario?.steps ?? 0} steps`));
        spans.forEach((s, k) => {
            const end = spans[k + 1]?.from;
            const range = end === undefined ? (s.from ? `from step ${s.from}` : '') : `steps ${s.from} to ${end}`;
            out.push(h('div', {}, `${s.worker ?? 'Not seen by this page'}${range ? `, ${range}` : ''}`));
        });
        if (this.#ownerless(p)) out.push(h('div', {}, 'Waiting for another machine'));
        return out;
    }

    #y(flow: number): number {
        return TOP + (1 - flow / this.#yMax) * (GAUGE_HEIGHT - TOP);
    }

    drawGauge(data: GaugeJson | null): void {
        this.#data = data;
        this.#gauge.replaceChildren();
        this.#gauge.setAttribute('aria-label', 'Flow through time at the selected reach. No flow so far.');
        this.#dot = null;
        this.#yAxis.replaceChildren();
        const scenario = this.#scenario;
        if (!scenario || !this.#width) return;
        const flows = data?.flows ?? [];
        const first = data?.firstStep ?? 0;
        let peak = -1;
        flows.forEach((f, i) => {
            if (f !== null && (peak < 0 || f > flows[peak]!)) peak = i;
        });
        const highest = peak < 0 ? 0 : flows[peak]!;
        const marks = ticks(Math.max(highest, 0.1), 3);
        this.#yMax = marks.at(-1)!;
        const add = (e: SVGElement) => this.#gauge.append(e);
        for (const m of highest > 0 ? marks : [0]) {
            const y = this.#y(m);
            add(svg('line', { x1: 0, x2: this.#width, y1: y, y2: y, class: m ? 'grid' : 'base' }));
            const label = h('span', {}, m === this.#yMax ? `${formatNumber(m)} m³/s` : formatNumber(m));
            label.style.top = `${y}px`;
            this.#yAxis.append(label);
        }
        const total = hoursAt(this.#last, scenario.dtSeconds);
        for (const hour of hourTicks(total, Math.max(2, Math.floor(this.#width / 62)))) {
            if (hour === 0) continue;
            const x = this.#x(stepAt(hour, scenario.dtSeconds));
            add(svg('line', { x1: x, x2: x, y1: GAUGE_HEIGHT, y2: GAUGE_HEIGHT + 4, class: 'base' }));
            const anchor = x > this.#width - 16 ? 'end' : 'middle';
            add(svg('text', { x, y: GAUGE_HEIGHT + 16, 'text-anchor': anchor }, `${hour} h`));
        }
        if (highest <= 0) return;
        const points = thin(flows, first, this.#width);
        const line = points.map(([s, f], i) => `${i ? 'L' : 'M'}${this.#x(s).toFixed(1)} ${this.#y(f).toFixed(1)}`).join('');
        const end = this.#x(points.at(-1)![0]).toFixed(1);
        add(svg('path', { d: `${line}L${end} ${GAUGE_HEIGHT}L${this.#x(first).toFixed(1)} ${GAUGE_HEIGHT}Z`, class: 'wash' }));
        add(svg('path', { d: line, class: 'flow' }));
        const px = this.#x(first + peak);
        const right = px < this.#width * 0.6;
        const whole = first + flows.length >= scenario.steps;
        const text = `${whole ? 'Peak' : 'Highest computed'} ${formatNumber(highest)} m³/s at ${formatHours(hoursAt(first + peak, scenario.dtSeconds))}`;
        add(svg('text', { x: px + (right ? 4 : -4), y: this.#y(highest) - 6, 'text-anchor': right ? 'start' : 'end', class: 'peak' }, text));
        this.#dot = svg('circle', { r: 4.5, class: 'now' });
        add(this.#dot);
        this.#gauge.setAttribute('aria-label', `Flow through time at the selected reach. ${text}.`);
        this.moveTo(this.#step);
    }

    #point(e: PointerEvent): void {
        const data = this.#data;
        const step = this.#stepAt(e);
        const flow = data?.flows[step - data.firstStep] ?? null;
        this.#gauge.querySelector('.hairline')?.remove();
        const x = this.#x(step);
        this.#gauge.prepend(svg('line', { x1: x, x2: x, y1: TOP, y2: GAUGE_HEIGHT, class: 'hairline' }));
        this.#gaugeTip.replaceChildren(
            h('strong', {}, flow === null ? 'Not computed yet' : `${formatNumber(flow)} m³/s`),
            h('div', {}, formatHours(hoursAt(step, this.#scenario?.dtSeconds ?? 900))),
        );
        placeTip(this.#gaugeTip, x, e.clientY - this.#gauge.getBoundingClientRect().top);
    }
}

/** Keeps the lowest and highest flow of every pixel, so that long series stay quick to draw and no peak is lost. */
export function thin(flows: readonly (number | null)[], first: number, width: number): [number, number][] {
    const points = flows.flatMap((f, i): [number, number][] => (f === null ? [] : [[first + i, f]]));
    const per = Math.floor(points.length / Math.max(1, width));
    if (per <= 2) return points;
    const out: [number, number][] = [];
    for (let i = 0; i < points.length; i += per) {
        const slice = points.slice(i, i + per);
        const low = slice.reduce((a, b) => (b[1] < a[1] ? b : a));
        const high = slice.reduce((a, b) => (b[1] > a[1] ? b : a));
        out.push(...(low === high ? [low] : low[0] < high[0] ? [low, high] : [high, low]));
    }
    return out;
}
