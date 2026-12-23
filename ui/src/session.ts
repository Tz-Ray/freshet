import { Api, ApiError, type Cluster, type GaugeJson, type RunDetail, type RunSummary, type Scenario } from './api.ts';
import { describeChanges, type Snapshot } from './events.ts';
import { Frames } from './frames.ts';
import { Ledger } from './ledger.ts';
import { buildRiver, type River } from './network.ts';
import { isRunning, killableWorkers, NO_NODES, type Nodes, nodesOf, withRunning } from './nodes.ts';
import { byName } from './scales.ts';
import { freshness, type Freshness } from './time.ts';

export interface Happening {
    at: Date;
    text: string;
}

type Change = 'cluster' | 'run' | 'river' | 'flow' | 'gauge' | 'log';

const MOST_COMPARED = 12;

/** Everything the page knows about the server, kept fresh by polling. */
export class Session {
    readonly api: Api;
    runs: RunSummary[] | null = null;
    cluster: Cluster | null = null;
    runId = '';
    run: RunDetail | null = null;
    river: River | null = null;
    /** Why there is no river to draw, if that is so. */
    riverError = '';
    frames: Frames | null = null;
    ledger: Ledger | null = null;
    gauge: { reach: number; data: GaugeJson } | null = null;
    nodes: Nodes = NO_NODES;
    readonly workersSeen = new Set<string>();
    readonly log: Happening[] = [];
    /** Other finished runs, to compare fingerprints with. */
    readonly finished = new Map<string, RunDetail>();
    /** The step the page shows, so that flow near it is loaded first. */
    step = 0;

    readonly #since = Date.now();
    #lastAnswer: number | null = null;
    /** When something was last killed, restarted or cancelled from here. */
    #actedAt = 0;
    /** What the server said instead of an answer, or '' if it said nothing. */
    refusal = '';
    #snapshot: Snapshot | null = null;
    #workersListed = false;
    #wantedGauge = -1;
    #gaugeSteps = -1;
    #loadingRiver = false;
    #loadingFlow = false;
    #loadingGauge = false;
    readonly #changed: (what: Change, moved?: number[]) => void;

    constructor(api: Api, changed: (what: Change, moved?: number[]) => void) {
        this.api = api;
        this.#changed = changed;
    }

    get freshness(): Freshness {
        return freshness(this.#lastAnswer, this.#since, Date.now());
    }

    get lastAnswer(): Date | null {
        return this.#lastAnswer === null ? null : new Date(this.#lastAnswer);
    }

    /** Polls for as long as the page is open. */
    async watch(): Promise<never> {
        for (;;) {
            await this.poll();
            const busy = this.run?.state === 'RUNNING' || this.freshness !== 'live';
            await new Promise((resolve) => setTimeout(resolve, document.hidden ? 4000 : busy ? 400 : 1200));
        }
    }

    async poll(): Promise<void> {
        const id = this.runId;
        const askedAt = performance.now();
        const [runs, cluster, run] = await Promise.allSettled([
            this.api.runs(),
            this.api.cluster(),
            id ? this.api.run(id) : Promise.resolve(null),
        ]);
        // An answer to a question asked before the last kill or cancellation would undo it for a moment.
        const current = askedAt >= this.#actedAt;
        if (cluster.status === 'fulfilled' && current) {
            // Only a leader knows the workers. Without one, those it last named are the best guess.
            const { leader, workers } = cluster.value;
            this.cluster = { ...cluster.value, workers: leader ? workers : (this.cluster?.workers ?? []) };
            this.nodes = nodesOf(cluster.value);
        }
        if (runs.status === 'fulfilled' && current) this.runs = runs.value;
        if (runs.status === 'fulfilled' && cluster.status === 'fulfilled' && run.status === 'fulfilled') {
            this.#lastAnswer = Date.now();
        }
        const failed = [cluster, runs].find((r) => r.status === 'rejected')?.reason;
        this.refusal = failed instanceof ApiError && failed.status ? failed.message : '';
        if (id === this.runId) {
            if (run.status === 'fulfilled' && run.value && current) this.#onRun(run.value);
            else if (run.status === 'rejected' && run.reason instanceof ApiError && run.reason.status === 404) this.select('');
        }
        this.#narrate();
        if (!this.runId && this.runs?.length) {
            this.select((this.runs.find((r) => r.state === 'RUNNING') ?? this.runs.at(-1)!).id);
            void this.poll();
        }
        this.#changed('cluster');
        void this.#loadRiver();
        void this.loadFlow();
        void this.#loadGauge();
        void this.#loadFinished();
    }

    select(id: string): void {
        if (id === this.runId) return;
        this.runId = id;
        this.run = null;
        this.river = null;
        this.riverError = '';
        this.frames = null;
        this.ledger = null;
        this.gauge = null;
        this.#wantedGauge = -1;
        this.#gaugeSteps = -1;
        this.step = 0;
        this.#changed('river');
        this.#changed('run');
    }

    /** Steps up to which at least one partition, and every partition, is saved. */
    get reach(): { farthest: number; everywhere: number } {
        const saved = this.ledger?.saved;
        return saved?.length ? { farthest: Math.max(...saved), everywhere: Math.min(...saved) } : { farthest: 0, everywhere: 0 };
    }

    isAlive(worker: string | null): boolean {
        if (!worker) return false;
        if (this.run?.state !== 'RUNNING') return true;
        return isRunning(this.nodes, worker) !== false && !!this.cluster?.workers.some((w) => w.id === worker);
    }

    watchGauge(reach: number): void {
        if (reach === this.#wantedGauge) return;
        this.#wantedGauge = reach;
        this.#gaugeSteps = -1;
        this.gauge = null;
        void this.#loadGauge();
        this.#changed('gauge');
    }

    async start(id: string, scenario: Scenario): Promise<void> {
        await this.api.start(id, scenario);
        this.select(id);
        await this.poll();
    }

    async cancel(id: string): Promise<void> {
        await this.api.cancel(id);
        this.#actedAt = performance.now();
        await this.poll();
    }

    /** Every worker there is or was, as far as this page knows. */
    get workers(): string[] {
        const names = [...this.workersSeen, ...(this.cluster?.workers.map((w) => w.id) ?? []), ...killableWorkers(this.nodes)];
        return [...new Set(names)].sort(byName);
    }

    async kill(id: string): Promise<void> {
        await this.api.chaos(id, 'kill');
        if (this.cluster?.leader === id) this.cluster = { ...this.cluster, leader: null };
        this.#acted(id, false, `You killed ${id}.`);
    }

    async restart(id: string): Promise<void> {
        await this.api.chaos(id, 'restart');
        this.#acted(id, true, `You restarted ${id}.`);
    }

    #acted(id: string, running: boolean, text: string): void {
        this.#actedAt = performance.now();
        this.nodes = withRunning(this.nodes, id, running);
        this.note(text);
        this.#changed('cluster');
    }

    note(text: string): void {
        this.log.unshift({ at: new Date(), text });
        this.log.length = Math.min(this.log.length, 60);
        this.#changed('log');
    }

    #onRun(run: RunDetail): void {
        const parts = Math.max(run.parts.length, this.river?.partitions ?? 0);
        if (!this.ledger || this.ledger.saved.length < parts) this.ledger = new Ledger(parts);
        this.run = run;
        const moved = this.ledger.observe(run.parts, run.scenario.steps);
        for (const p of run.parts) if (p.worker) this.workersSeen.add(p.worker);
        this.#changed('run', moved);
    }

    #narrate(): void {
        if (!this.cluster) return;
        const now: Snapshot = {
            leader: this.cluster.leader,
            term: this.cluster.term,
            workers: this.cluster.workers.map((w) => w.id),
            run: this.run?.id ?? '',
            state: this.run?.state ?? null,
            parts: this.run?.parts ?? [],
            saved: this.ledger?.saved.slice() ?? [],
        };
        const before = this.#snapshot;
        // A new leader takes a moment to hear from its workers. An empty list then means "not known yet", not "all dead".
        if (before && before.leader !== now.leader && !now.workers.length) now.workers = before.workers;
        // A page opened while there is no leader learns of the workers later. That is no news about them.
        if (before && !this.#workersListed) before.workers = now.workers;
        if (now.workers.length) this.#workersListed = true;
        if (before) for (const text of describeChanges(before, now, this.workersSeen)) this.note(text);
        for (const w of now.workers) this.workersSeen.add(w);
        this.#snapshot = now;
    }

    async #loadRiver(): Promise<void> {
        const run = this.run;
        if (this.#loadingRiver || this.river || this.riverError || !run) return;
        this.#loadingRiver = true;
        try {
            const river = buildRiver(await this.api.network(run.id));
            if (this.runId === run.id) {
                this.river = river;
                this.frames = new Frames(river, run.scenario.steps);
                this.#changed('river');
                void this.loadFlow();
            }
        } catch (e) {
            if (this.runId === run.id && !(e instanceof ApiError && e.temporary)) {
                this.riverError = e instanceof Error ? e.message : String(e);
                this.#changed('river');
            }
        } finally {
            this.#loadingRiver = false;
        }
    }

    async loadFlow(): Promise<void> {
        if (this.#loadingFlow) return;
        this.#loadingFlow = true;
        try {
            for (;;) {
                const { frames, ledger, runId } = this;
                const request = frames && ledger ? frames.next(ledger.saved, this.step) : null;
                if (!frames || !request) return;
                const answer = await this.api.frames(runId, request.from, request.to, request.stride);
                frames.store(request, answer);
                if (frames === this.frames) this.#changed('flow');
                await new Promise((resolve) => setTimeout(resolve, this.run?.state === 'RUNNING' ? 150 : 0));
            }
        } catch {
            // The next poll tries again.
        } finally {
            this.#loadingFlow = false;
        }
    }

    async #loadGauge(): Promise<void> {
        const { river, ledger, runId } = this;
        const reach = this.#wantedGauge;
        if (this.#loadingGauge || !river || !ledger || reach < 0) return;
        const steps = ledger.saved[river.partition[reach]] ?? 0;
        if (steps === this.#gaugeSteps) return;
        this.#loadingGauge = true;
        try {
            const data = await this.api.gauge(runId, river.id[reach]);
            if (this.runId === runId && this.#wantedGauge === reach) {
                this.gauge = { reach, data };
                this.#gaugeSteps = steps;
                this.#changed('gauge');
            }
        } catch {
            // The next poll tries again.
        } finally {
            this.#loadingGauge = false;
        }
        if (reach !== this.#wantedGauge) void this.#loadGauge();
    }

    async #loadFinished(): Promise<void> {
        if (this.run?.state !== 'COMPLETE') return;
        this.finished.set(this.run.id, this.run);
        const next = this.runs
            ?.filter((r) => r.state === 'COMPLETE')
            .slice(-MOST_COMPARED)
            .find((r) => !this.finished.has(r.id));
        if (!next) return;
        try {
            this.finished.set(next.id, await this.api.run(next.id));
            this.#changed('run');
        } catch {
            // The next poll tries again.
        }
    }
}
