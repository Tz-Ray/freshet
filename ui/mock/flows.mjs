// Computes a run's flows off the main thread, so that the mock keeps answering meanwhile.
import { createHash } from 'node:crypto';
import { parentPort, workerData } from 'node:worker_threads';
import { generateBasin, simulate } from './basin.mjs';

const { seed, reaches, steps, dtSeconds, storm } = workerData;
const flows = simulate(generateBasin(seed, reaches, 1), storm, steps, dtSeconds);
const fingerprint = createHash('sha256').update(new Uint8Array(flows.buffer)).digest('hex').slice(0, 16);
parentPort.postMessage({ flows, fingerprint }, [flows.buffer]);
