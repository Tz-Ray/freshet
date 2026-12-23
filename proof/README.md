# A proof of the recovery protocol

`docs/protocol.md` describes how partitions exchange flow and survive failures. Here the protocol is written down as a
transition system in [Lean 4](https://lean-lang.org), and its properties are proved for every state the system can
reach: any finite tree of partitions, any number of steps, any deterministic computation, and any interleaving of
steps, saves, sends, losses, duplicates, reorderings, delays, crashes and take-overs, with any number of owners per
partition at once.

**The proof is about this model, not about the Java code.** The model was written by reading `Worker.java` and
`PartitionTask.java`, and nothing checks that the two agree. A slip in the Java code, or in reading it, is
outside what is proved. The simulator in `simkit` tests the code itself; the two complement each other.

## What is proved

The correct answer is that of the sequential computation: one state for the whole river, one step after another, no
messages and no failures (`Scenario.state` and `Scenario.value`). `loop_right` shows that this is what a plain loop
over the partitions computes.

**1. No value is ever wrong.** `safety`: in every reachable state, every value in an inbox, an outbox, a message or
the carry of a checkpoint, and every state of an owner or a checkpoint, is the one the sequential computation gives.
Hence:

| Name | In words |
|---|---|
| `checkpoints_agree` | Two checkpoints of the same partition and step have the same state, whoever made them |
| `finished_right`, `finished_as_loop` | A finished partition holds exactly the sequential result |
| `never_diverged` | No owner ever reports that the run diverged |

**2. Nothing needed is lost.** `kept_le_saved`: for every partition with one below it, `kept` never exceeds the newest
checkpoint of the one below. This covers live outboxes, the carry of every checkpoint, stored or on its way, and
messages.

| Name | In words |
|---|---|
| `overtaken_has_checkpoint` | An owner that lacks a value which was dropped above has a newer checkpoint to go to, and that checkpoint needs nothing that was dropped |
| `needed_value` | The next value an owner lacks can be sent, or is not computed yet, or is no longer needed because of a newer checkpoint |

**3. No deadlock.** `no_deadlock`: take any reachable state and pick one live owner for each partition. There is a
continuation without crash, loss, duplicate or change of owner, in which only the picked owners act, and which ends
with each of them knowing that its partition is finished and saved. Old owners need not help, and cannot be in the
way.

| Name | In words |
|---|---|
| `can_always_finish` | The same from any reachable state at all, once every partition without an owner has been given one |
| `no_deadlock_iff` | Leave out rule 6, rule 8, or `kept` in empty messages, and theorem 3 is false. All three are needed, and they are enough |
| `Mistakes.Overtaken.hangs` | Without rule 6: a reachable state from which `lower` never finishes, whatever anybody does |
| `Mistakes.Probe.hangs` | Without rule 8: a reachable state in which nobody can do anything |
| `Mistakes.EmptyFlow.hangs` | Without `kept` in empty messages: a reachable state after which no owner of `lower` ever learns that it is finished |

The three counterexamples are short runs of a river of two partitions, listed event by event in `Mistakes.lean`. They
are the three mistakes the simulator had found. Theorems 1 and 2 hold without these rules too: leaving one out can
stop a run but not falsify it.

`Examples.story_finishes` guards against theorems that are true only because nothing can happen. It is a run with
lost, doubled and split messages, a lost save, two crashes, two take-overs, two owners at once and a save that lands
after its owner died, and it ends with the right numbers.

### What theorem 3 does not say

It says that a run *can* always finish, not that it *will*. That it will also takes owners that keep retrying, a store
that answers eventually, and a network that does not lose everything for ever. The model has no clock and no
probabilities, so it cannot say this. Messages that were on their way at the start of the continuation may also stay
on their way.

The continuation takes its steps in an order of its own, which need not be the one the engine would choose. What the
theorem excludes is a state from which finishing has become impossible, and it excludes it wherever the engine's own
order may lead.

The proof needs the window to be at least one checkpoint interval wide. The engine uses four, for speed.

## What the model leaves out

Most simplifications let more happen in the model than in the engine. That is the safe direction for theorems 1 and 2:
what holds for all runs of the model holds for the fewer runs of the engine. Theorem 3 claims that a run exists, so
there each transition used must be one the engine can make too; they are ordinary asking, answering, probing, saving
and stepping.

| Left out | Why that is sound, or what it costs |
|---|---|
| Time | Owners may ask, probe, retry and send whenever the rule allows it, not only when a timer fires. More runs, not fewer |
| Failures of the store | A request that fails is one that is lost and sent again (`loseSave`, `retry`), whether or not it was carried out. A read that fails is a read that has not happened yet. The store itself is assumed to be durable, and a read to see every checkpoint written before it. A store that loses data is not covered |
| Coordinators, Raft, plans and epochs | Anyone can become owner of any partition at any time, even if it has one. So the theorems do not depend on the coordinators being right. That they do give every partition an owner is not proved here |
| Addresses | A message names a partition and any of its owners may receive it. A worker sends to the one owner it believes in. In the continuation of theorem 3, only the picked owners talk to each other, as when all workers have the current plan |
| Workers with several partitions | Each owner lives and dies alone. The crash of a worker is the crash of its owners one after another |
| Several runs | They share nothing but the machines |
| Turns and blocks | The engine takes many steps before it looks at messages, up to 64 at a time. That is many `step` transitions in a row. It cuts long messages into pieces, which `split` allows |
| Encoding and corruption of messages | Messages arrive as they were sent, or not at all |
| Real arithmetic | `compute` is any function, and values are compared for equality; the engine compares bits. That the Java computation is a function, that is, bit-for-bit reproducible, is the assumption everything rests on. The proof does not touch it |
| What a partition computes | How a partition's reaches make up its step does not matter here. Hydrograph rows and summaries are part of the state `S`: every owner passes every save point, so the rows since the last one depend on partition and step only |
| Bounds of `int` | Steps are natural numbers. The engine allows at most a million steps |

## Files

| File | Contents |
|---|---|
| `Model.lean` | The computation, the cluster, the transitions. **Read this one to judge what the theorems mean** |
| `Series.lean` | Runs of consecutive values: inbox, outbox, carry |
| `Each.lean` | Bookkeeping shared by all invariants |
| `Safety.lean`, `Sequential.lean` | Theorem 1; the reference as a plain loop |
| `Kept.lean` | Theorem 2 |
| `Paced.lean`, `Progress.lean` | No checkpoint is skipped; theorem 3 |
| `Replay.lean`, `Examples.lean`, `Mistakes.lean` | Runs that the kernel replays; the finishing one; one that hangs for each missing rule |

## Checking it

Install [elan](https://github.com/leanprover/elan), which fetches the Lean version named in `lean-toolchain`. No other
library is needed. Then:

    ./check.sh

It builds the proof, fails on any warning, prints the axioms that each main theorem rests on, fails if any declaration
rests on more than Lean's own three (`propext`, `Classical.choice`, `Quot.sound`), and has the kernel check every
declaration a second time. It takes about two minutes.
