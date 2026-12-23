import Freshet.Examples

/-!
# Every rule is needed

Three rules were missing from earlier versions of the engine, and simulation found a run that hung for each. Here are
such runs in the model. For each rule there is a reachable state in which every partition has a live owner, and from
which no continuation finishes the river, whatever the owners do. Together with theorem 3: the protocol is free of
deadlock exactly if it has all three rules (`no_deadlock_iff`).

All examples use a river of two partitions and a window of four intervals, as in the engine.
-/

namespace Freshet

/-- Theorem 3 as a property of the rules: from every reachable state, any choice of live owners can finish, now with
everybody else free to help. -/
def NoDeadlock (R : Rules) : Prop :=
  ∀ (P S V : Type) [DecidableEq P] [DecidableEq V] (sc : Scenario P S V) (s : Cluster P S V), Reachable sc R s →
    ∀ who : P → Nat, (∀ p, ∃ o, s.Has (who p) o ∧ o.part = p) →
      ∃ s', Calm sc R (fun _ => True) s s' ∧ ∀ p, Finished sc s' p (who p)

namespace Mistakes

open Examples Part Event

/-- An invariant of the workers' transitions holds after every calm continuation. -/
theorem calm_invariant {sc : Scenario Part Nat Nat} {R : Rules} {who : Nat → Prop} {I : Cluster Part Nat Nat → Prop}
    (keeps : ∀ {w s s'}, I s → Work sc R w s s' → I s') {s s' : Cluster Part Nat Nat} (hs : I s)
    (g : Calm sc R who s s') : I s' := by
  induction g with
  | refl => exact hs
  | tail _ w _ ih => exact keeps ih w

/-- The partition of every chosen owner is the right one. -/
def chosen (who : Part → Nat) (s : Cluster Part Nat Nat) : Bool :=
  (s.owner? (who upper)).any (·.part = upper) && (s.owner? (who lower)).any (·.part = lower)

theorem chosen_sound {who : Part → Nat} {s : Cluster Part Nat Nat} (h : chosen who s = true) :
    ∀ p, ∃ o, s.Has (who p) o ∧ o.part = p := by
  simp only [chosen, Bool.and_eq_true, Option.any_eq_true, decide_eq_true_eq] at h
  obtain ⟨⟨o, ho, hp⟩, ⟨o', ho', hp'⟩⟩ := h
  intro p
  cases p
  · exact ⟨o, Cluster.has_of_owner? ho, hp⟩
  · exact ⟨o', Cluster.has_of_owner? ho', hp'⟩

/-! ## Without rule 6: overtaken -/

namespace Overtaken

/-- Two steps, a checkpoint after each. -/
def sc : Scenario Part Nat Nat := river 2 1 (by decide) (by decide)

/-- Owner 2 takes over `lower` and starts from nothing, just before the checkpoint of the former owner 1 lands. Owner 0
hears of that checkpoint and drops value 0, which 2 still needs. Then 1 dies. -/
def events : List (Event Part) := [
  .takeOver upper, .takeOver lower, .read 0, .load 0, .read 1, .load 1,
  .step 0, .push 0, .capture 0, .commit 0, .confirm 0,
  .deliver 0 1, .step 1, .capture 1, .takeOver lower, .read 2, .load 2,
  .commit 0, .confirm 1, .deliver 0 0, .crash 1]

def who : Part → Nat | upper => 0 | lower => 2

/-- `lower` waits for value 0, and nobody has it any more. -/
def StuckOwner (o : Owner Part Nat Nat) : Prop :=
  o.loaded = true ∧ (o.part = upper → 1 ≤ o.outbox.start) ∧
    (o.part = lower → o.step = 0 ∧ o.inbox upper = ⟨0, []⟩ ∧ o.saving = none ∧ o.saved = 0)

def StuckMsg : Msg Part Nat → Prop
  | .flow u _ first _ => u = upper → 1 ≤ first
  | .need .. => True

instance (o : Owner Part Nat Nat) : Decidable (StuckOwner o) := inferInstanceAs (Decidable (_ ∧ _ ∧ _))
instance (m : Msg Part Nat) : Decidable (StuckMsg m) := by cases m <;> simp only [StuckMsg] <;> infer_instance

def Stuck (s : Cluster Part Nat Nat) : Prop := Each (fun _ _ => True) StuckOwner StuckMsg s

theorem Stuck.work {R : Rules} (hR : R.overtaken = false) {w : Option Nat} {s s' : Cluster Part Nat Nat} (h : Stuck s)
    (hw : Work sc R w s s') : Stuck s' := by
  cases hw with
  | read ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | load ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | @step _ i o inputs ho _ _ _ _ hi =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    refine Each.set h ⟨hl, ?_, ?_⟩
    · intro hp
      simp only [Owner.advance]; split
      · exact hu hp
      · exact hu hp
    · intro hp
      have hp : o.part = lower := hp
      have := hi upper (by rw [hp]; rfl)
      rw [(hd hp).1, (hd hp).2.1] at this; cases this
  | @capture _ i o ho _ hdue _ =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    refine Each.save (Each.set h ?_) trivial
    refine ⟨hl, hu, ?_⟩
    intro hp
    have := hdue.1.1
    rw [(hd hp).1] at this; cases this
  | retry _ _ => exact Each.save h trivial
  | commit hc _ => exact Each.write h hc
  | confirm ho hc _ _ _ =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    refine Each.post (Each.set h ?_) ?_
    · refine ⟨hl, hu, ?_⟩
      intro hp; rw [(hd hp).2.2.1] at hc; cases hc
    · intro m hm; obtain ⟨u, _, rfl⟩ := List.mem_map.mp hm; trivial
  | @clash _ i o _ _ ho _ _ _ _ =>
    have k : StuckOwner { o with diverged := true } := h.owners i o ho
    exact Each.set h k
  | push ho _ _ _ =>
    have k := h.owners _ _ ho
    refine Each.post (Each.set h ?_) ?_
    · exact k
    · intro m hm; simp at hm; subst hm
      intro hp; have := k.2.1 hp; omega
  | ask _ _ _ _ _ => exact Each.post h (by intro m hm; simp at hm; subst hm; trivial)
  | probe _ _ _ hb =>
    -- The window is wider than the whole run.
    have h₁ : _ < 2 := hb.1
    have h₂ : 4 ≤ _ := hb.2.2
    omega
  | overtaken hr _ _ _ _ _ => rw [hR] at hr; cases hr
  | @accept _ i o u kept first vals before after x ho _ hu hn _ hx =>
    obtain ⟨hl, hup, hd⟩ := h.owners _ _ ho
    refine Each.post (Each.set (Each.rest h hn) ?_) ?_
    · refine ⟨hl, hup, ?_⟩
      intro hp
      obtain ⟨h₁, h₂, h₃⟩ := hd hp
      refine ⟨h₁, ?_, h₃⟩
      have hu : u = upper := by cases u <;> simp_all [sc, river]
      subst hu
      have far : 1 ≤ first := Each.message h hn rfl
      rw [h₂] at hx
      have : x = ⟨0, []⟩ := by
        cases vals with
        | nil => cases hx; rfl
        | cons v vs => simpa [Series.offer, Series.stop, show 0 < first from far] using hx.symm
      simpa [Owner.setInbox] using this
    · intro m hm; split at hm
      · simp at hm; subst hm; trivial
      · cases hm
  | @mismatch _ i o _ _ _ _ _ _ ho _ _ hn _ _ =>
    have k : StuckOwner { o with diverged := true } := h.owners i o ho
    exact Each.set (Each.rest h hn) k
  | @need _ i o next saved resend before after ho _ hn =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    have hu' : o.part = upper → 1 ≤ (o.release saved).outbox.start := by
      intro hp; have := hu hp; simp only [Owner.release, Series.start_dropBefore]; omega
    refine Each.post (Each.set (Each.rest h hn) ?_) ?_
    · exact ⟨hl, hu', hd⟩
    · intro m hm
      simp only [answerTo] at hm
      split at hm
      · simp at hm; subst hm
        intro hp; have := hu' hp; omega
      · cases hm

/-- The state is reachable, every partition has a live owner, and `lower` is never finished. -/
theorem hangs {R : Rules} (hR : R.overtaken = false) : ∃ s, Reachable sc R s ∧
    (∀ p, ∃ o, s.Has (who p) o ∧ o.part = p) ∧
    ∀ s', Calm sc R (fun _ => True) s s' → ∀ i, ¬ Finished sc s' lower i := by
  obtain ⟨s, hs, hc⟩ := reachable_with (sc := sc) (R := R) events
    (check := fun s => checkEach sc (fun _ _ => True) StuckOwner StuckMsg s && chosen who s)
    (by obtain ⟨a, b, c⟩ := R; cases hR; cases b <;> cases c <;> decide)
  simp only [Bool.and_eq_true] at hc
  refine ⟨s, hs, chosen_sound hc.2, ?_⟩
  intro s' g i ⟨⟨o, ho, hp, hsaved⟩, _⟩
  have := ((calm_invariant (Stuck.work hR) (checkEach_sound hc.1) g).owners i o ho).2.2 hp
  rw [this.2.2.2] at hsaved; cases hsaved

end Overtaken

/-! ## Without rule 8: probe -/

namespace Probe

/-- Five steps, a checkpoint after each. -/
def sc : Scenario Part Nat Nat := river 5 1 (by decide) (by decide)

/-- Owner 0 fills its window, saving as it goes, before `lower` has saved anything. Then `lower` moves, the window
opens, and 0 sends its last value but dies before saving its end. `lower` finishes; what it says on the way is lost or
finds nobody. Owner 2 takes over `upper` from the checkpoint at step 4, whose carry still has everything: its window
is closed. -/
def events : List (Event Part) := [
  .takeOver upper, .takeOver lower, .read 0, .load 0, .read 1, .load 1,
  .step 0, .capture 0, .commit 0, .confirm 0,
  .step 0, .capture 0, .commit 0, .confirm 0,
  .step 0, .capture 0, .commit 0, .confirm 0,
  .step 0, .capture 0, .commit 0, .confirm 0, .push 0,
  .deliver 0 1, .step 1, .capture 1, .commit 0, .confirm 1, .deliver 0 0,
  .step 0, .push 0, .crash 0, .deliver 0 1,
  .step 1, .capture 1, .commit 0, .confirm 1, .lose 0,
  .step 1, .capture 1, .commit 0, .confirm 1, .lose 0,
  .step 1, .capture 1, .commit 0, .confirm 1, .lose 0,
  .step 1, .capture 1, .commit 0, .confirm 1, .lose 0,
  .takeOver upper, .read 2, .load 2]

def who : Part → Nat | upper => 2 | lower => 1

/-- `upper` waits at its window; `lower` is finished and has nothing to ask. -/
def StuckOwner (o : Owner Part Nat Nat) : Prop :=
  o.loaded = true ∧ o.saving = none ∧
    (o.part = upper → o.step = 4 ∧ o.captured = 4 ∧ o.saved = 4 ∧ o.outbox.start = 0 ∧ o.outbox.stop ≤ o.sent) ∧
    (o.part = lower → o.step = 5 ∧ o.captured = 5)

instance (o : Owner Part Nat Nat) : Decidable (StuckOwner o) := inferInstanceAs (Decidable (_ ∧ _ ∧ _ ∧ _))

/-- No message is on its way, and the store has carried out every request. -/
def Stuck (s : Cluster Part Nat Nat) : Prop :=
  Each (fun p c => ∃ d ∈ s.store p, d.step = c.step) StuckOwner (fun _ => False) s

/-- Nobody can do anything at all. -/
theorem Stuck.dead {R : Rules} (hR : R.probe = false) {w : Option Nat} {s s' : Cluster Part Nat Nat} (h : Stuck s) :
    ¬ Work sc R w s s' := by
  intro hw
  cases hw with
  | read ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | load ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | @step _ i o inputs ho _ more open_ _ _ =>
    obtain ⟨_, _, hu, hd⟩ := h.owners _ _ ho
    cases hp : o.part with
    | upper =>
      obtain ⟨h₁, _, _, h₂, _⟩ := hu hp
      refine open_ ⟨more, by rw [hp]; simp [sc, river], ?_⟩
      show 4 ≤ _; omega
    | lower => have : o.step < 5 := more; have := (hd hp).1; omega
  | @capture _ i o ho _ due _ =>
    obtain ⟨_, _, hu, hd⟩ := h.owners _ _ ho
    have := due.2
    cases hp : o.part with
    | upper => have := hu hp; omega
    | lower => have := hd hp; omega
  | retry ho hc => rw [(h.owners _ _ ho).2.1] at hc; cases hc
  | commit hc new => obtain ⟨d, hd, he⟩ := h.saves _ _ hc; exact new d hd he
  | confirm ho hc _ _ _ => rw [(h.owners _ _ ho).2.1] at hc; cases hc
  | clash ho hc _ _ _ => rw [(h.owners _ _ ho).2.1] at hc; cases hc
  | @push _ i o ho _ hb unsent =>
    cases hp : o.part with
    | upper => have := (h.owners _ _ ho).2.2.1 hp; omega
    | lower => rw [hp] at hb; exact hb rfl
  | @ask _ i o u ho _ hu more _ =>
    cases hp : o.part with
    | upper => rw [hp] at hu; cases u <;> cases hu
    | lower => have : o.step < 5 := more; have := ((h.owners _ _ ho).2.2.2 hp).1; omega
  | probe hr _ _ _ => rw [hR] at hr; cases hr
  | overtaken _ _ _ _ hn _ => exact Each.message h hn
  | accept _ _ _ hn _ _ => exact Each.message h hn
  | mismatch _ _ _ hn _ _ => exact Each.message h hn
  | need _ _ hn => exact Each.message h hn

/-- The state is reachable, every partition has a live owner, `upper` is not finished, and no transition is possible. -/
theorem hangs {R : Rules} (hR : R.probe = false) : ∃ s, Reachable sc R s ∧
    (∀ p, ∃ o, s.Has (who p) o ∧ o.part = p) ∧
    (∀ w s', ¬ Work sc R w s s') ∧ ∀ i, ¬ Finished sc s upper i := by
  obtain ⟨s, hs, hc⟩ := reachable_with (sc := sc) (R := R) events
    (check := fun s => checkEach sc (fun p c => ∃ d ∈ s.store p, d.step = c.step) StuckOwner (fun _ => False) s &&
      chosen who s)
    (by obtain ⟨a, b, c⟩ := R; cases hR; cases a <;> cases c <;> decide)
  simp only [Bool.and_eq_true] at hc
  have stuck : Stuck s := checkEach_sound hc.1
  refine ⟨s, hs, chosen_sound hc.2, fun _ _ => stuck.dead hR, ?_⟩
  intro i ⟨⟨o, ho, hp, hsaved⟩, _⟩
  have h₁ := ((stuck.owners i o ho).2.2.1 hp).2.2.1
  have h₂ : o.saved = 5 := hsaved
  omega

end Probe

/-! ## Without `kept` in empty messages -/

namespace EmptyFlow

/-- A single step. -/
def sc : Scenario Part Nat Nat := river 1 1 (by decide) (by decide)

/-- As in `Overtaken`, but owner 0 is at its end and drops everything it has. There is no value left to send, so nothing
tells owner 2 that it was overtaken. The store has the final checkpoint of `lower`, but its owner never learns of it. -/
def events : List (Event Part) := [
  .takeOver upper, .takeOver lower, .read 0, .load 0, .read 1, .load 1,
  .step 0, .push 0, .deliver 0 1, .step 1, .capture 1, .takeOver lower, .read 2, .load 2,
  .commit 0, .confirm 1, .deliver 0 0, .crash 1]

def who : Part → Nat | upper => 0 | lower => 2

def StuckOwner (o : Owner Part Nat Nat) : Prop :=
  o.loaded = true ∧ (o.part = upper → o.step = 1 ∧ o.outbox = ⟨1, []⟩ ∧ 1 ≤ o.sent) ∧
    (o.part = lower → o.step = 0 ∧ o.inbox upper = ⟨0, []⟩ ∧ o.outbox = ⟨0, []⟩ ∧ o.saving = none ∧ o.saved = 0)

/-- No values are on their way, only requests. -/
def StuckMsg : Msg Part Nat → Prop
  | .flow .. => False
  | .need .. => True

instance (o : Owner Part Nat Nat) : Decidable (StuckOwner o) := inferInstanceAs (Decidable (_ ∧ _ ∧ _))
instance (m : Msg Part Nat) : Decidable (StuckMsg m) := by cases m <;> simp only [StuckMsg] <;> infer_instance

def Stuck (s : Cluster Part Nat Nat) : Prop := Each (fun _ _ => True) StuckOwner StuckMsg s

theorem Stuck.work {R : Rules} (hR : R.emptyFlow = false) {w : Option Nat} {s s' : Cluster Part Nat Nat} (h : Stuck s)
    (hw : Work sc R w s s') : Stuck s' := by
  cases hw with
  | read ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | load ho hl _ => rw [(h.owners _ _ ho).1] at hl; cases hl
  | @step _ i o inputs ho _ more _ _ hi =>
    obtain ⟨_, hu, hd⟩ := h.owners _ _ ho
    exfalso
    cases hp : o.part with
    | upper => have : o.step < 1 := more; have := (hu hp).1; omega
    | lower =>
      have := hi upper (by rw [hp]; rfl)
      rw [(hd hp).1, (hd hp).2.1] at this; cases this
  | @capture _ i o ho _ due _ =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    refine Each.save (Each.set h ?_) trivial
    refine ⟨hl, hu, ?_⟩
    intro hp
    have := due.1.1
    rw [(hd hp).1] at this; cases this
  | retry _ _ => exact Each.save h trivial
  | commit hc _ => exact Each.write h hc
  | confirm ho hc _ _ _ =>
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    refine Each.post (Each.set h ?_) ?_
    · refine ⟨hl, hu, ?_⟩
      intro hp; rw [(hd hp).2.2.2.1] at hc; cases hc
    · intro m hm; obtain ⟨u, _, rfl⟩ := List.mem_map.mp hm; trivial
  | @clash _ i o _ _ ho _ _ _ _ =>
    have k : StuckOwner { o with diverged := true } := h.owners i o ho
    exact Each.set h k
  | @push _ i o ho _ hb unsent =>
    exfalso
    cases hp : o.part with
    | upper =>
      obtain ⟨_, h₁, h₂⟩ := (h.owners _ _ ho).2.1 hp
      rw [h₁] at unsent; simp only [Series.stop, List.length_nil] at unsent; omega
    | lower => rw [hp] at hb; exact hb rfl
  | ask _ _ _ _ _ => exact Each.post h (by intro m hm; simp at hm; subst hm; trivial)
  | probe _ _ _ hb =>
    have h₁ : _ < 1 := hb.1
    have h₂ : 4 ≤ _ := hb.2.2
    omega
  | overtaken _ _ _ _ hn _ => exact (Each.message h hn).elim
  | accept _ _ _ hn _ _ => exact (Each.message h hn).elim
  | mismatch _ _ _ hn _ _ => exact (Each.message h hn).elim
  | @need _ i o next saved resend before after ho _ hn =>
    -- The heart of the matter: the outbox is empty, so the owner stays silent.
    obtain ⟨hl, hu, hd⟩ := h.owners _ _ ho
    have same : (o.release saved).outbox = o.outbox ∧ o.outbox.vals = [] := by
      cases hp : o.part with
      | upper =>
        rw [Owner.release, (hu hp).2.1]
        simp only [Series.dropBefore, Series.stop, List.length_nil, List.drop_nil, and_true]
        congr 1; omega
      | lower =>
        rw [Owner.release, (hd hp).2.2.1]
        simp [Series.dropBefore, Series.stop]
    have silent : answerTo R (o.release saved) next resend = [] := by
      simp [answerTo, hR, same.1, Series.since, same.2]
    refine Each.post (Each.set (Each.rest h hn) ?_) ?_
    · simp only [silent, ite_true]
      refine ⟨hl, ?_, ?_⟩
      · intro hp; exact ⟨(hu hp).1, same.1.trans (hu hp).2.1, (hu hp).2.2⟩
      · intro hp; obtain ⟨h₁, h₂, h₃, h₄⟩ := hd hp; exact ⟨h₁, h₂, same.1.trans h₃, h₄⟩
    · rw [silent]; intro m hm; cases hm

/-- The state is reachable, every partition has a live owner, and no owner of `lower` ever knows that it is finished. -/
theorem hangs {R : Rules} (hR : R.emptyFlow = false) : ∃ s, Reachable sc R s ∧
    (∀ p, ∃ o, s.Has (who p) o ∧ o.part = p) ∧
    ∀ s', Calm sc R (fun _ => True) s s' → ∀ i, ¬ Finished sc s' lower i := by
  obtain ⟨s, hs, hc⟩ := reachable_with (sc := sc) (R := R) events
    (check := fun s => checkEach sc (fun _ _ => True) StuckOwner StuckMsg s && chosen who s)
    (by obtain ⟨a, b, c⟩ := R; cases hR; cases a <;> cases b <;> decide)
  simp only [Bool.and_eq_true] at hc
  refine ⟨s, hs, chosen_sound hc.2, ?_⟩
  intro s' g i ⟨⟨o, ho, hp, hsaved⟩, _⟩
  have := ((calm_invariant (Stuck.work hR) (checkEach_sound hc.1) g).owners i o ho).2.2 hp
  rw [this.2.2.2.2] at hsaved; cases hsaved

end EmptyFlow
end Mistakes

/-- More owners allowed to act, more continuations. -/
theorem Calm.weaken {P S V : Type} [DecidableEq P] [DecidableEq V] {sc : Scenario P S V} {R : Rules}
    {who who' : Nat → Prop} (hw : ∀ i, who i → who' i) {s s' : Cluster P S V} (h : Calm sc R who s s') :
    Calm sc R who' s s' := by
  induction h with
  | refl => exact .refl
  | tail _ w a ih => exact .tail ih w fun i hi => hw i (a i hi)

/-- **Every rule is needed, and together they are enough.** -/
theorem no_deadlock_iff (R : Rules) : NoDeadlock R ↔ R = .all := by
  constructor
  · intro free
    have h₁ : R.overtaken = true := by
      cases hR : R.overtaken with
      | true => rfl
      | false =>
        obtain ⟨s, hs, hw, hangs⟩ := Mistakes.Overtaken.hangs hR
        obtain ⟨s', g, hf⟩ := free _ _ _ _ s hs _ hw
        exact (hangs s' g _ (hf .lower)).elim
    have h₂ : R.probe = true := by
      cases hR : R.probe with
      | true => rfl
      | false =>
        obtain ⟨s, hs, hw, dead, hangs⟩ := Mistakes.Probe.hangs hR
        obtain ⟨s', g, hf⟩ := free _ _ _ _ s hs _ hw
        have : s' = s := by
          have still : ∀ {t}, Calm Mistakes.Probe.sc R (fun _ => True) s t → t = s := by
            intro t g
            induction g with
            | refl => rfl
            | tail _ w _ ih => subst ih; exact (dead _ _ w).elim
          exact still g
        subst this
        exact (hangs _ (hf .upper)).elim
    have h₃ : R.emptyFlow = true := by
      cases hR : R.emptyFlow with
      | true => rfl
      | false =>
        obtain ⟨s, hs, hw, hangs⟩ := Mistakes.EmptyFlow.hangs hR
        obtain ⟨s', g, hf⟩ := free _ _ _ _ s hs _ hw
        exact (hangs s' g _ (hf .lower)).elim
    cases R; simp_all [Rules.all]
  · rintro rfl P S V _ _ sc s hs who hw
    obtain ⟨s', g, hf⟩ := no_deadlock hs hw
    exact ⟨s', g.weaken fun _ _ => trivial, hf⟩

end Freshet
