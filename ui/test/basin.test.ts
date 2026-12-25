import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { generateBasin, simulate } from '../mock/basin.mjs';
import { DEFAULTS } from '../src/scenario.ts';

const { seed, reaches, storm } = DEFAULTS;

// What `freshet dev` answered for reach 0 of the default scenario, by the length of a step in seconds. `ScenarioJsonTest` checks
// that the Java program still computes this.
const java = JSON.parse(readFileSync(new URL('outlet.json', import.meta.url), 'utf8')) as Record<string, number[]>;

for (const [dt, outlet] of Object.entries(java))
    test(`with steps of ${dt} s the river carries what it does in the Java program`, () => {
        const flows = simulate(generateBasin(seed, reaches), storm, outlet.length, Number(dt));
        outlet.forEach((flow, s) => assert.ok(Math.abs(flows[s]! - flow) <= 1e-9 * Math.max(1, flow), `step ${s}: ${flows[s]}, not ${flow}`));
    });
