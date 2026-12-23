/-!
# Series

A run of consecutive values, indexed by step. Inboxes, outboxes and the carry of a checkpoint are all of this kind.
It mirrors `PartitionTask.Series`: values are added at the end and dropped at the front.
-/

namespace Freshet

/-- The values of the steps `start, start + 1, ...`. -/
structure Series (V : Type) where
  start : Nat
  vals : List V
deriving DecidableEq, Repr

/-- `vals`, read as the values of the steps `first, first + 1, ...`, agrees with `f`. -/
def ValuesFrom {V : Type} (f : Nat → V) (first : Nat) (vals : List V) : Prop :=
  ∀ i v, vals[i]? = some v → v = f (first + i)

namespace Series

variable {V : Type}

/-- The first step after the last value. -/
def stop (x : Series V) : Nat := x.start + x.vals.length

/-- The value of step `s`, if the series still has it. -/
def get? (x : Series V) (s : Nat) : Option V :=
  if x.start ≤ s then x.vals[s - x.start]? else none

/-- Adds the value of step `x.stop`. -/
def push (x : Series V) (v : V) : Series V := ⟨x.start, x.vals ++ [v]⟩

/-- Forgets the values of all steps before `d`. A `d` beyond the end empties the series but does not move its end. -/
def dropBefore (x : Series V) (d : Nat) : Series V :=
  ⟨max x.start (min d x.stop), x.vals.drop (d - x.start)⟩

/-- The values from step `first` on. -/
def since (x : Series V) (first : Nat) : List V := x.vals.drop (first - x.start)

/--
Takes whatever extends the series without a gap, exactly as `PartitionTask.offer` does. A value for a step the series
already holds must be equal to the one it holds; if it is not, the answer is `none` and the run has diverged.
-/
def offer [DecidableEq V] (x : Series V) (first : Nat) : List V → Option (Series V)
  | [] => some x
  | v :: vs =>
    if x.stop < first then some x
    else if first = x.stop then (x.push v).offer (first + 1) vs
    else if x.start ≤ first ∧ x.get? first ≠ some v then none
    else x.offer (first + 1) vs

/-- Every value of the series agrees with `f`. -/
def Follows (x : Series V) (f : Nat → V) : Prop := ValuesFrom f x.start x.vals

/-! ## Facts -/

@[simp] theorem stop_push (x : Series V) (v : V) : (x.push v).stop = x.stop + 1 := by
  simp [push, stop]; omega

@[simp] theorem start_push (x : Series V) (v : V) : (x.push v).start = x.start := rfl

@[simp] theorem start_dropBefore (x : Series V) (d : Nat) :
    (x.dropBefore d).start = max x.start (min d x.stop) := rfl

@[simp] theorem stop_dropBefore (x : Series V) (d : Nat) : (x.dropBefore d).stop = x.stop := by
  simp only [stop, dropBefore, List.length_drop]; omega

theorem start_le_stop (x : Series V) : x.start ≤ x.stop := by simp [stop]

theorem follows_nil (f : Nat → V) (s : Nat) : (⟨s, []⟩ : Series V).Follows f := by
  intro i v h; simp at h

theorem Follows.push {x : Series V} {f : Nat → V} (h : x.Follows f) {v : V} (hv : v = f x.stop) :
    (x.push v).Follows f := by
  intro i w hw
  simp only [Series.push, List.getElem?_append] at hw
  split at hw
  · exact h i w hw
  · next hi =>
    have hlen : i = x.vals.length := by
      have := (List.getElem?_eq_some_iff.mp hw).1
      simp at this; omega
    subst hlen
    simp at hw
    subst hw
    exact hv

/-- What is left after dropping, or sent from the middle, still agrees with `f`. -/
theorem Follows.since {x : Series V} {f : Nat → V} (h : x.Follows f) {first : Nat} (hf : x.start ≤ first) :
    ValuesFrom f first (x.since first) := by
  intro i v hv
  simp only [Series.since, List.getElem?_drop] at hv
  have := h _ v hv
  rw [this]; congr 1; omega

theorem since_of_empty {x : Series V} (h : x.stop ≤ x.start) (first : Nat) : x.since first = [] := by
  have : x.vals.length = 0 := by simp only [stop] at h; omega
  simp [since, List.length_eq_zero_iff.mp this]

theorem since_length (x : Series V) {first : Nat} (h : x.start ≤ first) : (x.since first).length = x.stop - first := by
  simp only [since, List.length_drop, stop]; omega

theorem Follows.dropBefore {x : Series V} {f : Nat → V} (h : x.Follows f) (d : Nat) : (x.dropBefore d).Follows f := by
  intro i v hv
  simp only [Series.dropBefore, List.getElem?_drop] at hv
  have hlen := (List.getElem?_eq_some_iff.mp hv).1
  have := h _ v hv
  rw [this]; simp only [Series.dropBefore, stop]; congr 1; omega

theorem Follows.get? {x : Series V} {f : Nat → V} (h : x.Follows f) {s : Nat} {v : V} (hv : x.get? s = some v) :
    v = f s := by
  simp only [Series.get?] at hv
  split at hv
  · have := h _ v hv
    rw [this]; congr 1; omega
  · cases hv

theorem range_of_get? {x : Series V} {s : Nat} {v : V} (hv : x.get? s = some v) : x.start ≤ s ∧ s < x.stop := by
  simp only [Series.get?] at hv
  split at hv
  · have := (List.getElem?_eq_some_iff.mp hv).1
    simp only [stop]; omega
  · cases hv

theorem get?_isSome {x : Series V} {s : Nat} (h₁ : x.start ≤ s) (h₂ : s < x.stop) : ∃ v, x.get? s = some v := by
  simp only [stop] at h₂
  have : s - x.start < x.vals.length := by omega
  exact ⟨x.vals[s - x.start], by simp [Series.get?, h₁, List.getElem?_eq_getElem this]⟩

/--
Offering true values to a series of true values never fails, whatever their steps, and the result again holds only true
values. The series grows exactly when the offer reaches back to its end.
-/
theorem offer_true [DecidableEq V] {f : Nat → V} (vals : List V) :
    ∀ {x : Series V} {first : Nat}, x.Follows f → ValuesFrom f first vals →
      ∃ y, x.offer first vals = some y ∧ y.Follows f ∧ y.start = x.start ∧
        y.stop = if first ≤ x.stop then max x.stop (first + vals.length) else x.stop := by
  induction vals with
  | nil =>
    intro x first hx _
    refine ⟨x, rfl, hx, rfl, ?_⟩
    simp; omega
  | cons v vs ih =>
    intro x first hx hv
    have head : v = f first := by simpa using hv 0 v (by simp)
    have tail : ValuesFrom f (first + 1) vs := by
      intro i w hw
      have := hv (i + 1) w (by simpa using hw)
      rw [this]; congr 1; omega
    unfold offer
    split
    · next gap => exact ⟨x, rfl, hx, rfl, by rw [ite_eq_right (by omega)]⟩
    · split
      · next hstop =>
        obtain ⟨y, h₁, h₂, h₃, h₄⟩ := ih (x := x.push v) (hx.push (by rw [head, hstop])) tail
        refine ⟨y, h₁, h₂, by simpa using h₃, ?_⟩
        rw [h₄]; simp only [stop_push, List.length_cons]; split <;> split <;> omega
      · next hle hne =>
        have hold : ¬ (x.start ≤ first ∧ x.get? first ≠ some v) := by
          rintro ⟨h₁, h₂⟩
          obtain ⟨w, hw⟩ := get?_isSome h₁ (show first < x.stop by omega)
          exact h₂ (by rw [hw, hx.get? hw, head])
        rw [ite_eq_right hold]
        obtain ⟨y, h₁, h₂, h₃, h₄⟩ := ih (x := x) hx tail
        refine ⟨y, h₁, h₂, h₃, ?_⟩
        rw [h₄]; simp only [List.length_cons]; split <;> split <;> omega

end Series
end Freshet
