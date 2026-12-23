/** Channel width grows with roughly the square root of the area drained (Leopold and Maddock), and so do the lines. */
export function lineWidth(drainage: number, largest: number, thinnest: number, thickest: number): number {
    return thinnest + (thickest - thinnest) * Math.sqrt(Math.max(0, drainage) / Math.max(largest, 1e-9));
}

/** Which of `bins` equal steps a share from 0 to 1 falls in. */
export function binOf(share: number, bins: number): number {
    return Math.max(0, Math.min(bins - 1, Math.floor(share * bins)));
}

/** Round values from 0 to at least `max`, about `count` of them. */
export function ticks(max: number, count: number): number[] {
    if (!(max > 0)) return [0, 1];
    const rough = max / count;
    const power = 10 ** Math.floor(Math.log10(rough));
    const step = ([1, 2, 5].find((m) => m * power >= rough) ?? 10) * power;
    const n = Math.ceil(max / step - 1e-9);
    return Array.from({ length: n + 1 }, (_, i) => Number((i * step).toPrecision(12)));
}

/** Three significant digits, or whole numbers above 100. */
export function formatNumber(v: number): string {
    if (v === 0) return '0';
    if (Math.abs(v) < 0.01) return '<0.01';
    const digits = Math.max(0, 2 - Math.floor(Math.log10(Math.abs(v))));
    return v.toLocaleString('en-GB', { maximumFractionDigits: digits });
}

type Rgb = [number, number, number];

const toLinear = (c: number) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
const toSrgb = (c: number) => (c <= 0.0031308 ? 12.92 * c : 1.055 * c ** (1 / 2.4) - 0.055);

export function parseHex(hex: string): Rgb {
    const m = /^#([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})$/i.exec(hex.trim());
    if (!m) throw new Error(`not a colour: ${hex}`);
    return [1, 2, 3].map((k) => parseInt(m[k]!, 16) / 255) as Rgb;
}

export function toOklab(hex: string): Rgb {
    const [r, g, b] = parseHex(hex).map(toLinear) as Rgb;
    const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
    const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
    const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
    return [
        0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
    ];
}

function fromOklab([L, a, b]: Rgb): string {
    const l = (L + 0.3963377774 * a + 0.2158037573 * b) ** 3;
    const m = (L - 0.1055613458 * a - 0.0638541728 * b) ** 3;
    const s = (L - 0.0894841775 * a - 1.291485548 * b) ** 3;
    const rgb = [
        4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
    ];
    return `#${rgb.map((c) => Math.round(255 * toSrgb(Math.max(0, Math.min(1, c)))).toString(16).padStart(2, '0')).join('')}`;
}

/** `count` colours evenly spread along the given stops, mixed in OKLab so that equal steps look equal. */
export function ramp(stops: readonly string[], count: number): string[] {
    const lab = stops.map(toOklab);
    return Array.from({ length: count }, (_, i) => {
        const at = (i / Math.max(1, count - 1)) * (lab.length - 1);
        const k = Math.min(lab.length - 2, Math.floor(at));
        return fromOklab(lab[k]!.map((v, c) => v + (lab[k + 1]![c]! - v) * (at - k)) as Rgb);
    });
}

/**
 * Gives each worker a colour slot in the order they are first seen, and never takes it back: a worker that dies and
 * returns keeps its colour. Beyond `slots` workers the answer is -1, a neutral colour; names tell those apart.
 */
export class Slots {
    readonly #slots: number;
    readonly #known = new Map<string, number>();

    constructor(slots: number) {
        this.#slots = slots;
    }

    learn(names: Iterable<string>): void {
        for (const name of [...names].sort(byName)) {
            if (!this.#known.has(name)) this.#known.set(name, this.#known.size);
        }
    }

    of(name: string): number {
        const k = this.#known.get(name) ?? -1;
        return k < this.#slots ? k : -1;
    }

    get names(): string[] {
        return [...this.#known.keys()].sort(byName);
    }
}

const collator = new Intl.Collator('en', { numeric: true });
export const byName = (a: string, b: string) => collator.compare(a, b);
