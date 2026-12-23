import Freshet.Safety

/-!
# Nothing needed is lost

The partition above drops a value only after hearing that the one below is saved beyond it. `Kept` states this for
every place where the start of an outbox is recorded: live outboxes, the carry inside checkpoints, and messages. It
holds because a save is never undone and because every `saved` ever announced was true.

This too holds for every choice of `Rules`.
-/

namespace Freshet

variable {P S V : Type}

/-- The carry of a checkpoint of `p` starts no later than `D q`, where `q` is the partition below. -/
def KeptCheckpoint (sc : Scenario P S V) (D : P → Nat) (p : P) (c : Checkpoint S V) : Prop :=
  ∀ q, sc.below p = some q → c.carry.start ≤ D q

structure KeptOwner (sc : Scenario P S V) (D : P → Nat) (o : Owner P S V) : Prop where
  outbox : ∀ q, sc.below o.part = some q → o.outbox.start ≤ D q
  /-- What an owner believes to be saved is saved. -/
  saved : o.saved ≤ D o.part
  saving : ∀ c, o.saving = some c → KeptCheckpoint sc D o.part c

def KeptMsg (sc : Scenario P S V) (D : P → Nat) : Msg P V → Prop
  | .flow u kept _ _ => ∀ q, sc.below u = some q → kept ≤ D q
  | .need u _ saved _ => ∀ q, sc.below u = some q → saved ≤ D q

/-- How far each partition is durably saved. -/
def Cluster.savedUpTo (s : Cluster P S V) (p : P) : Nat := Freshet.savedUpTo (s.store p)

def Kept (sc : Scenario P S V) (s : Cluster P S V) : Prop :=
  Each (KeptCheckpoint sc s.savedUpTo) (KeptOwner sc s.savedUpTo) (KeptMsg sc s.savedUpTo) s

/-! ## The invariant -/

theorem KeptOwner.resume {sc : Scenario P S V} {s : Cluster P S V} {o : Owner P S V}
    (h : KeptOwner sc s.savedUpTo o) {found : Option (Checkpoint S V)}
    (hf : ∀ c, found = some c → KeptCheckpoint sc s.savedUpTo o.part c ∧ c.step ≤ s.savedUpTo o.part) :
    KeptOwner sc s.savedUpTo (o.resume found) := by
  cases found with
  | none => exact ⟨h.outbox, h.saved, h.saving⟩
  | some c =>
    simp only [Owner.resume]
    split
    · exact ⟨(hf c rfl).1, (hf c rfl).2, h.saving⟩
    · exact ⟨h.outbox, h.saved, h.saving⟩

theorem KeptOwner.withSent {sc : Scenario P S V} {D : P → Nat} {o : Owner P S V} (h : KeptOwner sc D o) (n : Nat) :
    KeptOwner sc D { o with sent := n } := ⟨h.outbox, h.saved, h.saving⟩

/-- What an owner says about its progress to a partition above is true. -/
theorem KeptOwner.needOf {sc : Scenario P S V} {D : P → Nat} {o : Owner P S V} (h : KeptOwner sc D o) {u : P}
    (hu : sc.below u = some o.part) (resend : Bool) : KeptMsg sc D (o.needOf u resend) := by
  intro q hq
  rw [hu] at hq; cases hq
  exact h.saved

theorem Kept.trouble {sc : Scenario P S V} {s s' : Cluster P S V} (h : Kept sc s) (t : Trouble sc s s') :
    Kept sc s' := by
  have key : Each (KeptCheckpoint sc s.savedUpTo) (KeptOwner sc s.savedUpTo) (KeptMsg sc s.savedUpTo) s' := by
    refine Each.trouble h t ?_ (fun _ _ _ _ _ hm => ⟨hm, hm⟩)
    intro p
    exact ⟨fun _ _ => Nat.zero_le _, Nat.zero_le _, by intro c hc; cases hc⟩
  have : s'.savedUpTo = s.savedUpTo := by cases t <;> rfl
  unfold Kept; rw [this]; exact key

variable [DecidableEq P] [DecidableEq V]

theorem Kept.work {sc : Scenario P S V} {R : Rules} {who : Option Nat} {s s' : Cluster P S V} (r : Right sc s)
    (h : Kept sc s) (w : Work sc R who s s') : Kept sc s' := by
  cases w with
  | read ho _ _ =>
    have k := h.owners _ _ ho
    exact Each.set h ⟨k.outbox, k.saved, k.saving⟩
  | load ho _ ha =>
    refine Each.set h ((h.owners _ _ ho).resume ?_)
    intro c hc; subst hc
    have := (r.owners _ _ ho).answer c ha
    exact ⟨h.stored _ c this, le_savedUpTo this⟩
  | step inputs ho _ _ _ _ _ =>
    have k := h.owners _ _ ho
    refine Each.set h ⟨?_, k.saved, k.saving⟩
    intro q hq
    have := k.outbox q hq
    simp only [Owner.advance]; split <;> simpa using this
  | @capture _ i o ho _ _ _ =>
    have k := h.owners _ _ ho
    -- The carry was an outbox a moment ago.
    have carry : KeptCheckpoint sc s.savedUpTo o.part o.checkpoint := k.outbox
    have k' : KeptOwner sc s.savedUpTo { o with captured := o.step, saving := some o.checkpoint } :=
      ⟨k.outbox, k.saved, by intro c hc; simp at hc; subst hc; exact carry⟩
    exact Each.save (Each.set h k') carry
  | retry ho hc => exact Each.save h ((h.owners _ _ ho).saving _ hc)
  | @commit _ p c hc _ =>
    have grow : ∀ q, s.savedUpTo q ≤ (s.write p c).savedUpTo q := savedUpTo_write s p c
    have ck : ∀ a d, KeptCheckpoint sc s.savedUpTo a d → KeptCheckpoint sc (s.write p c).savedUpTo a d :=
      fun _ _ k q hq => Nat.le_trans (k q hq) (grow q)
    refine Each.imp (Each.write h hc) ck ?_ ?_
    · intro o k
      exact ⟨fun q hq => Nat.le_trans (k.outbox q hq) (grow q), Nat.le_trans k.saved (grow _),
        fun d hd => ck _ _ (k.saving d hd)⟩
    · intro m k
      cases m <;> exact fun q hq => Nat.le_trans (k q hq) (grow q)
  | @confirm _ i o c d ho hc hd hs _ =>
    have k := h.owners _ _ ho
    -- The store has a checkpoint for this step, so the new `saved` is true.
    have k' : KeptOwner sc s.savedUpTo { o with saving := none, saved := max o.saved c.step } := by
      refine ⟨k.outbox, ?_, by intro c hc; cases hc⟩
      have : d.step ≤ s.savedUpTo o.part := le_savedUpTo hd
      have := k.saved
      simp only; omega
    refine Each.post (Each.set h k') ?_
    intro m hm
    obtain ⟨u, hu, rfl⟩ := List.mem_map.mp hm
    simp [Scenario.above] at hu
    exact k'.needOf hu.2 _
  | clash ho _ _ _ _ =>
    have k := h.owners _ _ ho
    exact Each.set h ⟨k.outbox, k.saved, k.saving⟩
  | push ho _ _ _ =>
    have k := h.owners _ _ ho
    refine Each.post (Each.set h (k.withSent _)) ?_
    intro m hm; simp at hm; subst hm; exact k.outbox
  | ask ho _ hu _ _ =>
    exact Each.post h (by intro m hm; simp at hm; subst hm; exact (h.owners _ _ ho).needOf hu _)
  | probe _ ho _ _ =>
    have k := h.owners _ _ ho
    refine Each.post (Each.set h (k.withSent _)) ?_
    intro m hm; simp at hm; subst hm; exact k.outbox
  | overtaken _ ho _ _ hn _ =>
    have k := h.owners _ _ ho
    exact Each.set (Each.rest h hn) ⟨k.outbox, k.saved, k.saving⟩
  | @accept _ i o u kept first vals before after x ho _ hu hn _ _ =>
    have k := h.owners _ _ ho
    have k' : KeptOwner sc s.savedUpTo (o.setInbox u x) := ⟨k.outbox, k.saved, k.saving⟩
    refine Each.post (Each.set (Each.rest h hn) k') ?_
    intro m hm
    split at hm
    · simp at hm; subst hm; exact k'.needOf hu _
    · cases hm
  | mismatch ho _ _ hn _ _ =>
    have k := h.owners _ _ ho
    exact Each.set (Each.rest h hn) ⟨k.outbox, k.saved, k.saving⟩
  | @need _ i o next saved resend before after ho _ hn =>
    have k := h.owners _ _ ho
    -- The only place where an outbox shrinks. The message says how far the partition below is saved, and that is true.
    have shrunk : ∀ q, sc.below o.part = some q → (o.release saved).outbox.start ≤ s.savedUpTo q := by
      intro q hq
      have h₁ := k.outbox q hq
      have h₂ : saved ≤ s.savedUpTo q := Each.message h hn q hq
      simp only [Owner.release, Series.start_dropBefore]; omega
    have k' : KeptOwner sc s.savedUpTo (o.release saved) := ⟨shrunk, k.saved, k.saving⟩
    refine Each.post (Each.set (Each.rest h hn) (k'.withSent _)) ?_
    intro m hm
    simp only [answerTo] at hm
    split at hm
    · simp at hm; subst hm; exact shrunk
    · cases hm

theorem kept {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) : Kept sc s := by
  induction h with
  | start => exact Each.start
  | next h st ih =>
    cases st with
    | work w => exact ih.work (safety h) w
    | trouble t => exact ih.trouble t

/-! ## In the words of `docs/protocol.md` -/

/-- Some copy of partition `u`'s outbox begins at step `k`: that of a live owner, the carry of a checkpoint that is
stored or on its way to the store, or the one a message tells of. All values before `k` have been dropped there. -/
inductive KeptFrom (s : Cluster P S V) (u : P) : Nat → Prop
  | owner {i o} : s.Has i o → o.part = u → KeptFrom s u o.outbox.start
  | stored {c} : c ∈ s.store u → KeptFrom s u c.carry.start
  | saving {c} : (u, c) ∈ s.saves → KeptFrom s u c.carry.start
  | message {k first vals} : .flow u k first vals ∈ s.net → KeptFrom s u k

/-- **Theorem 2.** For every partition with one below it, `kept` never exceeds the newest checkpoint of the one below.
-/
theorem kept_le_saved {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {u p : P}
    (hu : sc.below u = some p) {k : Nat} (hk : KeptFrom s u k) : k ≤ s.savedUpTo p := by
  cases hk with
  | owner ho hp => subst hp; exact ((kept h).owners _ _ ho).outbox p hu
  | stored hc => exact (kept h).stored _ _ hc p hu
  | saving hc => exact (kept h).saves _ _ hc p hu
  | message hm => exact (kept h).net _ hm p hu

/-- An owner has every input from its current step up to the first one it lacks. -/
theorem step_le_wants {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {i : Nat}
    {o : Owner P S V} (ho : s.Has i o) {u : P} (hu : sc.below u = some o.part) : o.step ≤ o.wants u := by
  have := ((safety h).owners i o ho).current u hu
  have := (o.inbox u).start_le_stop
  simp only [Owner.wants]; omega

/-- If an owner lacks a value that was dropped above, its own partition has a newer checkpoint than the owner's step,
and one from which nothing dropped is needed. Reloading (rule 6) therefore always gets it out. -/
theorem overtaken_has_checkpoint {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {i : Nat}
    {o : Owner P S V} (ho : s.Has i o) {u : P} (hu : sc.below u = some o.part) {k : Nat} (hk : KeptFrom s u k)
    (lacks : o.wants u < k) : ∃ c, newest (s.store o.part) = some c ∧ o.step < c.step ∧ k ≤ c.step := by
  have h₁ : k ≤ savedUpTo (s.store o.part) := kept_le_saved h hu hk
  have h₂ := step_le_wants h ho hu
  obtain ⟨c, hc, _, he⟩ := exists_savedUpTo (cs := s.store o.part) (by omega)
  exact ⟨c, hc, by omega, by omega⟩

/-- For any owner and any owner of a partition above it, the next value the first one lacks is there to be sent, or
not yet computed, or no longer needed because the first one's partition is saved beyond it. -/
theorem needed_value {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {i j : Nat}
    {o a : Owner P S V} (ho : s.Has i o) (ha : s.Has j a) (hu : sc.below a.part = some o.part) :
    a.outbox.get? (o.wants a.part) = some (sc.value a.part (o.wants a.part)) ∨ a.step ≤ o.wants a.part ∨
      ∃ c, newest (s.store o.part) = some c ∧ o.step < c.step ∧ a.outbox.start ≤ c.step := by
  have ra := (safety h).owners j a ha
  have hw := ra.whole (by simp [hu])
  by_cases h₁ : a.step ≤ o.wants a.part
  · exact .inr (.inl h₁)
  · by_cases h₂ : o.wants a.part < a.outbox.start
    · exact .inr (.inr (overtaken_has_checkpoint h ho hu (.owner ha rfl) h₂))
    · obtain ⟨v, hv⟩ := Series.get?_isSome (x := a.outbox) (s := o.wants a.part) (by omega) (by omega)
      exact .inl (by rw [hv, ra.outbox.get? hv])

end Freshet
