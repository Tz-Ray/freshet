# HTTP API and configuration

Every coordinator answers every request; one that is not the leader passes it on. JSON everywhere. Errors are
`{"error": "..."}` with a fitting status. `503` means that there is no leader at the moment, or no database: send the same
request again after a short pause.

There is no authentication: run it on a private network. Every `POST` must have `Content-Type: application/json`, which
keeps web pages from other sites from sending one through a browser on that network.

| Request | Answer |
|---|---|
| `POST /api/runs` | `202 {"id"}`. Body below. Repeating a request with the same `id` and scenario is harmless; a different scenario is `409` |
| `POST /api/runs/{id}/cancel` | `200 {"id"}`. Gives up on the run; what is saved stays readable. A run that has ended stays as it is. The `id` stays taken |
| `GET /api/runs` | `[{"id","state","partitions","partitionsDone","progress","steps","reaches"}]`, `progress` from 0 to 1 |
| `GET /api/runs/{id}` | `{"id","state","scenario","fingerprint","progress","parts":[{"worker","epoch","savedSteps","done"}]}` |
| `GET /api/runs/{id}/network` | `{"reaches":[{"id","downstream","x","y","drainageKm2","partition","gauge"}]}`. Up to 20,000 reaches. `downstream` is -1 at the outlet |
| `GET /api/runs/{id}/gauges/{reach}` | `{"reach","dtSeconds","firstStep","flows":[...]}`, saved so far, m3/s |
| `GET /api/runs/{id}/frames?from=0&to=96&stride=4` | `{"steps":[...],"gauges":[...],"flows":[[...]]}`, one row per step in `steps`, one column per gauge; `null` where not saved yet. `to` itself is left out. At most 200,000 values |
| `GET /api/runs/{id}/peaks?limit=20` | `[{"reach","peakFlow","peakStep","volume","rank"}]`, largest first, finished partitions only |
| `GET /api/cluster` | `{"self","leader","term","coordinators":[...],"workers":[{"id","partitions"}]}`, `workers` being those the leader has heard from lately. Without a leader this still answers, with `"leader":null` and no workers. In `dev` mode also `"killable":[{"id","running"}]` |
| `GET /metrics` | Prometheus text. Also on workers |
| `GET /healthz`, `GET /readyz` | `200` if the event loop turns; `200` if it also knows a leader (coordinator) or has a plan (worker) |

`state` is `RUNNING`, `COMPLETE`, `CANCELLED` or `DIVERGED`. `fingerprint` is 16 hex digits covering every flow at every step. It equals
what `freshet reference` prints for the same scenario, or something is wrong.

```json
{
  "id": "demo", "seed": 7, "reaches": 2000, "gaugeEvery": 1, "steps": 480, "dtSeconds": 900,
  "partitions": 12, "checkpointEvery": 24,
  "storm": {"depthMm": 110, "centreX": 0, "centreY": 0, "radiusKm": 40, "speedKmh": 20, "headingDeg": 45}
}
```

All fields have defaults; `{}` is a valid body and gets a generated `id`. An `id` is 1 to 64 letters, digits, dots, dashes or
underscores, starting with a letter or digit. A `seed` lies between -9007199254740991 and 9007199254740991, the whole numbers
that a browser does not round. A partition without an owner has `"worker": null`.

A scenario that is too large is refused with `400` and a hint what to change. The limits are 256 MiB in one checkpoint, 500
million hydrograph values, and the memory of one worker, because the last one left has to compute everything alone. That
memory is an estimate: the whole basin, the state of every reach, the flow between partitions, and the checkpoints on their
way to the database may take two thirds of the heap in `FRESHET_WORKER_HEAP_MIB`. By default that is enough for about 180,000
reaches with the other settings above, or for 10,000 with steps of 10 seconds. Short steps are what makes state large, because
a reach remembers its runoff step by step. With thousands of partitions and a long `checkpointEvery`, most of the memory goes to
the flow between them: up to four intervals of it on both sides of each cut, and once more in the checkpoint. Each run is looked
at by itself, so several large ones at once can still be too much.

A coordinator also has to grow the basin once to count its partitions, and refuses more than one reach for every 600 bytes of
its own heap.

## Commands

`java -jar freshet.jar <command>`

- `coordinator`, `worker`: one node, configured by environment variables.
- `dev [--workers 4] [--port 8080] [--speed 4000]`: a whole cluster in one process, results in memory. It listens on
  localhost only. It also accepts
  `POST /api/chaos/{node}/kill` and `/restart`, so failures can be tried from the browser. The speed, in reach-steps per
  second for each worker, is held down so that there is time to watch.
- `reference [scenario.json]`: computes the scenario on one thread and prints its fingerprint.

| Variable | Meaning |
|---|---|
| `FRESHET_ID` | This node's name, unique in the cluster |
| `FRESHET_COORDINATORS` | `name=host:port:httpPort`, comma separated, the same everywhere |
| `FRESHET_LISTEN_PORT` | Port for other nodes, default 7000 |
| `FRESHET_HTTP_PORT` | Port for HTTP, default 8080 |
| `FRESHET_ADVERTISE` | Workers: `host:port` where others reach this node. Default: own host name and listen port |
| `FRESHET_DATA_DIR` | Coordinators: directory for the Raft log, default `./data` |
| `FRESHET_WORKER_HEAP_MIB` | Coordinators: heap of the smallest worker, in MiB. Default 768, which is what the image gives a worker in a container with 1 GiB. Raise it, on all coordinators, when the workers have more |
| `FRESHET_DB_URL`, `FRESHET_DB_USER`, `FRESHET_DB_PASSWORD` | PostgreSQL over JDBC. The user is `freshet` unless given. `FRESHET_DB_PASSWORD_FILE` reads the password from a file |
| `FRESHET_UI_DIR` | Coordinators: directory of static files to serve at `/`. Default: the copy inside the jar, if any |

## Metrics

`freshet_raft_leader` (0 or 1), `freshet_raft_term`, `freshet_workers_live`, `freshet_runs{state}`,
`freshet_partitions_held`, `freshet_reach_steps_total`, `freshet_checkpoints_total`, `freshet_checkpoint_bytes_total`,
`freshet_partitions_resumed_total`, `freshet_partitions_diverged_total`, `freshet_messages_total{direction}`,
`freshet_messages_dropped_total`, plus the usual `jvm_*` and `process_*`.
