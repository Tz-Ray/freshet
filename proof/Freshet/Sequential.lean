import Freshet.Safety

/-!
# The reference is the plain loop

`Scenario.state` and `Scenario.value` define the correct answer by recursion. This file shows that an ordinary program
computes the same: one array of states, one array of values, and in every step one pass over the partitions, upstream
first, overwriting both in place. That is the shape of the engine's single-threaded reference run.
-/

namespace Freshet

variable {P S V : Type} [DecidableEq P]

/-- One pass of step `s` over the listed partitions. `x` holds states and `f` values; both are overwritten in place. -/
def pass (sc : Scenario P S V) (s : Nat) : List P → (P → S) × (P → V) → (P → S) × (P → V)
  | [], m => m
  | p :: ps, (x, f) =>
    let r := sc.compute p s (x p) (fun u _ => f u)
    pass sc s ps (fun q => if q = p then r.1 else x q, fun q => if q = p then r.2 else f q)

/-- The whole program. `junk` is what happens to be in the array of values at the start. -/
def loop (sc : Scenario P S V) (order : List P) (junk : P → V) : Nat → (P → S) × (P → V)
  | 0 => (sc.initial, junk)
  | s + 1 => pass sc s order (loop sc order junk s)

/-- `ps` lists partitions that are not in `done`, none twice, and each after all partitions directly above it. -/
def UpstreamFirst (sc : Scenario P S V) : (done ps : List P) → Prop
  | _, [] => True
  | done, p :: ps => p ∉ done ∧ (∀ u, sc.below u = some p → u ∈ done) ∧ UpstreamFirst sc (p :: done) ps

theorem pass_right (sc : Scenario P S V) (s : Nat) : ∀ (ps done : List P) (x : P → S) (f : P → V),
    UpstreamFirst sc done ps → (∀ q ∈ done, x q = sc.state q (s + 1) ∧ f q = sc.value q s) →
    (∀ q, q ∉ done → x q = sc.state q s) →
    ∀ q, q ∈ done ∨ q ∈ ps → (pass sc s ps (x, f)).1 q = sc.state q (s + 1) ∧ (pass sc s ps (x, f)).2 q = sc.value q s
  | [], done, x, f, _, hd, _, q, hq => hd q (by simpa using hq)
  | p :: ps, done, x, f, ⟨new, inputs, rest⟩, hd, ht, q, hq => by
    -- The pass reaches `p` with its state still that of step `s` and the values above it already those of step `s`.
    have r : sc.compute p s (x p) (fun u _ => f u) = (sc.state p (s + 1), sc.value p s) := by
      have : (fun (u : P) (_ : sc.below u = some p) => f u) = fun u _ => sc.value u s := by
        funext u hu; exact (hd u (inputs u hu)).2
      rw [this, ht p new, compute_right]
    simp only [pass, r]
    refine pass_right sc s ps (p :: done) _ _ rest ?_ ?_ q ?_
    · intro w hw
      by_cases hwp : w = p
      · subst hwp; simp
      · simp only [hwp, ite_false]; exact hd w (by simpa [hwp] using hw)
    · intro w hw
      have ⟨h₁, h₂⟩ : w ≠ p ∧ w ∉ done := by simpa using hw
      simp only [h₁, ite_false]; exact ht w h₂
    · rcases hq with hq | hq
      · exact .inl (List.mem_cons_of_mem _ hq)
      · rcases List.mem_cons.mp hq with rfl | hq
        · exact .inl (List.mem_cons_self ..)
        · exact .inr hq

/-- After `s` steps the program's states are the ones that all theorems compare with. -/
theorem loop_right (sc : Scenario P S V) {order : List P} (all : ∀ p, p ∈ order) (sorted : UpstreamFirst sc [] order)
    (junk : P → V) (s : Nat) : (loop sc order junk s).1 = sc.states s := by
  induction s with
  | zero => rfl
  | succ s ih =>
    funext p
    exact (pass_right sc s order [] _ _ sorted (by intro q hq; cases hq) (fun q _ => congrFun ih q) p (.inr (all p))).1

/-- What the store holds for a finished partition is what the program computes for it. -/
theorem finished_as_loop [DecidableEq V] {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s)
    {order : List P} (all : ∀ p, p ∈ order) (sorted : UpstreamFirst sc [] order) (junk : P → V) {p : P}
    {c : Checkpoint S V} (hc : c ∈ s.store p) (he : c.step = sc.steps) :
    c.state = (loop sc order junk sc.steps).1 p := by
  rw [loop_right sc all sorted]; exact finished_right h hc he

end Freshet
