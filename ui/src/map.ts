import type { LayoutMessage, LayoutRequest } from './layout.worker.ts';
import { cuts, type River } from './network.ts';
import { binOf, lineWidth } from './scales.ts';
import { FLOW_BINS, WORKER_SLOTS, type Colours } from './theme.ts';

const WIDTHS = 12;
/** Colour bins: the flow scale, the worker slots, other workers, no living owner, not computed. */
const OTHER = WORKER_SLOTS;
const ORPHAN = WORKER_SLOTS + 1;
const PULSE_MILLIS = 1400;
const PAD = 26;

/** What the map shows. Everything indexed by partition except `share`, which is by reach. */
export interface Scene {
    colourBy: 'flow' | 'worker';
    /** Flow as a share of the reach's own peak, NaN where not computed yet. */
    share: Float32Array;
    /** Whether a partition has been computed up to the time shown. */
    computed: (partition: number) => boolean;
    owner: (partition: number) => { name: string; slot: number; alive: boolean };
    /** Partitions to bring forward, or null for all. */
    highlight: ReadonlySet<number> | null;
    selected: number;
    hovered: number;
}

export class RiverMap {
    readonly #canvas: HTMLCanvasElement;
    readonly #context: CanvasRenderingContext2D;
    readonly #calm: () => boolean;
    readonly #changed: () => void;
    #river: River | null = null;
    #worker: Worker | null = null;
    #colours!: Colours;
    #mode: 'basin' | 'coordinates' = 'basin';
    #basin: { x: Float32Array; y: Float32Array; portrait: boolean } | null = null;
    /** Width over height that the untangled layout was made for. */
    #madeFor = 1;
    #refit = 0;
    #width = 0;
    #height = 0;
    /** Where each reach is on the screen before zooming, and where it is going. */
    #x = new Float32Array(0);
    #y = new Float32Array(0);
    #toX = new Float32Array(0);
    #toY = new Float32Array(0);
    #settled = true;
    #placed = false;
    /** Eight numbers per reach: a Bezier curve from it to the reach below. */
    #curve = new Float32Array(0);
    #curveStale = true;
    #zoom = { k: 1, x: 0, y: 0 };
    #thickness = new Uint8Array(0);
    #cuts: number[] = [];
    #anchors: { partition: number; reach: number; size: number }[] = [];
    readonly #pulses = new Map<number, number>();

    /** @param calm whether to avoid movement the visitor did not ask for */
    constructor(canvas: HTMLCanvasElement, calm: () => boolean, changed: () => void) {
        this.#canvas = canvas;
        this.#context = canvas.getContext('2d')!;
        this.#calm = calm;
        this.#changed = changed;
        this.#listen();
    }

    set colours(c: Colours) {
        this.#colours = c;
        this.#changed();
    }

    get river(): River | null {
        return this.#river;
    }

    show(river: River | null): void {
        this.#worker?.terminate();
        this.#worker = null;
        this.#river = river;
        this.#basin = null;
        this.#placed = false;
        this.#pulses.clear();
        this.#zoom = { k: 1, x: 0, y: 0 };
        this.#changed();
        if (!river) return;
        const n = river.size;
        this.#x = new Float32Array(n);
        this.#y = new Float32Array(n);
        this.#toX = new Float32Array(n);
        this.#toY = new Float32Array(n);
        this.#curve = new Float32Array(n * 8);
        const largest = river.drainage[river.outlet];
        this.#thickness = Uint8Array.from(river.drainage, (d) => binOf(lineWidth(d, largest, 0, 0.9999), WIDTHS));
        this.#cuts = cuts(river);
        this.#layOut();
        this.#aim();
    }

    set mode(mode: 'basin' | 'coordinates') {
        this.#mode = mode;
        this.#zoom = { k: 1, x: 0, y: 0 };
        this.#aim();
    }

    resize(): void {
        const { width, height } = this.#canvas.getBoundingClientRect();
        const ratio = Math.min(2, devicePixelRatio || 1);
        this.#canvas.width = Math.round(width * ratio);
        this.#canvas.height = Math.round(height * ratio);
        this.#width = width;
        this.#height = height;
        clearTimeout(this.#refit);
        const change = Math.abs(Math.log(width / Math.max(1, height) / this.#madeFor));
        if (this.#river && change > 0.25) this.#refit = window.setTimeout(() => this.#layOut(), 250);
        this.#aim();
        this.#x.set(this.#toX);
        this.#y.set(this.#toY);
        this.#settled = true;
        this.#curveStale = true;
    }

    #layOut(): void {
        const river = this.#river!;
        this.#worker?.terminate();
        const worker = new Worker(new URL('./layout.worker.ts', import.meta.url), { type: 'module' });
        this.#worker = worker;
        const portrait = this.#height > 0.88 * this.#width;
        this.#madeFor = this.#width / Math.max(1, this.#height);
        const long = Math.max(this.#width, this.#height) - 2 * PAD;
        const short = Math.min(this.#width, this.#height) - 2 * PAD;
        const aspect = Math.max(1, Math.min(2.6, long / Math.max(1, short)));
        worker.onmessage = ({ data }: MessageEvent<LayoutMessage>) => {
            if (this.#worker !== worker) return;
            if (data.done) {
                worker.terminate();
                this.#worker = null;
            } else if (this.#calm()) {
                return;
            }
            this.#basin = { x: data.x, y: data.y, portrait };
            if (this.#mode === 'basin') this.#aim();
        };
        worker.postMessage({ tree: { down: river.down, order: river.order }, aspect } satisfies LayoutRequest);
    }

    /** Whether the river has a place on the screen yet. */
    get ready(): boolean {
        return this.#placed;
    }

    #aim(): void {
        const river = this.#river;
        if (!river || !this.#width) return;
        // Easting and northing, or the layout, turned so that water flows right on a wide map and down on a tall one.
        let from: (i: number) => [number, number];
        if (this.#mode === 'coordinates') {
            from = (i) => [river.x[i], -river.y[i]];
        } else if (this.#basin) {
            const { x, y, portrait } = this.#basin;
            from = portrait ? (i) => [y[i], x[i]] : (i) => [x[i], y[i]];
        } else {
            return;
        }
        let x0 = Infinity;
        let x1 = -Infinity;
        let y0 = Infinity;
        let y1 = -Infinity;
        for (let i = 0; i < river.size; i++) {
            const [x, y] = from(i);
            x0 = Math.min(x0, x);
            x1 = Math.max(x1, x);
            y0 = Math.min(y0, y);
            y1 = Math.max(y1, y);
        }
        const w = this.#width - 2 * PAD;
        const h = this.#height - 2 * PAD;
        const spanX = Math.max(x1 - x0, 1e-6);
        const spanY = Math.max(y1 - y0, 1e-6);
        const k = Math.min(w / spanX, h / spanY);
        // The untangled layout has no scale of its own, so it may stretch a little to fill the frame.
        const give = this.#mode === 'basin' ? 1.25 : 1;
        const kx = Math.min(w / spanX, k * give);
        const ky = Math.min(h / spanY, k * give);
        for (let i = 0; i < river.size; i++) {
            const [x, y] = from(i);
            this.#toX[i] = this.#width / 2 + (x - (x0 + x1) / 2) * kx;
            this.#toY[i] = this.#height / 2 + (y - (y0 + y1) / 2) * ky;
        }
        if (!this.#placed || this.#calm()) {
            this.#x.set(this.#toX);
            this.#y.set(this.#toY);
            this.#placed = true;
            this.#findAnchors();
        }
        this.#settled = false;
        this.#curveStale = true;
        this.#changed();
    }

    /** Moves reaches towards where they are going. Says whether another frame is needed. */
    #settle(): boolean {
        if (this.#settled) return false;
        let farthest = 0;
        for (let i = 0; i < this.#x.length; i++) {
            const dx = this.#toX[i] - this.#x[i];
            const dy = this.#toY[i] - this.#y[i];
            this.#x[i] += dx * 0.16;
            this.#y[i] += dy * 0.16;
            farthest = Math.max(farthest, Math.abs(dx), Math.abs(dy));
        }
        this.#curveStale = true;
        if (farthest < 0.3) {
            this.#x.set(this.#toX);
            this.#y.set(this.#toY);
            this.#settled = true;
        }
        this.#findAnchors();
        return !this.#settled;
    }

    /** For each partition, the reach to put its name on: the one nearest the middle of its larger streams. */
    #findAnchors(): void {
        const river = this.#river!;
        const sum = Array.from({ length: river.partitions }, () => ({ x: 0, y: 0, w: 0, size: 0 }));
        for (let i = 0; i < river.size; i++) {
            const s = sum[river.partition[i]]!;
            const w = Math.sqrt(river.drainage[i]);
            s.x += this.#x[i] * w;
            s.y += this.#y[i] * w;
            s.w += w;
            s.size++;
        }
        const best = sum.map(() => ({ reach: -1, score: Infinity }));
        for (let i = 0; i < river.size; i++) {
            const p = river.partition[i];
            const s = sum[p]!;
            const score = Math.hypot(this.#x[i] - s.x / s.w, this.#y[i] - s.y / s.w) - 6 * this.#thickness[i];
            if (score < best[p]!.score) best[p] = { reach: i, score };
        }
        this.#anchors = best
            .map(({ reach }, partition) => ({ partition, reach, size: sum[partition]!.size }))
            .filter((a) => a.reach >= 0)
            .sort((a, b) => b.size - a.size);
    }

    #trace(): void {
        if (!this.#curveStale) return;
        this.#curveStale = false;
        const river = this.#river!;
        const { k, x: tx, y: ty } = this.#zoom;
        const X = (i: number) => this.#x[i] * k + tx;
        const Y = (i: number) => this.#y[i] * k + ty;
        for (let i = 0; i < river.size; i++) {
            const d = river.down[i];
            const ax = X(i);
            const ay = Y(i);
            // The outlet leaves the picture in the direction it came from.
            const [ux, uy] = d < 0 ? this.#towards(i, X, Y) : [0, 0];
            const bx = d < 0 ? ax + ux * 14 : X(d);
            const by = d < 0 ? ay + uy * 14 : Y(d);
            const length = Math.hypot(bx - ax, by - ay) / 3;
            const [sx, sy] = this.#towards(i, X, Y);
            const [ex, ey] = d < 0 ? [ux, uy] : this.#towards(d, X, Y);
            const c = this.#curve;
            const at = i * 8;
            c[at] = ax;
            c[at + 1] = ay;
            c[at + 2] = ax + sx * length;
            c[at + 3] = ay + sy * length;
            c[at + 4] = bx - ex * length;
            c[at + 5] = by - ey * length;
            c[at + 6] = bx;
            c[at + 7] = by;
        }
    }

    /** Direction of flow at a reach: from its largest tributary to the reach below. Curves that share it join smoothly. */
    #towards(i: number, X: (i: number) => number, Y: (i: number) => number): [number, number] {
        const river = this.#river!;
        const from = river.up[i]![0] ?? i;
        const to = river.down[i] < 0 ? i : river.down[i];
        const dx = X(to) - X(from);
        const dy = Y(to) - Y(from);
        const length = Math.hypot(dx, dy) || 1;
        return [dx / length, dy / length];
    }

    pulse(partition: number, now: number): void {
        if (!this.#calm()) this.#pulses.set(partition, now);
    }

    #lineWidth(thickness: number): number {
        const thickest = Math.max(4.5, Math.min(11, Math.min(this.#width, this.#height) / 55));
        const t = thickness / (WIDTHS - 1);
        const crowd = Math.min(1, Math.sqrt(2500 / this.#river!.size));
        return (0.35 + 0.75 * crowd + (thickest - 1) * t) * Math.sqrt(this.#zoom.k);
    }

    /** Draws one frame. Says whether something is still moving. */
    draw(scene: Scene, now: number): boolean {
        const g = this.#context;
        const ratio = this.#canvas.width / Math.max(1, this.#width);
        g.setTransform(ratio, 0, 0, ratio, 0, 0);
        g.clearRect(0, 0, this.#width, this.#height);
        const river = this.#river;
        if (!river || !this.#placed) return false;
        let moving = this.#settle();
        this.#trace();
        g.lineCap = 'round';

        for (const [p, since] of this.#pulses) {
            const age = (now - since) / PULSE_MILLIS;
            if (age >= 1) {
                this.#pulses.delete(p);
                continue;
            }
            moving = true;
            const { slot } = scene.owner(p);
            g.strokeStyle = slot < 0 ? this.#colours.other : this.#colours.workers[slot]!;
            g.globalAlpha = 0.45 * (1 - age);
            g.lineWidth = 4 + 12 * Math.sqrt(age);
            g.beginPath();
            for (let i = 0; i < river.size; i++) if (river.partition[i] === p) this.#curveOf(i);
            g.stroke();
        }
        g.globalAlpha = 1;

        this.#drawReaches(scene);
        if (scene.colourBy === 'worker') this.#drawCuts();
        for (const i of [scene.hovered, scene.selected]) if (i >= 0) this.#drawMarker(i, i === scene.selected);
        this.#drawNames(scene);
        return moving;
    }

    #curveOf(i: number): void {
        const c = this.#curve;
        const at = i * 8;
        this.#context.moveTo(c[at], c[at + 1]);
        this.#context.bezierCurveTo(c[at + 2], c[at + 3], c[at + 4], c[at + 5], c[at + 6], c[at + 7]);
    }

    /** Reaches that look the same are stroked together, which is what keeps 10,000 of them smooth. */
    #drawReaches(scene: Scene): void {
        const river = this.#river!;
        const g = this.#context;
        const byWorker = scene.colourBy === 'worker';
        const bins = byWorker ? ORPHAN + 1 : FLOW_BINS;
        const owners = Array.from({ length: river.partitions }, (_, p) => {
            const o = scene.owner(p);
            return !o.alive ? ORPHAN : o.slot < 0 ? OTHER : o.slot;
        });
        const computed = owners.map((_, p) => scene.computed(p));
        const lit = owners.map((_, p) => !scene.highlight || scene.highlight.has(p));
        // Group = dimmed or not, computed or not, width, colour.
        const groups = 4 * WIDTHS * bins;
        const first = new Int32Array(groups).fill(-1);
        const next = new Int32Array(river.size);
        for (let i = 0; i < river.size; i++) {
            const p = river.partition[i];
            const share = scene.share[i];
            const known = byWorker ? computed[p]! : !Number.isNaN(share);
            const bin = byWorker ? owners[p]! : known ? binOf(share, bins) : 0;
            const group = (((lit[p] ? 2 : 0) + (known ? 1 : 0)) * WIDTHS + this.#thickness[i]) * bins + bin;
            next[i] = first[group];
            first[group] = i;
        }
        for (let group = 0; group < groups; group++) {
            if (first[group] < 0) continue;
            const bin = group % bins;
            const thickness = Math.floor(group / bins) % WIDTHS;
            const kind = Math.floor(group / bins / WIDTHS);
            const known = kind % 2 === 1;
            g.globalAlpha = kind < 2 ? 0.16 : 1;
            g.lineWidth = known ? this.#lineWidth(thickness) : 0.8;
            g.setLineDash(byWorker && bin === ORPHAN ? [3, 4] : []);
            g.strokeStyle = !byWorker
                ? known ? this.#colours.flow[bin]! : this.#colours.faint
                : bin === ORPHAN ? this.#colours.soft : bin === OTHER ? this.#colours.other : this.#colours.workers[bin]!;
            g.beginPath();
            for (let i = first[group]; i >= 0; i = next[i]) this.#curveOf(i);
            g.stroke();
        }
        g.globalAlpha = 1;
        g.setLineDash([]);
    }

    /** A short bar across the river wherever water passes from one partition to the next. */
    #drawCuts(): void {
        const g = this.#context;
        const c = this.#curve;
        for (const pass of [0, 1]) {
            g.strokeStyle = pass ? this.#colours.ink : this.#colours.paper;
            g.lineWidth = pass ? 1.5 : 4.5;
            g.beginPath();
            for (const i of this.#cuts) {
                const at = i * 8;
                const dx = c[at + 6] - c[at];
                const dy = c[at + 7] - c[at + 1];
                const length = Math.hypot(dx, dy) || 1;
                const half = this.#lineWidth(this.#thickness[i]) / 2 + 4;
                const mx = (c[at] + c[at + 6]) / 2;
                const my = (c[at + 1] + c[at + 7]) / 2;
                g.moveTo(mx - (dy / length) * half, my + (dx / length) * half);
                g.lineTo(mx + (dy / length) * half, my - (dx / length) * half);
            }
            g.stroke();
        }
    }

    #drawMarker(i: number, selected: boolean): void {
        const g = this.#context;
        const [x, y] = this.position(i);
        const r = Math.max(selected ? 6 : 4.5, this.#lineWidth(this.#thickness[i]) / 2 + 3);
        for (const pass of [0, 1]) {
            g.strokeStyle = pass ? this.#colours.ink : this.#colours.paper;
            g.lineWidth = pass ? 2 : 5;
            g.beginPath();
            g.arc(x, y, r, 0, 2 * Math.PI);
            g.stroke();
        }
    }

    #drawNames(scene: Scene): void {
        const g = this.#context;
        const river = this.#river!;
        const taken: [number, number, number, number][] = [];
        const name = (text: string, x: number, y: number, slot: number | null) => {
            const key = slot === null ? 0 : 13;
            const w = g.measureText(text).width + key;
            const left = Math.max(4, Math.min(this.#width - w - 4, x));
            const box: [number, number, number, number] = [left - 4, y - 11, left + w + 4, y + 11];
            if (box[1] < 0 || box[3] > this.#height) return;
            if (taken.some((t) => box[0] < t[2] && box[2] > t[0] && box[1] < t[3] && box[3] > t[1])) return;
            taken.push(box);
            g.lineJoin = 'round';
            g.lineWidth = 5;
            g.strokeStyle = this.#colours.paper;
            g.strokeText(text, left + key, y);
            if (slot !== null) {
                g.beginPath();
                g.arc(left + 4.5, y, 4.5, 0, 2 * Math.PI);
                g.lineWidth = 4;
                g.stroke();
                g.fillStyle = slot < 0 ? this.#colours.other : this.#colours.workers[slot]!;
                g.fill();
            }
            g.fillStyle = this.#colours.ink;
            g.fillText(text, left + key, y);
        };
        g.font = `600 12px ${getComputedStyle(this.#canvas).fontFamily}`;
        g.textBaseline = 'middle';
        const [ox, oy] = this.position(river.outlet);
        if (ox > 0 && ox < this.#width && oy > 0 && oy < this.#height) {
            if (this.#mode === 'basin' && this.#basin?.portrait) name('Outlet', ox + 14, oy, null);
            else name('Outlet', ox - 18, oy - 20, null);
        }
        if (scene.colourBy !== 'worker') return;
        for (const { partition, reach } of this.#anchors) {
            const [x, y] = this.position(reach);
            if (x < 0 || x > this.#width) continue;
            const { name: worker, slot, alive } = scene.owner(partition);
            if (alive) name(worker, x + 8, y, slot);
            else name('no machine', x + 8, y, null);
        }
    }

    /** The middle of a reach on the screen. */
    position(i: number): [number, number] {
        const c = this.#curve;
        const at = i * 8;
        return [
            (c[at] + 3 * c[at + 2] + 3 * c[at + 4] + c[at + 6]) / 8,
            (c[at + 1] + 3 * c[at + 3] + 3 * c[at + 5] + c[at + 7]) / 8,
        ];
    }

    /** The reach nearest to a point, if any is within reach of a fingertip. */
    pick(x: number, y: number): number {
        const river = this.#river;
        if (!river || !this.#placed) return -1;
        let best = -1;
        let least = 24 * 24;
        for (let i = 0; i < river.size; i++) {
            const [mx, my] = this.position(i);
            // A thick river is easier to hit than the brook beside it.
            const d = (mx - x) ** 2 + (my - y) ** 2 - 4 * this.#thickness[i] ** 2;
            if (d < least) {
                least = d;
                best = i;
            }
        }
        return best;
    }

    zoomBy(factor: number, x = this.#width / 2, y = this.#height / 2): void {
        const k = Math.max(1, Math.min(16, this.#zoom.k * factor));
        const f = k / this.#zoom.k;
        this.#moveTo(k, x - (x - this.#zoom.x) * f, y - (y - this.#zoom.y) * f);
    }

    zoomToFit(): void {
        this.#moveTo(1, 0, 0);
    }

    /** Pans just enough to bring a reach into view. */
    reveal(i: number): void {
        const [x, y] = this.position(i);
        const dx = Math.max(PAD - x, Math.min(0, this.#width - PAD - x));
        const dy = Math.max(PAD - y, Math.min(0, this.#height - PAD - y));
        if (dx || dy) this.#moveTo(this.#zoom.k, this.#zoom.x + dx, this.#zoom.y + dy);
    }

    #moveTo(k: number, x: number, y: number): void {
        const clamp = (v: number, size: number) => Math.max(size * (1 - k), Math.min(0, v));
        this.#zoom = { k, x: clamp(x, this.#width), y: clamp(y, this.#height) };
        this.#canvas.classList.toggle('zoomed', k > 1);
        this.#curveStale = true;
        this.#changed();
    }

    #listen(): void {
        const canvas = this.#canvas;
        const pointers = new Map<number, { x: number; y: number }>();
        const at = (e: MouseEvent) => {
            const box = canvas.getBoundingClientRect();
            return { x: e.clientX - box.left, y: e.clientY - box.top };
        };
        canvas.addEventListener('wheel', (e) => {
            // A page that scrolls keeps its wheel, unless the visitor zooms on purpose.
            if (document.documentElement.scrollHeight > innerHeight + 1 && !e.ctrlKey) return;
            e.preventDefault();
            const { x, y } = at(e);
            this.zoomBy(Math.exp(-e.deltaY * (e.deltaMode ? 0.05 : 0.0015)), x, y);
        }, { passive: false });
        canvas.addEventListener('pointerdown', (e) => {
            pointers.set(e.pointerId, at(e));
            canvas.setPointerCapture(e.pointerId);
        });
        canvas.addEventListener('pointermove', (e) => {
            const before = pointers.get(e.pointerId);
            if (!before) return;
            const now = at(e);
            if (pointers.size === 2) {
                const other = [...pointers].find(([id]) => id !== e.pointerId)![1];
                const factor = Math.hypot(now.x - other.x, now.y - other.y) / Math.max(1, Math.hypot(before.x - other.x, before.y - other.y));
                this.zoomBy(factor, other.x, other.y);
            } else {
                this.#moveTo(this.#zoom.k, this.#zoom.x + now.x - before.x, this.#zoom.y + now.y - before.y);
            }
            pointers.set(e.pointerId, now);
        });
        for (const type of ['pointerup', 'pointercancel'] as const) {
            canvas.addEventListener(type, (e) => pointers.delete(e.pointerId));
        }
    }
}
