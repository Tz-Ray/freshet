import Freshet.Series

/-!
# The protocol as a transition system

What is being computed (`Scenario`), what the correct answer is (`Scenario.state`, `Scenario.value`), what the cluster
consists of (`Cluster`), and everything that can happen to it (`Work`, `Trouble`).

The names follow `docs/protocol.md`; comments point at the Java method a transition stands for. `README.md` lists what
the model leaves out.
-/

namespace Freshet

/-! ## What is computed -/

/--
A tree of partitions and a computation on it. `P` names the partitions, `S` is the state of a partition, and `V` is the
value that passes from a partition to the one below it.

`below` gives each partition the one it drains into, if any. `depth` grows on the way down, which rules out circles;
every finite tree (and every finite set of trees) has such a numbering.

`compute p s x inputs` is step `s` of partition `p` from state `x`. Its last argument has a value for exactly the
partitions directly above `p`, so the type itself says that a step can depend on nothing else.
-/
structure Scenario (P S V : Type) where
  parts : List P
  complete : ∀ p, p ∈ parts
  below : P → Option P
  depth : P → Nat
  downhill : ∀ {u p}, below u = some p → depth u < depth p
  /-- How many steps the run has. -/
  steps : Nat
  steps_pos : 0 < steps
  /-- Steps between checkpoints. -/
  every : Nat
  every_pos : 0 < every
  /-- How far a partition may run ahead of what the one below has saved. The engine uses `4 * every`. -/
  window : Nat
  window_ok : every ≤ window
  initial : P → S
  compute : (p : P) → Nat → S → ((u : P) → below u = some p → V) → S × V

namespace Scenario

variable {P S V : Type} (sc : Scenario P S V)

/-! ### The sequential computation

One state for the whole river; each step computes every partition's value from the values above it, then moves every
state on. No messages, no store, no failures. This is what "the correct answer" means in all theorems.
`Sequential.lean` shows that a plain loop over the partitions computes the same.
-/

/-- The value each partition produces in step `s`, given all states before that step. -/
def flows (s : Nat) (states : P → S) (p : P) : V :=
  (sc.compute p s (states p) (fun u _ => flows s states u)).2
termination_by sc.depth p
decreasing_by exact sc.downhill ‹_›

/-- The states of all partitions after `s` steps. -/
def states : Nat → P → S
  | 0 => sc.initial
  | s + 1 => fun p => (sc.compute p s (states s p) (fun u _ => sc.flows s (states s) u)).1

/-- The state of partition `p` after `s` steps. -/
def state (p : P) (s : Nat) : S := sc.states s p

/-- The value partition `p` produces in step `s`. -/
def value (p : P) (s : Nat) : V := sc.flows s (sc.states s) p

/-- The steps at which a checkpoint is due (`PartitionTask.atCheckpoint`). -/
def SavePoint (s : Nat) : Prop := 0 < s ∧ (s % sc.every = 0 ∨ s = sc.steps)

instance (s : Nat) : Decidable (sc.SavePoint s) := inferInstanceAs (Decidable (_ ∧ _))

/-- The partitions directly above `p`. -/
def above [DecidableEq P] (p : P) : List P := sc.parts.filter (fun u => sc.below u = some p)

end Scenario

/-! ## What the cluster consists of -/

/-- The partition's state after `step` steps, and the values the partition below had not yet durably used. -/
structure Checkpoint (S V : Type) where
  step : Nat
  state : S
  carry : Series V

/-- The checkpoint with the highest step. -/
def newest {S V : Type} : List (Checkpoint S V) → Option (Checkpoint S V)
  | [] => none
  | c :: cs =>
    match newest cs with
    | none => some c
    | some d => if d.step < c.step then some c else some d

/-- The step of the newest checkpoint, or 0 if there is none: how far a partition is durably saved. -/
def savedUpTo {S V : Type} (cs : List (Checkpoint S V)) : Nat :=
  match newest cs with
  | none => 0
  | some c => c.step

/--
One attempt at computing one partition: `Worker.Task` together with its `PartitionTask`. Any number of owners of the
same partition can exist at once. The model does not say which of them the coordinators currently believe in.
-/
structure Owner (P S V : Type) where
  part : P
  /-- False while the owner waits for the store to tell it the newest checkpoint. It ignores all messages until then. -/
  loaded : Bool
  /-- The store's answer to that question, once given and until the owner acts on it. It can be out of date by then. -/
  answer : Option (Option (Checkpoint S V))
  /-- Set when the owner meets a value or a checkpoint that differs from its own. It then stops for good. -/
  diverged : Bool
  step : Nat
  state : S
  inbox : P → Series V
  outbox : Series V
  /-- End of the outbox when it was last sent. -/
  sent : Nat
  /-- Step of the last checkpoint taken. -/
  captured : Nat
  /-- The checkpoint the store has not yet confirmed. There is at most one. -/
  saving : Option (Checkpoint S V)
  /-- Steps known to be durably saved. -/
  saved : Nat

/-- Messages between workers. They name a partition, not an owner: whoever owns it, now or formerly, may receive them.
-/
inductive Msg (P V : Type) where
  /-- Rule 5. Values of partition `src` from step `first` on, for the partition below. `kept` is the start of its
  outbox. -/
  | flow (src : P) (kept first : Nat) (vals : List V)
  /-- Rules 3 and 4. To partition `dst`: the one below lacks value `next` and is saved up to `saved`. `resend` asks
  for an answer. -/
  | need (dst : P) (next saved : Nat) (resend : Bool)

/-- Everything there is. A crashed owner becomes `none` and its number is never used again. -/
structure Cluster (P S V : Type) where
  owners : List (Option (Owner P S V))
  /-- Durable. At most one checkpoint per partition and step. -/
  store : P → List (Checkpoint S V)
  /-- Requests to store a checkpoint that are on their way. They outlive the owner that sent them. -/
  saves : List (P × Checkpoint S V)
  /-- Messages on their way. -/
  net : List (Msg P V)

/--
The rules that were missing in earlier versions of the engine. With all three on, this is the protocol. Everything about
correctness holds whichever are off; only `no_deadlock` needs all of them.
-/
structure Rules where
  /-- Rule 6: a receiver that needs a value before `kept` reloads. -/
  overtaken : Bool
  /-- Rule 8: an owner stopped by its window repeats its last value. -/
  probe : Bool
  /-- Rule 5, "along with `kept`": a request is answered even if there is no value left to send. -/
  emptyFlow : Bool

def Rules.all : Rules := ⟨true, true, true⟩

section
variable {P S V : Type}

/-! ## What an owner does -/

namespace Owner

/-- A new owner knows nothing until the store has answered. -/
def fresh (sc : Scenario P S V) (p : P) : Owner P S V where
  part := p
  loaded := false
  answer := none
  diverged := false
  step := 0
  state := sc.initial p
  inbox := fun _ => ⟨0, []⟩
  outbox := ⟨0, []⟩
  sent := 0
  captured := 0
  saving := none
  saved := 0

/-- The owner takes part in the protocol (`t.loaded && !t.diverged`). -/
def Running (o : Owner P S V) : Prop := o.loaded = true ∧ o.diverged = false

/-- The first step for which there is no value from `u` (`PartitionTask.wants`). -/
def wants (o : Owner P S V) (u : P) : Nat := (o.inbox u).stop

/-- A checkpoint must be taken before the next step. -/
def Due (sc : Scenario P S V) (o : Owner P S V) : Prop := sc.SavePoint o.step ∧ o.captured < o.step

/-- Stopped by the window (`PartitionTask.blockedBelow`). A partition with nothing below it never is. -/
def Blocked (sc : Scenario P S V) (o : Owner P S V) : Prop :=
  o.step < sc.steps ∧ sc.below o.part ≠ none ∧ sc.window ≤ o.step - o.outbox.start

/-- The checkpoint of the current step (`PartitionTask.checkpoint`). -/
def checkpoint (o : Owner P S V) : Checkpoint S V := ⟨o.step, o.state, o.outbox⟩

/-- Rule 1. Takes a step and keeps the value if some partition will want it (`PartitionTask.advance`). -/
def advance (sc : Scenario P S V) (o : Owner P S V) (result : S × V) : Owner P S V :=
  { o with
    step := o.step + 1
    state := result.1
    inbox := fun u => (o.inbox u).dropBefore (o.step + 1)
    outbox := if sc.below o.part = none then o.outbox else o.outbox.push result.2 }

/-- Rules 6 and 7. Acts on the store's answer; a checkpoint that is not ahead of the owner is ignored (`Worker.load`).
-/
def resume (o : Owner P S V) (found : Option (Checkpoint S V)) : Owner P S V :=
  match found with
  | none => { o with loaded := true, answer := none }
  | some c =>
    if o.step < c.step then
      { o with
        loaded := true
        answer := none
        step := c.step
        state := c.state
        inbox := fun _ => ⟨c.step, []⟩
        outbox := c.carry
        sent := c.carry.stop
        captured := c.step
        saved := c.step }
    else { o with loaded := true, answer := none }

/-- Rule 5. The message with all values from step `first` on (`Worker.push`). -/
def flowFrom (o : Owner P S V) (first : Nat) : Msg P V := .flow o.part o.outbox.start first (o.outbox.since first)

/-- Rule 3. The message about input `u` (`Worker.need`). -/
def needOf (o : Owner P S V) (u : P) (resend : Bool) : Msg P V := .need u (o.wants u) o.saved resend

variable [DecidableEq P]

/-- Replaces the inbox for `u`. -/
def setInbox (o : Owner P S V) (u : P) (x : Series V) : Owner P S V :=
  { o with inbox := fun w => if w = u then x else o.inbox w }

/-- Rule 4. The partition below is saved up to `d`. -/
def release (o : Owner P S V) (d : Nat) : Owner P S V := { o with outbox := o.outbox.dropBefore d }

end Owner

/-- What the partition above answers to a request for step `next`: everything it has from there on, or nothing if it
has not come that far. Without `emptyFlow` it also stays silent when it has dropped everything. -/
def answerTo (R : Rules) (o : Owner P S V) (next : Nat) (resend : Bool) : List (Msg P V) :=
  let first := max next o.outbox.start
  if resend = true ∧ next < o.outbox.stop ∧ (R.emptyFlow = true ∨ o.outbox.since first ≠ []) then
    [o.flowFrom first]
  else []

namespace Cluster

/-- Nothing has happened yet: no owners, nothing stored. -/
def start : Cluster P S V := ⟨[], fun _ => [], [], []⟩

/-- Owner `i` is alive and is `o`. -/
def Has (s : Cluster P S V) (i : Nat) (o : Owner P S V) : Prop := s.owners[i]? = some (some o)

/-- Replaces owner `i`. -/
def set (s : Cluster P S V) (i : Nat) (o : Owner P S V) : Cluster P S V := { s with owners := s.owners.set i (some o) }

/-- Sends messages. -/
def post (s : Cluster P S V) (ms : List (Msg P V)) : Cluster P S V := { s with net := ms ++ s.net }

variable [DecidableEq P]

/-- Makes a checkpoint durable. -/
def write (s : Cluster P S V) (p : P) (c : Checkpoint S V) : Cluster P S V :=
  { s with store := fun q => if q = p then c :: s.store q else s.store q }

end Cluster

/-! ## What can happen -/

variable [DecidableEq P] [DecidableEq V]

/--
One thing the workers or the store do. The `Option Nat` says which owner does it; `none` is the store.

Every transition that receives a message takes one copy of it off the network: `s.net = before ++ m :: after`. Since
`m` can be anywhere in the list, messages arrive in any order and after any delay.
-/
inductive Work (sc : Scenario P S V) (R : Rules) : Option Nat → Cluster P S V → Cluster P S V → Prop
  /-- The store reads the newest checkpoint for an owner that asked. -/
  | read {s i o} : s.Has i o → o.loaded = false → o.answer = none →
      Work sc R (some i) s (s.set i { o with answer := some (newest (s.store o.part)) })
  /-- Rules 6 and 7. The answer arrives. Newer checkpoints may have been stored meanwhile. -/
  | load {s i o found} : s.Has i o → o.loaded = false → o.answer = some found →
      Work sc R (some i) s (s.set i (o.resume found))
  /-- Rule 1. All inputs are there, the window is open, and no checkpoint is due. The engine takes several steps in one
  go; that is as many of these transitions with nothing in between. -/
  | step {s i o} (inputs : (u : P) → sc.below u = some o.part → V) : s.Has i o → o.Running → o.step < sc.steps →
      ¬ o.Blocked sc → ¬ o.Due sc → (∀ u h, (o.inbox u).get? o.step = some (inputs u h)) →
      Work sc R (some i) s (s.set i (o.advance sc (sc.compute o.part o.step o.state inputs)))
  /-- Rule 2. Takes a checkpoint and asks the store to keep it. The previous one must have been confirmed. -/
  | capture {s i o} : s.Has i o → o.Running → o.Due sc → o.saving = none →
      Work sc R (some i) s
        { s.set i { o with captured := o.step, saving := some o.checkpoint } with
          saves := (o.part, o.checkpoint) :: s.saves }
  /-- No confirmation came, so the owner asks again. -/
  | retry {s i o c} : s.Has i o → o.saving = some c →
      Work sc R (some i) s { s with saves := (o.part, c) :: s.saves }
  /-- The store carries out a request, perhaps long after its sender died. The first checkpoint for a step stays. -/
  | commit {s p c} : (p, c) ∈ s.saves → (∀ d ∈ s.store p, d.step ≠ c.step) →
      Work sc R none s (s.write p c)
  /-- The store has a checkpoint for that step with the same state: the owner knows it is saved, and tells the
  partitions above. The carry may differ. -/
  | confirm {s i o c d} : s.Has i o → o.saving = some c → d ∈ s.store o.part → d.step = c.step → d.state = c.state →
      Work sc R (some i) s
        (let o' := { o with saving := none, saved := max o.saved c.step }
         (s.set i o').post ((sc.above o.part).map (o'.needOf · false)))
  /-- The store has a checkpoint for that step with another state. -/
  | clash {s i o c d} : s.Has i o → o.saving = some c → d ∈ s.store o.part → d.step = c.step → d.state ≠ c.state →
      Work sc R (some i) s (s.set i { o with diverged := true })
  /-- Rule 5. Sends the values produced since the last time. -/
  | push {s i o} : s.Has i o → o.Running → sc.below o.part ≠ none → o.sent < o.outbox.stop →
      Work sc R (some i) s ((s.set i { o with sent := o.outbox.stop }).post [o.flowFrom (max o.sent o.outbox.start)])
  /-- Rule 3. Input `u` is what holds the owner up, so it asks for it. -/
  | ask {s i o u} : s.Has i o → o.Running → sc.below u = some o.part → o.step < sc.steps → o.wants u ≤ o.step →
      Work sc R (some i) s (s.post [o.needOf u true])
  /-- Rule 8. The window is what holds the owner up, so it repeats its last value to provoke an answer. -/
  | probe {s i o} : R.probe = true → s.Has i o → o.Running → o.Blocked sc →
      Work sc R (some i) s ((s.set i { o with sent := o.outbox.stop }).post [o.flowFrom (o.outbox.stop - 1)])
  /-- Rule 6. Values this owner still needs were dropped, so its own partition must have a checkpoint beyond them. -/
  | overtaken {s i o u kept first vals before after} : R.overtaken = true → s.Has i o → o.Running →
      sc.below u = some o.part → s.net = before ++ .flow u kept first vals :: after → o.wants u < kept →
      Work sc R (some i) s ({ s with net := before ++ after }.set i { o with loaded := false, answer := none })
  /-- Values arrive. If they start with one the owner already has, the sender may be waiting to be told so (rule 8). -/
  | accept {s i o u kept first vals before after x} : s.Has i o → o.Running → sc.below u = some o.part →
      s.net = before ++ .flow u kept first vals :: after → ¬ (R.overtaken = true ∧ o.wants u < kept) →
      (o.inbox u).offer first vals = some x →
      Work sc R (some i) s
        (let o' := o.setInbox u x
         ({ s with net := before ++ after }.set i o').post (if first < o.wants u then [o'.needOf u false] else []))
  /-- Values arrive that contradict the ones the owner has. -/
  | mismatch {s i o u kept first vals before after} : s.Has i o → o.Running → sc.below u = some o.part →
      s.net = before ++ .flow u kept first vals :: after → ¬ (R.overtaken = true ∧ o.wants u < kept) →
      (o.inbox u).offer first vals = none →
      Work sc R (some i) s ({ s with net := before ++ after }.set i { o with diverged := true })
  /-- Rule 4, and rule 5 if an answer is wanted. The partition below says what it lacks and what it has saved. -/
  | need {s i o next saved resend before after} : s.Has i o → o.Running →
      s.net = before ++ .need o.part next saved resend :: after →
      Work sc R (some i) s
        (let o' := o.release saved
         let reply := answerTo R o' next resend
         ({ s with net := before ++ after }.set i
           { o' with sent := if reply = [] then o'.sent else o'.outbox.stop }).post reply)

/-- One thing that happens to the workers. -/
inductive Trouble (sc : Scenario P S V) : Cluster P S V → Cluster P S V → Prop
  /-- Rule 7. Someone is made owner of `p`, for whatever reason. Previous owners are not told. -/
  | takeOver {s} (p : P) : Trouble sc s { s with owners := s.owners ++ [some (.fresh sc p)] }
  /-- An owner stops for ever. What it sent is still on its way. -/
  | crash {s i o} : s.Has i o → Trouble sc s { s with owners := s.owners.set i none }
  /-- A message is lost, or reaches somebody who has no use for it. -/
  | lose {s m before after} : s.net = before ++ m :: after → Trouble sc s { s with net := before ++ after }
  /-- A message will arrive once more. -/
  | duplicate {s m} : m ∈ s.net → Trouble sc s (s.post [m])
  /-- A long message travels in pieces. -/
  | split {s u kept first vals more before after} : s.net = before ++ .flow u kept first (vals ++ more) :: after →
      Trouble sc s { s with
        net := before ++ .flow u kept first vals :: .flow u kept (first + vals.length) more :: after }
  /-- A request to store a checkpoint is lost. -/
  | loseSave {s r before after} : s.saves = before ++ r :: after → Trouble sc s { s with saves := before ++ after }

/-- One transition of any kind. -/
inductive Step (sc : Scenario P S V) (R : Rules) (s s' : Cluster P S V) : Prop
  | work {who} : Work sc R who s s' → Step sc R s s'
  | trouble : Trouble sc s s' → Step sc R s s'

/-- Everything that any number of transitions can lead to from an empty cluster. -/
inductive Reachable (sc : Scenario P S V) (R : Rules) : Cluster P S V → Prop
  | start : Reachable sc R .start
  | next {s s'} : Reachable sc R s → Step sc R s s' → Reachable sc R s'

/-- A continuation without trouble: no crash, loss, duplicate or change of owner. Only owners in `who`, and the store,
act. -/
inductive Calm (sc : Scenario P S V) (R : Rules) (who : Nat → Prop) : Cluster P S V → Cluster P S V → Prop
  | refl {s} : Calm sc R who s s
  | tail {s s' s'' w} : Calm sc R who s s' → Work sc R w s' s'' → (∀ i, w = some i → who i) → Calm sc R who s s''

end
end Freshet
