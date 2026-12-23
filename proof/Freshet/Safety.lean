import Freshet.Each

/-!
# Safety: no value is ever wrong

`Right` says that every value, state and checkpoint anywhere in the cluster is the one the sequential computation
gives. It holds initially and every transition preserves it, so it holds in every reachable state. The reason is
short: an owner steps from the right state with the right inputs, and everything else only copies.

It holds for every choice of `Rules`: leaving a rule out can stop a run, never falsify it.
-/

namespace Freshet

variable {P S V : Type}

structure RightCheckpoint (sc : Scenario P S V) (p : P) (c : Checkpoint S V) : Prop where
  due : sc.SavePoint c.step
  inTime : c.step ≤ sc.steps
  state : c.state = sc.state p c.step
  carry : c.carry.Follows (sc.value p)
  /-- The carry reaches up to the checkpoint, so nothing is missing between it and the first value computed from
  there. -/
  whole : sc.below p ≠ none → c.carry.stop = c.step

structure RightOwner (sc : Scenario P S V) (store : P → List (Checkpoint S V)) (o : Owner P S V) : Prop where
  inTime : o.step ≤ sc.steps
  state : o.state = sc.state o.part o.step
  inbox : ∀ u, sc.below u = some o.part → (o.inbox u).Follows (sc.value u)
  /-- Inputs are kept from the current step on. -/
  current : ∀ u, sc.below u = some o.part → (o.inbox u).start = o.step
  outbox : o.outbox.Follows (sc.value o.part)
  /-- The outbox has everything up to the current step, except what was released. -/
  whole : sc.below o.part ≠ none → o.outbox.stop = o.step
  answer : ∀ c, o.answer = some (some c) → c ∈ store o.part
  saving : ∀ c, o.saving = some c → RightCheckpoint sc o.part c
  agrees : o.diverged = false

def RightMsg (sc : Scenario P S V) : Msg P V → Prop
  | .flow u _ first vals => ValuesFrom (sc.value u) first vals
  | .need .. => True

/-- Everything in the cluster is right. -/
def Right (sc : Scenario P S V) (s : Cluster P S V) : Prop :=
  Each (RightCheckpoint sc) (RightOwner sc s.store) (RightMsg sc) s

/-! ## Each thing an owner does keeps it right -/

theorem RightOwner.fresh (sc : Scenario P S V) (store : P → List (Checkpoint S V)) (p : P) :
    RightOwner sc store (.fresh sc p) where
  inTime := Nat.zero_le _
  state := rfl
  inbox _ _ := Series.follows_nil _ _
  current _ _ := rfl
  outbox := Series.follows_nil _ _
  whole _ := rfl
  answer _ h := by cases h
  saving _ h := by cases h
  agrees := rfl

/-- Stepping from the right state with the right inputs gives the right state and the right value. -/
theorem compute_right (sc : Scenario P S V) (p : P) (s : Nat) :
    sc.compute p s (sc.state p s) (fun u _ => sc.value u s) = (sc.state p (s + 1), sc.value p s) := by
  have hv : sc.value p s = (sc.compute p s (sc.state p s) (fun u _ => sc.value u s)).2 := by
    simp only [Scenario.value, Scenario.state]; rw [Scenario.flows]
  rw [hv]; rfl

theorem RightOwner.advance {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) (more : o.step < sc.steps) {inputs : (u : P) → sc.below u = some o.part → V}
    (hi : ∀ u h, (o.inbox u).get? o.step = some (inputs u h)) :
    RightOwner sc store (o.advance sc (sc.compute o.part o.step o.state inputs)) := by
  have hin : inputs = fun u _ => sc.value u o.step := by
    funext u hu; exact (h.inbox u hu).get? (hi u hu)
  rw [hin, h.state, compute_right]
  exact {
    inTime := more
    state := rfl
    inbox := fun u hu => (h.inbox u hu).dropBefore _
    current := by
      intro u hu
      have := h.current u hu
      have := (Series.range_of_get? (hi u hu)).2
      simp only [Owner.advance, Series.start_dropBefore]; omega
    outbox := by
      simp only [Owner.advance]
      split
      · exact h.outbox
      · next hb => exact h.outbox.push (by rw [h.whole hb])
    whole := by
      intro hb
      have hb : sc.below o.part ≠ none := hb
      simp only [Owner.advance, hb, ite_false, Series.stop_push, h.whole hb]
    answer := h.answer
    saving := h.saving
    agrees := h.agrees }

theorem RightOwner.checkpoint {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) (hd : o.Due sc) : RightCheckpoint sc o.part o.checkpoint :=
  ⟨hd.1, h.inTime, h.state, h.outbox, h.whole⟩

theorem RightOwner.resume {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) (hs : ∀ p, ∀ c ∈ store p, RightCheckpoint sc p c)
    {found : Option (Checkpoint S V)} (hf : o.answer = some found) : RightOwner sc store (o.resume found) := by
  have stay : RightOwner sc store { o with loaded := true, answer := none } :=
    ⟨h.inTime, h.state, h.inbox, h.current, h.outbox, h.whole, (by intro c hc; cases hc), h.saving, h.agrees⟩
  cases found with
  | none => exact stay
  | some c =>
    have hc := hs _ c (h.answer c hf)
    simp only [Owner.resume]
    split
    · exact {
        inTime := hc.inTime
        state := hc.state
        inbox := fun _ _ => Series.follows_nil _ _
        current := fun _ _ => rfl
        outbox := hc.carry
        whole := hc.whole
        answer := by intro d hd; cases hd
        saving := h.saving
        agrees := h.agrees }
    · exact stay

/-- How far the outbox was sent does not matter. -/
theorem RightOwner.withSent {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) (n : Nat) : RightOwner sc store { o with sent := n } :=
  ⟨h.inTime, h.state, h.inbox, h.current, h.outbox, h.whole, h.answer, h.saving, h.agrees⟩

theorem RightOwner.release {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) (d : Nat) : RightOwner sc store (o.release d) :=
  { h with outbox := h.outbox.dropBefore d, whole := fun hb => (Series.stop_dropBefore _ _).trans (h.whole hb) }

/-- What an owner sends is right, provided it does not start before the outbox does. -/
theorem RightOwner.flowFrom {sc : Scenario P S V} {store : P → List (Checkpoint S V)} {o : Owner P S V}
    (h : RightOwner sc store o) {first : Nat} (hf : o.outbox.start ≤ first ∨ o.outbox.stop ≤ o.outbox.start) :
    RightMsg sc (o.flowFrom first) := by
  rcases hf with hf | hf
  · exact h.outbox.since hf
  · simp only [Owner.flowFrom, RightMsg, Series.since_of_empty hf]
    intro i v hv; simp at hv

/-! ## The invariant -/

theorem Right.trouble {sc : Scenario P S V} {s s' : Cluster P S V} (h : Right sc s) (t : Trouble sc s s') :
    Right sc s' := by
  have key : Each (RightCheckpoint sc) (RightOwner sc s.store) (RightMsg sc) s' := by
    refine Each.trouble h t (RightOwner.fresh sc _) ?_
    intro u kept first vals more hm
    constructor
    · intro i v hv
      refine hm i v ?_
      rw [List.getElem?_append_left (List.getElem?_eq_some_iff.mp hv).1]; exact hv
    · intro i v hv
      have := hm (vals.length + i) v (by rw [List.getElem?_append_right (by omega)]; simpa using hv)
      rw [this]; congr 1; omega
  have : s'.store = s.store := by cases t <;> rfl
  unfold Right; rw [this]; exact key

variable [DecidableEq P] [DecidableEq V]

theorem Right.work {sc : Scenario P S V} {R : Rules} {who : Option Nat} {s s' : Cluster P S V} (h : Right sc s)
    (w : Work sc R who s s') : Right sc s' := by
  cases w with
  | read ho _ _ =>
    refine Each.set h ?_
    have r := h.owners _ _ ho
    exact { r with answer := by intro c hc; simp at hc; exact newest_mem hc }
  | load ho _ ha => exact Each.set h ((h.owners _ _ ho).resume h.stored ha)
  | step inputs ho _ more _ _ hi => exact Each.set h ((h.owners _ _ ho).advance more hi)
  | capture ho _ hd _ =>
    have r := h.owners _ _ ho
    refine Each.save (Each.set h ?_) (r.checkpoint hd)
    exact { r with saving := by intro c hc; simp at hc; subst hc; exact r.checkpoint hd }
  | retry ho hc => exact Each.save h ((h.owners _ _ ho).saving _ hc)
  | @commit _ p c hc _ =>
    refine Each.imp (Each.write h hc) (fun _ _ r => r) (fun o r => ?_) (fun _ r => r)
    refine { r with answer := ?_ }
    intro d hd
    have := r.answer d hd
    simp only [Cluster.write]
    split
    · exact List.mem_cons_of_mem _ this
    · exact this
  | confirm ho hc _ _ _ =>
    have r := h.owners _ _ ho
    refine Each.post (Each.set h ?_) ?_
    · exact { r with saving := by intro c hc; cases hc }
    · intro m hm
      obtain ⟨u, _, rfl⟩ := List.mem_map.mp hm
      trivial
  | clash ho hc hd hs hne =>
    -- Impossible: both states are the sequential one.
    have r₁ := (h.owners _ _ ho).saving _ hc
    have r₂ := h.stored _ _ hd
    exact absurd (by rw [r₁.state, r₂.state, hs]) hne
  | push ho _ _ _ =>
    have r := h.owners _ _ ho
    refine Each.post (Each.set h (r.withSent _)) ?_
    intro m hm; simp at hm; subst hm
    exact r.flowFrom (.inl (by omega))
  | ask ho _ _ _ _ => exact Each.post h (by intro m hm; simp at hm; subst hm; trivial)
  | probe _ ho _ _ =>
    have r := h.owners _ _ ho
    refine Each.post (Each.set h (r.withSent _)) ?_
    intro m hm; simp at hm; subst hm
    exact r.flowFrom (by omega)
  | overtaken _ ho _ _ hn _ =>
    have r := h.owners _ _ ho
    exact Each.set (Each.rest h hn) { r with answer := by intro c hc; cases hc }
  | @accept _ i o u kept first vals before after x ho _ hu hn _ hx =>
    have r := h.owners _ _ ho
    obtain ⟨y, hy, hf, hst, _⟩ := Series.offer_true vals (r.inbox u hu) (Each.message h hn)
    obtain rfl : x = y := by rw [hx] at hy; exact Option.some.inj hy
    refine Each.post (Each.set (Each.rest h hn) ?_) ?_
    · refine { r with inbox := ?_, current := ?_ } <;> intro w hw <;> simp only [Owner.setInbox] <;> split
      · next e => subst e; exact hf
      · exact r.inbox w hw
      · rw [hst]; exact r.current u hu
      · exact r.current w hw
    · intro m hm
      split at hm
      · simp at hm; subst hm; trivial
      · cases hm
  | mismatch ho _ hu hn _ hx =>
    -- Impossible: true values never contradict true values.
    obtain ⟨y, hy, _⟩ := Series.offer_true _ ((h.owners _ _ ho).inbox _ hu) (Each.message h hn)
    rw [hx] at hy; cases hy
  | @need _ i o next saved resend before after ho _ hn =>
    have r := h.owners _ _ ho
    have r' := r.release saved
    refine Each.post (Each.set (Each.rest h hn) (r'.withSent _)) ?_
    intro m hm
    simp only [answerTo] at hm
    split at hm
    · simp at hm; subst hm
      exact r'.flowFrom (.inl (by omega))
    · cases hm

/-- **Theorem 1.** In every reachable state, every value, state and checkpoint is right. -/
theorem safety {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) : Right sc s := by
  induction h with
  | start => exact Each.start
  | next _ st ih =>
    cases st with
    | work w => exact ih.work w
    | trouble t => exact ih.trouble t

/-! ## What follows for someone who looks at the store -/

/-- Two checkpoints of the same partition and step have the same state, whoever made them, stored or not. -/
theorem checkpoints_agree {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {p : P}
    {c d : Checkpoint S V} (hc : c ∈ s.store p ∨ (p, c) ∈ s.saves) (hd : d ∈ s.store p ∨ (p, d) ∈ s.saves)
    (he : c.step = d.step) : c.state = d.state := by
  have right : ∀ {e : Checkpoint S V}, e ∈ s.store p ∨ (p, e) ∈ s.saves → e.state = sc.state p e.step :=
    fun he => (he.elim ((safety h).stored p _) ((safety h).saves p _)).state
  rw [right hc, right hd, he]

/-- A finished partition holds exactly the result of the sequential computation. -/
theorem finished_right {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {p : P}
    {c : Checkpoint S V} (hc : c ∈ s.store p) (he : c.step = sc.steps) : c.state = sc.state p sc.steps := by
  rw [((safety h).stored p c hc).state, he]

/-- No owner ever reports that the run diverged. -/
theorem never_diverged {sc : Scenario P S V} {R : Rules} {s : Cluster P S V} (h : Reachable sc R s) {i : Nat}
    {o : Owner P S V} (ho : s.Has i o) : o.diverged = false := ((safety h).owners i o ho).agrees

end Freshet
