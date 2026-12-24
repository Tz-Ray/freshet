import type { Fetch } from '../src/api.ts';
import { h } from '../src/dom.ts';
import type { Question } from './hub.worker.ts';

/** Starts a cluster inside the page. Gives something that answers like `fetch` would if the cluster were a server. */
export function startCluster(): Fetch {
    document.querySelector('.top')!.after(
        h('p', { class: 'in-browser' },
            'This cluster runs in your browser. Every worker is a thread of its own, and killing one really ends it. What it had not saved is lost, and the others go on from its last checkpoint. The coordinators are only imitated, and all is slowed down so that you can interfere. ',
            h('a', { href: 'https://github.com/Tz-Ray/freshet' }, 'The real one runs on separate machines')),
    );
    const hub = new Worker(new URL('./hub.worker.ts', import.meta.url), { type: 'module' });
    const waiting = new Map<number, (response: Response) => void>();
    let last = 0;
    hub.onmessage = ({ data }: MessageEvent<{ id: number; status: number; value: unknown }>) => {
        waiting.get(data.id)?.(Response.json(data.value, { status: data.status }));
        waiting.delete(data.id);
    };
    return (url, init) =>
        new Promise((resolve, reject) => {
            const id = ++last;
            waiting.set(id, resolve);
            init?.signal?.addEventListener('abort', () => {
                waiting.delete(id);
                reject(init.signal!.reason);
            });
            hub.postMessage({ id, method: init?.method ?? 'GET', url, body: String(init?.body ?? '') } satisfies Question);
        });
}
