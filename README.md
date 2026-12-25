# Freshet

**[Kill some machines in your browser](https://tz-ray.github.io/freshet/)**

Freshet computes how a storm moves through a river network, on a cluster of machines that are allowed to fail. Kill any
of them, at any moment, and the answer comes out the same **to the last bit** as a plain loop on one thread.

A *freshet* is the flood of a river from heavy rain or melted snow.

## Try it

Needs Java 21 and Node 24.

```
(cd ui && npm ci && npm run build)
./mvnw package -DskipTests
java -jar node/target/freshet.jar dev
```

![The live map just after worker-1 was killed: its three pieces of the river network have gone to the other machines](docs/images/map.png)

Open http://localhost:8080, start a storm, and kill machines while it runs. When the run ends, compare its fingerprint
with the one-thread answer:

```
java -jar node/target/freshet.jar reference
```

That demo keeps a whole cluster in one process. The [page on the web](https://tz-ray.github.io/freshet/) is a smaller one:
its workers are threads of your browser, and [no Raft runs there](ui/README.md#the-published-page). [deploy/](deploy/README.md) runs real containers with PostgreSQL,
Prometheus and Grafana, on Docker Compose or Kubernetes, and has Terraform for AWS.

## How it works

A river network is a tree, so it can be cut into connected pieces that run on different machines. Each piece needs only the
flow that crosses the cuts from above. Three coordinators agree through Raft on who computes what; workers send flow
straight to each other and save checkpoints to PostgreSQL.

The computation is bit-for-bit reproducible, and everything else leans on that. Two workers that both think they own a
piece produce identical bytes. A message that arrives twice can be checked against itself. "Did recovery work?" is a
comparison of two 64-bit numbers.

- [docs/architecture.md](docs/architecture.md): the parts and the reasons
- [docs/protocol.md](docs/protocol.md): how pieces exchange flow and recover, in eight rules
- [docs/api.md](docs/api.md): HTTP API, commands and settings

## How it is checked

| Check | What it covers | Result |
|---|---|---|
| Simulation | The production code for Raft and the engine, in a simulated world: messages are lost, repeated, delayed and reordered, writes that were not synced vanish, and nodes crash all the time, even in the middle of a disk call. A failing run can be replayed from its seed | 5,000 floods, 130,527 crashes, no wrong answer, none stuck |
| Sabotage | The same tests against deliberately broken disks and stores, to see that they notice | Noticed |
| Linearizability | Every client-visible history of the Raft log | 5,000 runs, 113,314 crashes, no violation |
| Journal | Every bit of a log file flipped, one at a time, and every way to cut it short | Repaired after a crash, refused after damage |
| Proof | A model of the recovery protocol in Lean 4: values are always right, nothing needed is lost, a run can always finish | [Checked by Lean's kernel](proof/README.md) |
| Real processes | `kill -9` on workers and leaders, with real sockets, files and PostgreSQL | [e2e/cluster.py](e2e/cluster.py); fingerprints equal |
| Hydrology | Published textbook examples and closed-form solutions; water in equals water out to one part in 10<sup>9</sup> | Pass |

The numbers in the rows on simulation and linearizability are those of the seeds 100000 to 104999. This runs them again:

```sh
./mvnw -pl raft,engine -am test -Dfreshet.seeds=5000 -Dfreshet.firstSeed=100000
```

The simulator found three ways for a run to hang that reading the code had not. Later, careful readings found several that
the simulator could not see, because its world was kinder than the real one. Both lists are on the
[protocol page](docs/protocol.md#mistakes-the-simulator-found). The proof shows that the fixes for the first three are
necessary.

## What it is not

- **Not a flood forecast.** The river basins are generated, not surveyed. The methods are standard ones (NRCS curve number
  and unit hydrograph, Muskingum-Cunge routing), and nothing here is calibrated against a real river.
- **Not safe on an open network.** Nodes trust each other and the API has no login.
- **Not proved as code.** The proof is about a model that was written by reading the Java. Nothing checks that they agree.
- The Terraform configuration is validated and tested as a plan. It has never been applied.

## Also here

| Directory | |
|---|---|
| [civil/](civil/README.md) | A stormwater detention basin designed in an Excel workbook, in live formulas, checked cell by cell against an independent calculation |
| [forecast/](forecast/README.md) | A neural network that computes the flow of real rivers from weather, on USGS and Daymet data, against simple baselines |

## Tests

```
./mvnw verify                      # unit tests, simulations, and a small cluster on sockets and PostgreSQL
./mvnw verify -Dfreshet.seeds=4000 # the long simulation
e2e/cluster.py kill                # separate processes; needs PostgreSQL's initdb and pg_ctl
proof/check.sh                     # needs Lean
```

MIT license.
