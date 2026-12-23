import { ramp } from './scales.ts';

export const FLOW_BINS = 24;
export const WORKER_SLOTS = 6;

export interface Colours {
    paper: string;
    ink: string;
    soft: string;
    faint: string;
    alarm: string;
    flow: string[];
    workers: string[];
    /** For workers beyond the six that colours can tell apart. */
    other: string;
}

/** The style sheet decides the colours. Canvas needs them as values. */
export function readColours(): Colours {
    const style = getComputedStyle(document.documentElement);
    const get = (name: string) => style.getPropertyValue(`--${name}`).trim();
    return {
        paper: get('paper'),
        ink: get('ink'),
        soft: get('soft'),
        faint: get('faint'),
        alarm: get('alarm'),
        flow: ramp([1, 2, 3, 4, 5].map((k) => get(`flow-${k}`)), FLOW_BINS),
        workers: Array.from({ length: WORKER_SLOTS }, (_, k) => get(`worker-${k + 1}`)),
        other: get('worker-other'),
    };
}

const dark = matchMedia('(prefers-color-scheme: dark)');
const KEY = 'freshet-theme';

export const isDark = () => (document.documentElement.dataset.theme ?? (dark.matches ? 'dark' : 'light')) === 'dark';

export function watchTheme(changed: () => void): void {
    const saved = localStorage.getItem(KEY);
    if (saved === 'light' || saved === 'dark') document.documentElement.dataset.theme = saved;
    dark.addEventListener('change', changed);
}

export function toggleTheme(): void {
    const theme = isDark() ? 'light' : 'dark';
    // Going back to what the system asks for also goes back to following it.
    if ((theme === 'dark') === dark.matches) {
        delete document.documentElement.dataset.theme;
        localStorage.removeItem(KEY);
    } else {
        document.documentElement.dataset.theme = theme;
        localStorage.setItem(KEY, theme);
    }
}
