# freshet, browser interface

One page that shows a run while the cluster computes it, and lets you stop machines to see that the result stays the same.

- **The river.** Line width is the area drained. Colour is either the flow, as a share of each reach's own highest flow,
  or the machine that computes the reach. The generated coordinates make tributaries cross, so the page has a layout of
  its own ("Untangled"); "By coordinates" shows the original.
- **Progress.** One bar per partition, headwaters at the top, coloured by the machine that computed each stretch. It shares
  its time axis with the slider above it and the hydrograph of the selected reach below it.
- **Machines.** Coordinators and workers. Where the cluster allows it, which is in `freshet dev`, each can be killed and
  restarted.
- **The result.** The fingerprint of a finished run, compared with other runs of the same scenario. A diverged run is
  announced across the whole page. A run can be cancelled while it goes on, after a second question; what it had saved can
  still be looked at, but it has no fingerprint and is compared with nothing.

It is plain TypeScript without a framework and has no runtime dependencies. Nothing is loaded from other sites.

## Commands

Node 24 or later. Run `npm ci` first.

| Command | What it does |
|---|---|
| `npm run build` | Checks types and writes static files to `dist/`. They work from any path |
| `npm run mock` | A pretend cluster at http://localhost:8080, which also serves `dist/` |
| `npm run dev` | The page with live reload. Passes `/api` on to `FRESHET_API`, by default http://localhost:8080: the mock or a real `freshet dev` |
| `npm test` | Unit tests |
| `npm run build:demo` | The [published page](https://tz-ray.github.io/freshet/), with a cluster inside, to `dist-demo/` |
| `npm run smoke` | Plays a whole story in a headless Chromium against the mock: kills, recovery, equal fingerprints, a cancelled run. Needs a build. `CHROME` names the browser, `SMOKE_URL` tests a real `freshet dev` instead |

## The mock

`mock/server.mjs` answers what [docs/api.md](../docs/api.md) describes, with Node alone. It ports the basin, the
partitioning and the flood physics from the Java modules, computes the whole run at once in a thread, and then reveals it
at the pace at which workers would. Killed workers lose what they had not saved, others take over from the last
checkpoint, and without a majority of coordinators runs answer 503. So the page meets the same situations as with the real
cluster. The flows are the Java program's but for their last bits, which `test/basin.test.ts` checks with a recorded
series. The fingerprints are not the ones `freshet reference` prints. Like the real server it refuses a POST without
`Content-Type: application/json`.

It takes `PORT`, `MOCK_RATE`, `MOCK_WORKERS`, `MOCK_CHAOS=0` (machines cannot be killed) and `MOCK_DEMO=0` (starts without
a run). A run whose name contains `diverge` diverges half way.

`MOCK_PAGE` names another folder to serve instead of `../dist/`.

## The published page

It needs no server, because it brings a cluster along ([demo/](demo/)). Every worker is a thread of the browser that computes
its partitions step by step, gets the inflow from the ones upstream, and hands in a checkpoint every few steps. Killing it
ends the thread. Whoever takes over has only the last checkpoint. Another thread computes the same scenario alone, and the
page compares the two fingerprints. `test/piece.test.ts` does the same with hundreds of forgetful machines.

Those fingerprints cannot be compared with the Java program's. The flows are the same but for their last bits, because
JavaScript lets a browser round `Math.exp` and `**` in its own way, and the digits come from another digest. The page says so
under a finished run. It takes at most 20,000 reaches, 200 partitions and 10 million flows.

What it leaves out is the hard part of the Java program: there is no Raft here. Which coordinator leads is played by
`mock/cluster.mjs`, which the mock uses as well, flows pass through one thread that also stands in for the database, and
everything is slowed down so that a run takes about half a minute. The page that is built into the Java program contains
none of this.

## Where things are

`src/session.ts` polls the API and holds what the page knows. `src/main.ts` connects it to the parts of the page:
`map.ts`, `timeline.ts`, `machines.ts`, `result.ts`, `form.ts` and `tables.ts`. The rest is logic without a browser, and
that is what the unit tests cover. `layout.ts` untangles the river, in a worker thread.
