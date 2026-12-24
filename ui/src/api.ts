/** The HTTP API as described in docs/api.md. */

export type RunState = 'RUNNING' | 'COMPLETE' | 'DIVERGED' | 'CANCELLED';

export interface Storm {
    depthMm: number;
    centreX: number;
    centreY: number;
    radiusKm: number;
    speedKmh: number;
    headingDeg: number;
}

export interface Scenario {
    seed: number;
    reaches: number;
    gaugeEvery: number;
    steps: number;
    dtSeconds: number;
    partitions: number;
    checkpointEvery: number;
    storm: Storm;
}

export interface RunSummary {
    id: string;
    state: RunState;
    partitions: number;
    partitionsDone: number;
    progress: number;
    steps: number;
    reaches: number;
}

export interface Part {
    worker: string | null;
    epoch: number;
    savedSteps: number;
    done: boolean;
}

export interface RunDetail {
    id: string;
    state: RunState;
    scenario: Scenario;
    fingerprint: string | null;
    /** What one thread got for the same scenario. Only the cluster inside the published page works that out. */
    reference?: string;
    progress: number;
    parts: Part[];
}

export interface ReachJson {
    id: number;
    downstream: number | null;
    x: number;
    y: number;
    drainageKm2: number;
    partition: number;
    gauge: boolean;
}

export interface GaugeJson {
    reach: number;
    dtSeconds: number;
    firstStep: number;
    flows: (number | null)[];
}

export interface FramesJson {
    steps: number[];
    gauges: number[];
    flows: (number | null)[][];
}

export interface Cluster {
    self: string;
    /** Null while there is none. */
    leader: string | null;
    term: number;
    coordinators: string[];
    /** Those the leader has heard from lately; without a leader, none. */
    workers: { id: string; partitions: number }[];
    /** Every node, dead ones included, where nodes can be killed from the browser. Absent elsewhere. */
    killable?: { id: string; running: boolean }[];
}

/** An answer that is not a success. `status` is 0 when there was no answer at all. */
export class ApiError extends Error {
    readonly status: number;

    constructor(status: number, message: string) {
        super(message);
        this.name = 'ApiError';
        this.status = status;
    }

    /** Whether asking again later may help. A leader change answers 5xx, or not at all, for a moment. */
    get temporary(): boolean {
        return this.status === 0 || this.status >= 500;
    }
}

export type Fetch = (url: string, init?: RequestInit) => Promise<Response>;

export class Api {
    readonly #base: string;
    readonly #fetch: Fetch;
    readonly #timeout: number;

    constructor(base = '', fetcher: Fetch = (url, init) => fetch(url, init), timeoutMillis = 4000) {
        this.#base = base;
        this.#fetch = fetcher;
        this.#timeout = timeoutMillis;
    }

    runs(): Promise<RunSummary[]> {
        return this.#json('api/runs');
    }

    run(id: string): Promise<RunDetail> {
        return this.#json(`api/runs/${encodeURIComponent(id)}`);
    }

    async network(id: string): Promise<ReachJson[]> {
        return (await this.#json<{ reaches: ReachJson[] }>(`api/runs/${encodeURIComponent(id)}/network`, 30_000)).reaches;
    }

    gauge(id: string, reach: number): Promise<GaugeJson> {
        return this.#json(`api/runs/${encodeURIComponent(id)}/gauges/${reach}`, 15_000);
    }

    frames(id: string, from: number, to: number, stride: number): Promise<FramesJson> {
        return this.#json(`api/runs/${encodeURIComponent(id)}/frames?from=${from}&to=${to}&stride=${stride}`, 30_000);
    }

    async cluster(): Promise<Cluster> {
        const c = await this.#json<Cluster & { workers: { id: string; partitions: number | number[] }[] }>('api/cluster');
        const count = (p: number | number[]) => (Array.isArray(p) ? p.length : p);
        return { ...c, workers: c.workers.map((w) => ({ id: w.id, partitions: count(w.partitions) })) };
    }

    /**
     * Starts a run. The caller chooses the id, because repeating a request with the same id is harmless: when the answer
     * is lost, or the leader has just died, this simply asks again.
     */
    async start(id: string, scenario: Scenario, attempts = 8, pauseMillis = 500): Promise<void> {
        await this.#post('api/runs', { id, ...scenario }, attempts, pauseMillis);
    }

    /** Cancels a run. One that has already ended stays as it is, so repeating this is harmless too. */
    async cancel(id: string, attempts = 8, pauseMillis = 500): Promise<void> {
        await this.#post(`api/runs/${encodeURIComponent(id)}/cancel`, {}, attempts, pauseMillis);
    }

    async chaos(node: string, action: 'kill' | 'restart'): Promise<void> {
        await this.#post(`api/chaos/${encodeURIComponent(node)}/${action}`, {});
    }

    /** The server refuses a POST that does not say it is JSON, even an empty one. */
    async #post(path: string, body: object, attempts = 1, pauseMillis = 0): Promise<void> {
        const init = { method: 'POST', body: JSON.stringify(body), headers: { 'Content-Type': 'application/json' } };
        for (let left = attempts - 1; ; left--) {
            try {
                await this.#request(path, init);
                return;
            } catch (e) {
                if (left <= 0 || !(e instanceof ApiError) || !e.temporary) throw e;
                await new Promise((resolve) => setTimeout(resolve, pauseMillis));
            }
        }
    }

    async #json<T>(path: string, timeout = this.#timeout): Promise<T> {
        const response = await this.#request(path, {}, timeout);
        try {
            return (await response.json()) as T;
        } catch {
            throw new ApiError(0, `${path} did not answer with JSON`);
        }
    }

    async #request(path: string, init: RequestInit, timeout = this.#timeout): Promise<Response> {
        let response: Response;
        try {
            response = await this.#fetch(this.#base + path, { ...init, signal: AbortSignal.timeout(timeout) });
        } catch (e) {
            throw new ApiError(0, e instanceof Error && e.name === 'TimeoutError' ? 'no answer in time' : 'no answer');
        }
        if (response.ok) return response;
        let message = `${response.status} ${response.statusText}`.trim();
        try {
            const { error } = (await response.json()) as { error?: unknown };
            if (typeof error === 'string' && error) message = error;
        } catch {
            // Not JSON. The status has to do.
        }
        throw new ApiError(response.status, message);
    }
}
