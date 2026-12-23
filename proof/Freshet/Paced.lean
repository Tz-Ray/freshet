import Freshet.Kept

/-!
# No checkpoint is skipped

A small invariant that only the absence of deadlock needs: an owner never passes a save point without taking a
checkpoint there, and each one it took is either confirmed or still being saved. Hence an owner with nothing left to
save is durably saved up to less than one interval behind its step.
-/

namespace Freshet

variable {P S V : Type}

structure PacedOwner (sc : Scenario P S V) (o : Owner P S V) : Prop where
  captured_le : o.captured ≤ o.step
  saved_le : o.saved ≤ o.step
  saving_le : ∀ c, o.saving = some c → c.step ≤ o.step
  passed : ∀ m, sc.SavePoint m → m < o.step → m ≤ o.captured
  confirmed : o.captured ≤ o.saved ∨ ∃ c, o.saving = some c ∧ c.step = o.captured

def Paced (sc : Scenario P S V) (s : Cluster P S V) : Prop := Each (fun _ _ => True) (PacedOwner sc) (fun _ => True) s

/-- Changes to other fields do not matter. -/
theorem PacedOwner.same {sc : Scenario P S V} {o o' : Owner P S V} (h : PacedOwner sc o) (h₁ : o'.step = o.step)
    (h₂ : o'.captured = o.captured) (h₃ : o'.saved = o.saved) (h₄ : o'.saving = o.saving) : PacedOwner sc o' := by
  obtain ⟨a, b, c, d, e⟩ := h
  constructor <;> simp only [h₁, h₂, h₃, h₄] <;> assumption

theorem PacedOwner.resume {sc : Scenario P S V} {o : Owner P S V} (h : PacedOwner sc o)
    (found : Option (Checkpoint S V)) : PacedOwner sc (o.resume found) := by
  cases found with
  | none => exact h.same rfl rfl rfl rfl
  | some c =>
    simp only [Owner.resume]
    split
    · next hlt =>
      exact {
        captured_le := Nat.le_refl _
        saved_le := Nat.le_refl _
        saving_le := fun d hd => by have := h.saving_le d hd; simp only; omega
        passed := fun m _ hm => Nat.le_of_lt hm
        confirmed := .inl (Nat.le_refl _) }
    · exact h.same rfl rfl rfl rfl

variable [DecidableEq P] [DecidableEq V]

theorem Paced.work {sc : Scenario P S V} {R : Rules} {who : Option Nat} {s s' : Cluster P S V} (h : Paced sc s)
    (w : Work sc R who s s') : Paced sc s' := by
  cases w with
  | read ho _ _ => exact Each.set h ((h.owners _ _ ho).same rfl rfl rfl rfl)
  | load ho _ _ => exact Each.set h ((h.owners _ _ ho).resume _)
  | step inputs ho _ _ _ hd _ =>
    have k := h.owners _ _ ho
    refine Each.set h ⟨Nat.le_succ_of_le k.captured_le, Nat.le_succ_of_le k.saved_le,
      fun c hc => Nat.le_succ_of_le (k.saving_le c hc), ?_, k.confirmed⟩
    intro m hm hlt
    simp only [Owner.advance] at hlt ⊢
    -- Either an earlier save point, or the current step, whose checkpoint is not due and hence was taken.
    rcases Nat.lt_succ_iff_lt_or_eq.mp hlt with hlt | rfl
    · exact k.passed m hm hlt
    · exact Nat.le_of_not_lt fun hc => hd ⟨hm, hc⟩
  | @capture _ i o ho _ _ _ =>
    have k := h.owners _ _ ho
    have k' : PacedOwner sc { o with captured := o.step, saving := some o.checkpoint } :=
      ⟨Nat.le_refl _, k.saved_le, by intro c hc; simp at hc; subst hc; exact Nat.le_refl _,
        fun m _ hm => Nat.le_of_lt hm, .inr ⟨_, rfl, rfl⟩⟩
    exact Each.save (Each.set h k') trivial
  | retry _ _ => exact Each.save h trivial
  | commit hc _ => exact Each.write h hc
  | @confirm _ i o c d ho hc _ _ _ =>
    have k := h.owners _ _ ho
    have k' : PacedOwner sc { o with saving := none, saved := max o.saved c.step } := by
      have h₁ := k.saving_le c hc
      have h₂ := k.saved_le
      refine ⟨k.captured_le, by simp only; omega, (by intro c hc; cases hc), k.passed, .inl ?_⟩
      simp only
      rcases k.confirmed with h₃ | ⟨d, hd, h₃⟩
      · omega
      · rw [hc] at hd; cases hd; omega
    exact Each.post (Each.set h k') (fun _ _ => trivial)
  | clash ho _ _ _ _ => exact Each.set h ((h.owners _ _ ho).same rfl rfl rfl rfl)
  | push ho _ _ _ =>
    refine Each.post (Each.set h ?_) (fun _ _ => trivial)
    exact (h.owners _ _ ho).same rfl rfl rfl rfl
  | ask _ _ _ _ _ => exact Each.post h (fun _ _ => trivial)
  | probe _ ho _ _ =>
    refine Each.post (Each.set h ?_) (fun _ _ => trivial)
    exact (h.owners _ _ ho).same rfl rfl rfl rfl
  | overtaken _ ho _ _ hn _ => exact Each.set (Each.rest h hn) ((h.owners _ _ ho).same rfl rfl rfl rfl)
  | accept ho _ _ hn _ _ =>
    refine Each.post (Each.set (Each.rest h hn) ?_) (fun _ _ => trivial)
    exact (h.owners _ _ ho).same rfl rfl rfl rfl
  | mismatch ho _ _ hn _ _ => exact Each.set (Each.rest h hn) ((h.owners _ _ ho).same rfl rfl rfl rfl)
  | need ho _ hn =>
    refine Each.post (Each.set (Each.rest h hn) ?_) (fun _ _ => trivial)
    exact (h.owners _ _ ho).same rfl rfl rfl rfl

theorem paced {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) : Paced sc s := by
  induction h with
  | start => exact Each.start
  | next h st ih =>
    cases st with
    | work w => exact ih.work w
    | trouble t =>
      refine Each.trouble ih t ?_ (fun _ _ _ _ _ _ => ⟨trivial, trivial⟩)
      intro p
      exact ⟨Nat.le_refl _, Nat.le_refl _, by intro c hc; (cases hc), by intro m _ hm; (cases hm), .inl (Nat.le_refl _)⟩

/-! ## Settled owners -/

/-- Loaded, with nothing being saved and nothing to save. -/
structure Owner.Settled (sc : Scenario P S V) (o : Owner P S V) : Prop where
  loaded : o.loaded = true
  quiet : o.saving = none
  notDue : ¬ o.Due sc

omit [DecidableEq P] [DecidableEq V] in
/-- A settled owner is saved up to every save point it has reached. -/
theorem Owner.Settled.savePoint {sc : Scenario P S V} {o : Owner P S V} (h : o.Settled sc) (k : PacedOwner sc o)
    {m : Nat} (hm : sc.SavePoint m) (hle : m ≤ o.step) : m ≤ o.saved := by
  have h₁ : o.captured ≤ o.saved := by
    rcases k.confirmed with h₁ | ⟨c, hc, _⟩
    · exact h₁
    · rw [h.quiet] at hc; cases hc
  rcases Nat.lt_or_eq_of_le hle with hlt | rfl
  · exact Nat.le_trans (k.passed m hm hlt) h₁
  · exact Nat.le_trans (Nat.le_of_not_lt fun hc => h.notDue ⟨hm, hc⟩) h₁

omit [DecidableEq P] [DecidableEq V] in
/-- A settled owner is saved to within one interval of its step. -/
theorem Owner.Settled.close {sc : Scenario P S V} {o : Owner P S V} (h : o.Settled sc) (k : PacedOwner sc o) :
    o.step < o.saved + sc.every := by
  have h₁ := Nat.div_add_mod o.step sc.every
  have h₂ := Nat.mod_lt o.step sc.every_pos
  have h₃ : sc.every * (o.step / sc.every) % sc.every = 0 := Nat.mul_mod_right _ _
  generalize sc.every * (o.step / sc.every) = m at h₁ h₃
  by_cases hm : 0 < m
  · have := h.savePoint k ⟨hm, .inl h₃⟩ (by omega)
    omega
  · omega

omit [DecidableEq P] [DecidableEq V] in
/-- A settled owner that has taken every step is saved completely. -/
theorem Owner.Settled.finished {sc : Scenario P S V} {o : Owner P S V} (h : o.Settled sc) (k : PacedOwner sc o)
    (he : o.step = sc.steps) : o.saved = sc.steps := by
  have := h.savePoint k (m := sc.steps) ⟨sc.steps_pos, .inr rfl⟩ (by omega)
  have := k.saved_le
  omega

end Freshet
