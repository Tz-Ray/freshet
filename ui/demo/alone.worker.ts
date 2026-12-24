// The same scenario in one go, on one thread, without partitions, checkpoints or anybody to stop it.
import { generateBasin, simulate } from '../mock/basin.mjs';
import type { Scenario } from '../src/api.ts';
import { digest } from './digest.ts';

addEventListener('message', async ({ data: s }: MessageEvent<Scenario>) => {
    postMessage(await digest(simulate(generateBasin(s.seed, s.reaches), s.storm, s.steps, s.dtSeconds)));
});
