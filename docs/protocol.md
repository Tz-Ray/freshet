# The recovery protocol

How partitions exchange flow and survive failures. `engine/.../Worker.java` and `PartitionTask.java` implement it.

## Setting

Partitions form a tree. Each one computes steps `0 .. T-1` in order. Step `s` of a partition needs value `s` from every
partition directly above it, and produces value `s` for the one below. The function computed at each step is deterministic.

A partition's **owner** can change at any time, and an old owner that is slow rather than dead may keep working for a while.
Messages can be lost, repeated, delayed and reordered. The store is durable. Any process can crash at any moment.

## State

- *Store*, per partition: a set of checkpoints. A checkpoint at step `s` holds the partition's state after `s` steps, and
  the **carry**: produced values `c .. s-1`, where `c` is explained below.
- *Owner*, per partition: its step, the values received from above, and its **outbox**, the produced values `kept .. step-1`.

## Rules

1. **Step.** Take step `s` only when value `s` of every input is present, and only while `step - kept` is below the window.
2. **Save.** At fixed steps, store a checkpoint whose carry is the current outbox. If one exists for that step, keep it.
3. **Need.** Tell the partition above which value is missing first, and how far this one is durably saved.
4. **Release.** On hearing that the partition below is saved up to `d`, drop outbox values before `d`. So `kept <= d`.
5. **Flow.** Send values along with `kept`.
6. **Overtaken.** A receiver that needs a value before `kept` reloads the newest checkpoint of its own partition.
7. **Take over.** A new owner starts from the newest checkpoint, or from nothing.
8. **Probe.** An owner stopped by its window repeats its last value. A receiver of old values answers with rule 3.

## Why it works

**Safety.** Every value is a function of the scenario alone, so any two copies of value `s` are equal, whoever made them.

**Nothing needed is ever lost.** The invariant is: for each partition, `kept` never exceeds the newest checkpoint of the
partition below. A release needs a durable save at `d`, and saves are never undone. So if a value has been dropped, a
checkpoint beyond it exists, and rule 6 will find it. The same holds for the carry inside a checkpoint, because it was an
outbox once.

**It can always finish.** From every reachable state there is a way to the end that needs no luck beyond messages getting
through. All three of rule 6, rule 8 and `kept` in empty messages are needed for this.

These statements are proved in Lean 4 for any river, any number of owners and any order of events: see
[proof/](../proof/README.md), which also says what the proof does not cover.

## Mistakes the simulator found

Three earlier versions passed review by eye and failed in simulation. None gave a wrong answer; all of them stopped.

| What was missing | How it hung | Found in |
|---|---|---|
| Rule 8 | The partition below finished and had nothing more to ask. The one above died before saving its end, was restarted, and waited at its window for a release nobody would send | 14 of 150 seeds |
| Rule 6 | A slow former owner saved step 48 and let upstream drop everything before it, after the new owner had loaded step 8 | 10 of 150 seeds |
| `kept` in empty messages | As above, but upstream had dropped *everything*, so there was no value to send and `kept` never travelled | 2 of 1500 seeds |

## Mistakes the simulator could not see

A simulation is only as harsh as its world. Reading the code again turned up these, and the simulated world now contains
what it would have taken to find the first three. The others have tests of their own.

| What was wrong | What it did | Why the simulator missed it |
|---|---|---|
| A worker's turn was limited per partition, not in all | A worker with many partitions fell silent, was taken for dead, and handed its load to the next one, which did the same | Computing took no simulated time |
| Nodes only ever died between two events | An answer that leaves before the disk has it looked harmless | Disk calls could not be interrupted |
| Run names of three letters or fewer broke the heartbeats | The cluster stood still | All simulated names were longer |
| A run was known by its name alone | After losing the coordinators' log but not the database, a new run could continue from another scenario's checkpoints | Runs had only one name and one scenario |
| Workers too knew a run by its name alone | When all coordinators lost their logs and the workers went on, a new run under an old name could end with the old one's fingerprint. After other timings no new run started at all | Coordinators only ever lost what they had not synced |
| A failure in background work was swallowed | The node waited for ever for the result | Background work never failed |

