import { createLayout, type Tree } from './layout.ts';

export interface LayoutRequest {
    tree: Tree;
    aspect: number;
}

export interface LayoutMessage {
    x: Float32Array;
    y: Float32Array;
    done: boolean;
}

self.onmessage = ({ data }: MessageEvent<LayoutRequest>) => {
    const layout = createLayout(data.tree, data.aspect);
    const send = (done: boolean) =>
        self.postMessage({ x: Float32Array.from(layout.x), y: Float32Array.from(layout.y), done } satisfies LayoutMessage);
    send(false);
    for (;;) {
        const until = performance.now() + 60;
        let done = false;
        while (!done && performance.now() < until) done = layout.step(2);
        send(done);
        if (done) return;
    }
};
