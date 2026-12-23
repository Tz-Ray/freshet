import Freshet.Progress
import Freshet.Replay

/-!
# The model does something

Theorems about all reachable states are worth little if no interesting state is reachable. Here is a run with
everything the protocol is for: lost, repeated and divided messages, a lost request to the store, crashes,
take-overs, two owners of one partition at once, and a save that lands after its owner died. It finishes, and with the
right numbers.
-/

namespace Freshet.Examples

inductive Part | upper | lower
deriving DecidableEq, Repr

open Part Event

/-- `upper` drains into `lower`. Both multiply and add, so any value lost, repeated or swapped would change the
result. As in the engine, the window is four intervals. -/
def river (steps every : Nat) (h₁ : 0 < steps) (h₂ : 0 < every) : Scenario Part Nat Nat where
  parts := [upper, lower]
  complete p := by cases p <;> simp
  below | upper => some lower | lower => none
  depth | upper => 0 | lower => 1
  downhill {u p} h := by cases u <;> cases p <;> simp_all
  steps := steps
  steps_pos := h₁
  every := every
  every_pos := h₂
  window := 4 * every
  window_ok := by omega
  initial _ := 1
  compute
    | upper, s, x, _ => (2 * x + s, x)
    | lower, _, x, inputs => (10 * x + inputs upper rfl, x)

/-- Four steps, a checkpoint after every second one. -/
def small : Scenario Part Nat Nat := river 4 2 (by decide) (by decide)

/-- What the sequential computation gives, step by step: `upper` goes 1, 2, 5, 12, 27 and `lower` 1, 11, 112, 1125,
11262. -/
theorem small_result : small.state upper 4 = 27 ∧ small.state lower 4 = 11262 := by
  have value (s : Nat) : small.flows s (small.states s) upper = small.states s upper := by rw [Scenario.flows]; rfl
  have up (s : Nat) : small.states (s + 1) upper = 2 * small.states s upper + s := rfl
  have low (s : Nat) : small.states (s + 1) lower = 10 * small.states s lower + small.states s upper := by
    rw [← value s]; rfl
  have up₀ : small.states 0 upper = 1 := rfl
  have low₀ : small.states 0 lower = 1 := rfl
  simp only [Scenario.state, up, low, up₀, low₀]
  decide

def story : List (Event Part) := [
  -- Owners 0 and 1 start from nothing.
  .takeOver upper, .takeOver lower, .read 0, .load 0, .read 1, .load 1,
  -- 0 computes two values and sends them. The message is doubled, one copy is cut in two, and one half is lost.
  .step 0, .step 0, .push 0, .duplicate 0, .split 1 1, .lose 2,
  -- 1 uses the half that is left, asks for more, and gets it.
  .deliver 1 1, .step 1, .ask 1 upper, .deliver 0 0, .lose 1, .deliver 0 1, .step 1,
  -- 1 takes a checkpoint. Before the store has it, 2 takes over, finds nothing, and starts from the beginning.
  .capture 1, .takeOver lower, .read 2, .load 2,
  -- The checkpoint of 1 lands, and 0 drops what it covers. Then 1 dies. 2 still needs what was dropped.
  .commit 0, .confirm 1, .deliver 0 0, .crash 1,
  -- 0 saves step 2, at the second attempt, and goes on to the end.
  .capture 0, .loseSave 0, .retry 0, .commit 0, .confirm 0, .step 0, .step 0, .push 0, .capture 0,
  -- 2 learns from `kept` that it was overtaken, and reloads.
  .deliver 0 2, .read 2, .load 2,
  -- 0 dies with its last checkpoint on its way. 3 takes over from step 2; only then does the last checkpoint land.
  .crash 0, .takeOver upper, .read 3, .load 3, .commit 0,
  -- 2 asks 3, which has to compute the values again.
  .ask 2 upper, .deliver 0 3, .step 3, .step 3, .push 3, .deliver 0 2, .step 2, .step 2,
  -- Both save the end. The store already has that of 3, from 0.
  .capture 2, .commit 0, .confirm 2, .capture 3, .confirm 3]

/-- What the last state of `story` is checked for. -/
def goodEnd (s : Cluster Part Nat Nat) : Bool :=
  -- The first owners are dead, the last ones know that everything is saved,
  (s.owner? 0).isNone && (s.owner? 1).isNone && (s.owner? 2).any (·.saved = 4) && (s.owner? 3).any (·.saved = 4) &&
  -- and the store has the numbers of `small_result`.
  (s.store upper).any (fun c => c.step = 4 ∧ c.state = 27) &&
  (s.store lower).any (fun c => c.step = 4 ∧ c.state = 11262)

theorem story_finishes : ∃ s, Reachable small .all s ∧ goodEnd s = true := reachable_with story (by decide)

end Freshet.Examples
