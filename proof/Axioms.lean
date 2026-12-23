import Lean
import Freshet

/-!
Prints what the main theorems rest on, and fails if anything at all in this proof rests on more than Lean's three
standard axioms. `sorry`, `native_decide` and any axiom declared here would each show up as a further one. Run by
`check.sh`.
-/

open Freshet

-- Theorem 1 and its corollaries
#print axioms safety
#print axioms checkpoints_agree
#print axioms finished_right
#print axioms never_diverged
#print axioms finished_as_loop
-- Theorem 2 and its corollaries
#print axioms kept_le_saved
#print axioms overtaken_has_checkpoint
#print axioms needed_value
-- Theorem 3, and that every rule is needed for it
#print axioms no_deadlock
#print axioms can_always_finish
#print axioms no_deadlock_iff
#print axioms Mistakes.Overtaken.hangs
#print axioms Mistakes.Probe.hangs
#print axioms Mistakes.EmptyFlow.hangs
-- The model is not empty
#print axioms Examples.story_finishes
#print axioms Examples.small_result

open Lean in
run_cmd do
  let env ← getEnv
  let standard := [``propext, ``Classical.choice, ``Quot.sound]
  let mut checked := 0
  for (name, info) in env.constants.toList do
    let some module := env.getModuleIdxFor? name | continue
    unless (`Freshet).isPrefixOf env.header.moduleNames[module]! do continue
    if info matches .axiomInfo _ then throwError "{name} is an axiom"
    for a in ← collectAxioms name do
      unless standard.contains a do throwError "{name} depends on {a}"
    checked := checked + 1
  if checked < 100 then throwError "only {checked} declarations found; is the library built?"
  logInfo m!"{checked} declarations rest on the standard axioms only"
