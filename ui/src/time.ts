/** Step `s` ends `(s + 1) * dt` after the storm begins, and flows are values at the end of a step. */
export function hoursAt(step: number, dtSeconds: number): number {
    return ((step + 1) * dtSeconds) / 3600;
}

export function stepAt(hours: number, dtSeconds: number): number {
    return (hours * 3600) / dtSeconds - 1;
}

export function formatHours(hours: number): string {
    const minutes = Math.round(hours * 60);
    const h = Math.floor(minutes / 60);
    const m = minutes % 60;
    if (h === 0) return `${m} min`;
    return m === 0 ? `${h} h` : `${h} h ${m} min`;
}

const HOUR_STEPS = [0.25, 0.5, 1, 2, 3, 6, 12, 24, 48, 72, 120, 240];

/** Round hours to mark on an axis that ends at `total` hours, at most `most` of them besides zero. */
export function hourTicks(total: number, most: number): number[] {
    let step = HOUR_STEPS.find((s) => total / s <= most);
    if (step === undefined) {
        step = 240;
        while (total / step > most) step *= 2;
    }
    return Array.from({ length: Math.floor(total / step + 1e-9) + 1 }, (_, i) => i * step!);
}

/** Moves the playhead on, never past `limit`. */
export function advance(step: number, elapsedMillis: number, stepsPerSecond: number, limit: number): number {
    return Math.min(Math.max(step, limit), step + (elapsedMillis / 1000) * stepsPerSecond);
}

/** How well the page knows the cluster right now. */
export type Freshness = 'waiting' | 'live' | 'late' | 'lost';

/**
 * A leader change leaves requests unanswered for a second or two, so short silences go unmentioned.
 *
 * @param lastAnswer when the last answer arrived, or null if none has
 */
export function freshness(lastAnswer: number | null, since: number, now: number): Freshness {
    if (lastAnswer === null) return now - since < 3000 ? 'waiting' : 'lost';
    const silence = now - lastAnswer;
    return silence < 2500 ? 'live' : silence < 10_000 ? 'late' : 'lost';
}
