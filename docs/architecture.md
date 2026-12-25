# Architecture

Freshet simulates how a storm moves through a river network, on a cluster of machines, and gives the same answer to the
last bit no matter which machines die on the way.

## The problem

A river network is a tree. Water in one reach depends on every reach above it and on nothing below it. Cut the tree into
connected pieces and each piece can run on a different machine, as long as it receives, step by step, the flow crossing
each cut from above. Upstream pieces run ahead; downstream pieces follow. The network's own shape is the pipeline.

That makes distribution easy and failure hard. A machine that dies takes its state with it, and its neighbours are at
different steps. The usual shortcuts (restart everything, or accept a slightly different answer) are not acceptable for a
forecast people act on.

## The one idea everything rests on

**Every computation is bit-for-bit reproducible.** Coefficients use `StrictMath`, sums run in a fixed order, and no result
depends on which machine, partition or attempt produced it. This turns the hard problems into easy ones:

- *Two workers think they own the same partition.* Harmless: they produce identical bytes.
- *A message is delivered twice.* Harmless, and checkable: the duplicate must match.
- *Did recovery work?* Compare the fingerprint with a plain single-threaded run. Equal or broken, nothing in between.

## Parts

| Module | What it is | Depends on |
|---|---|---|
| `runtime` | `Env` (clock, network, timers, randomness), `Journal` (durable log), the wire format | nothing |
| `hydro` | Rain to runoff to river flow, for one reach at a time; the single-threaded reference run | `runtime` |
| `raft` | Consensus: a log that a majority of coordinators agree on | `runtime` |
| `engine` | Partitioning, coordinators, workers, checkpoints, the boundary-flow protocol | `hydro`, `raft` |
| `node` | The real process: TCP, files, PostgreSQL, HTTP API, metrics | `engine` |
| `simkit` | A simulated world: virtual time, faulty network, faulty disks. Tests only | `runtime` |

`raft` and `engine` never touch a clock, socket, thread or file. They see only `Env` and `Journal`, so the exact code that
runs in production also runs inside the simulator.

## Control plane

Three or five coordinators replicate one small state machine through Raft: which runs exist, which worker owns each
partition, and which partitions are finished. Everything that changes quickly (who is alive, who holds what) stays in the
leader's memory, because a new leader can relearn it within a second.

Each assignment carries an **epoch** that rises by one whenever a partition changes hands. The leader proposes "partition 3
goes to worker 2 as epoch 5", which has no effect unless the current epoch is 4, so of two competing decisions only the
first counts. Workers follow the newest plan, ordered by the leader's term and its position in the log.

The first leader of a new cluster also gives it an **id**, a random number that goes through the log like every other decision.
Plans, heartbeats and the messages between workers carry it. If all coordinators lose their logs, the next cluster has another
id. A worker that sees it drops everything it holds, and the leader ignores what a worker reports under the old one. Terms and
run names begin anew in such a cluster and could not tell the two apart.

A worker counts as alive while its heartbeats arrive *and* they show that recent plans have reached it. One that can talk
but not hear would otherwise keep its partitions and never work on them. A wrong guess costs some work, never correctness.

## Data plane

Workers talk to each other directly. For each cut in the river:

1. The upstream worker keeps every outflow value it has produced until the downstream side has *durably* used it.
2. The downstream worker asks for the next step it lacks. Requests repeat until answered, so losing any message costs time
   and nothing else.
3. Each request also says how far the downstream partition is checkpointed, which lets the upstream side forget.
4. An upstream worker that gets too far ahead stops and waits, which bounds memory.

## Checkpoints

Every few steps a worker saves, in one database transaction, its reaches' state, the values downstream has not yet
durably used, and the hydrograph rows produced since the last checkpoint. Including the unused values is what allows any
two neighbours to die at the same time.

Rows are kept under the run's name together with a digest of its scenario. If the coordinators ever lose their log while the
database survives, a new run with an old name cannot continue from another scenario's checkpoints.

A replacement worker loads the last checkpoint and recomputes from there. If two workers save the same checkpoint, the
second must be identical to the first; a difference stops the run as *diverged* rather than hiding it.

## Changing versions

A coordinator keeps its data directory. A log without an id gets one from the first leader that knows of ids, and the runs in it
go on. There is no way back: an earlier version stops when it meets an id in its log. So stop all coordinators and start them
again with the new version, instead of replacing one after the other. Kubernetes does the latter unless told otherwise:
[deploy/README.md](../deploy/README.md#on-kubernetes-with-kind) has the commands.

Workers from before the id and coordinators that send it refuse each other's messages. Until the workers are new as well, no
run can finish, and then they go on from their checkpoints.

## Staying responsive

A node does all its thinking on one thread, and a node that is silent for 1.5 seconds is taken for dead. So nothing on that
thread may take long:

- A worker computes in turns of half a million reach-steps, counted over all its partitions together, and a turn can stop in
  the middle of a partition.
- Growing basins, building partitions, and packing and restoring checkpoints happen on a helper thread. If that work fails,
  the node ends. The alternative is a node that waits for ever and looks healthy.
- Everything proposed to Raft in one go shares one sync to disk.
- Sockets and HTTP have platform threads of their own. On Java 21 a stalled HTTP client can hold on to the thread under a
  virtual thread, and two such clients once silenced a coordinator with two processors.

## When a disk lies

The Raft log's records carry checksums, and each also says how much of the file had been synced before it was written. A bad
record at the end is what a crash leaves behind, and is cut off. A bad record that a later one vouches for means that the disk
lost something the node had confirmed, perhaps its vote. Then the node refuses to start and leaves the file alone. Damage to
the last batch of records cannot be told from a crash.
