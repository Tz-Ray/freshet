import Freshet.Each

/-!
# Replaying a run

`replay` computes the state that a list of events leads to, or nothing if some event cannot happen. Every event is one
transition of the model (`exec_sound`), so a run that replays is a proof that its last state is reachable. The kernel
does the computing. This is how the examples and counterexamples are checked.
-/

namespace Freshet

variable {P S V : Type}

/-- A transition, named by who does it. `n` is a position in the list of messages or of requests to the store. -/
inductive Event (P : Type) where
  | takeOver (p : P)
  | crash (i : Nat)
  | lose (n : Nat)
  | duplicate (n : Nat)
  /-- Cuts message `n` after `k` values. -/
  | split (n k : Nat)
  | loseSave (n : Nat)
  | read (i : Nat)
  | load (i : Nat)
  | step (i : Nat)
  | capture (i : Nat)
  | retry (i : Nat)
  | commit (n : Nat)
  | confirm (i : Nat)
  | push (i : Nat)
  | ask (i : Nat) (u : P)
  | probe (i : Nat)
  /-- Owner `i` receives message `n`. -/
  | deliver (n i : Nat)

def Cluster.owner? (s : Cluster P S V) (i : Nat) : Option (Owner P S V) := s.owners[i]?.join

theorem Cluster.has_of_owner? {s : Cluster P S V} {i : Nat} {o : Owner P S V} (h : s.owner? i = some o) :
    s.Has i o := by
  simpa [Cluster.owner?, Cluster.Has, Option.join_eq_some_iff] using h

theorem cut {α : Type} {l : List α} {n : Nat} {a : α} (h : l[n]? = some a) : l = l.take n ++ a :: l.drop (n + 1) := by
  obtain ⟨hn, rfl⟩ := List.getElem?_eq_some_iff.mp h
  simp

variable [DecidableEq P] [DecidableEq S] [DecidableEq V]

instance (o : Owner P S V) : Decidable o.Running := inferInstanceAs (Decidable (_ ∧ _))
instance (sc : Scenario P S V) (o : Owner P S V) : Decidable (o.Due sc) := inferInstanceAs (Decidable (_ ∧ _))
instance (sc : Scenario P S V) (o : Owner P S V) : Decidable (o.Blocked sc) := inferInstanceAs (Decidable (_ ∧ _ ∧ _))

/-- The owner has all inputs for its next step. -/
def Ready (sc : Scenario P S V) (o : Owner P S V) : Prop :=
  ∀ u, sc.below u = some o.part → ((o.inbox u).get? o.step).isSome

instance (sc : Scenario P S V) (o : Owner P S V) : Decidable (Ready sc o) :=
  decidable_of_iff (∀ u ∈ sc.parts, sc.below u = some o.part → ((o.inbox u).get? o.step).isSome)
    ⟨fun h u => h u (sc.complete u), fun h u _ => h u⟩

/-- Owner `o` receives a message. The order of the cases is that of `Work.overtaken`, `accept` and `mismatch`. -/
def receive (sc : Scenario P S V) (R : Rules) (s : Cluster P S V) (i : Nat) (o : Owner P S V) :
    Msg P V → Option (Cluster P S V)
  | .flow u kept first vals =>
    if o.Running ∧ sc.below u = some o.part then
      if R.overtaken = true ∧ o.wants u < kept then some (s.set i { o with loaded := false, answer := none })
      else match (o.inbox u).offer first vals with
        | some x => some ((s.set i (o.setInbox u x)).post
            (if first < o.wants u then [(o.setInbox u x).needOf u false] else []))
        | none => some (s.set i { o with diverged := true })
    else none
  | .need p next saved resend =>
    if o.Running ∧ p = o.part then
      let o' := o.release saved
      let reply := answerTo R o' next resend
      some ((s.set i { o' with sent := if reply = [] then o'.sent else o'.outbox.stop }).post reply)
    else none

def exec (sc : Scenario P S V) (R : Rules) (s : Cluster P S V) : Event P → Option (Cluster P S V)
  | .takeOver p => some { s with owners := s.owners ++ [some (.fresh sc p)] }
  | .crash i => (s.owner? i).bind fun _ => some { s with owners := s.owners.set i none }
  | .lose n => s.net[n]?.bind fun _ => some { s with net := s.net.take n ++ s.net.drop (n + 1) }
  | .duplicate n => s.net[n]?.bind fun m => some (s.post [m])
  | .split n k => s.net[n]?.bind fun
    | .flow u kept first vals => some { s with
        net := s.net.take n ++ .flow u kept first (vals.take k) ::
          .flow u kept (first + (vals.take k).length) (vals.drop k) :: s.net.drop (n + 1) }
    | .need .. => none
  | .loseSave n => s.saves[n]?.bind fun _ => some { s with saves := s.saves.take n ++ s.saves.drop (n + 1) }
  | .read i => (s.owner? i).bind fun o =>
    if o.loaded = false ∧ o.answer = none then
      some (s.set i { o with answer := some (newest (s.store o.part)) })
    else none
  | .load i => (s.owner? i).bind fun o =>
    if o.loaded = false then o.answer.bind fun found => some (s.set i (o.resume found)) else none
  | .step i => (s.owner? i).bind fun o =>
    if h : (o.Running ∧ o.step < sc.steps ∧ ¬ o.Blocked sc ∧ ¬ o.Due sc) ∧ Ready sc o then
      some (s.set i (o.advance sc (sc.compute o.part o.step o.state
        (fun u hu => ((o.inbox u).get? o.step).get (h.2 u hu)))))
    else none
  | .capture i => (s.owner? i).bind fun o =>
    if o.Running ∧ o.Due sc ∧ o.saving.isNone then
      some { s.set i { o with captured := o.step, saving := some o.checkpoint } with
        saves := (o.part, o.checkpoint) :: s.saves }
    else none
  | .retry i => (s.owner? i).bind fun o => o.saving.bind fun c => some { s with saves := (o.part, c) :: s.saves }
  | .commit n => s.saves[n]?.bind fun r =>
    if ∀ d ∈ s.store r.1, d.step ≠ r.2.step then some (s.write r.1 r.2) else none
  | .confirm i => (s.owner? i).bind fun o => o.saving.bind fun c =>
    if ∃ d ∈ s.store o.part, d.step = c.step ∧ d.state = c.state then
      let o' := { o with saving := none, saved := max o.saved c.step }
      some ((s.set i o').post ((sc.above o.part).map (o'.needOf · false)))
    else none
  | .push i => (s.owner? i).bind fun o =>
    if o.Running ∧ sc.below o.part ≠ none ∧ o.sent < o.outbox.stop then
      some ((s.set i { o with sent := o.outbox.stop }).post [o.flowFrom (max o.sent o.outbox.start)])
    else none
  | .ask i u => (s.owner? i).bind fun o =>
    if o.Running ∧ sc.below u = some o.part ∧ o.step < sc.steps ∧ o.wants u ≤ o.step then
      some (s.post [o.needOf u true])
    else none
  | .probe i => (s.owner? i).bind fun o =>
    if R.probe = true ∧ o.Running ∧ o.Blocked sc then
      some ((s.set i { o with sent := o.outbox.stop }).post [o.flowFrom (o.outbox.stop - 1)])
    else none
  | .deliver n i => (s.owner? i).bind fun o => s.net[n]?.bind fun m =>
    receive sc R { s with net := s.net.take n ++ s.net.drop (n + 1) } i o m

/-- Every event is a transition of the model. -/
theorem exec_sound {sc : Scenario P S V} {R : Rules} {s s' : Cluster P S V} {e : Event P}
    (h : exec sc R s e = some s') : Step sc R s s' := by
  cases e <;> simp only [exec, Option.bind_eq_some_iff] at h
  case takeOver p => cases h; exact .trouble (.takeOver p)
  case crash i => obtain ⟨o, ho, h⟩ := h; cases h; exact .trouble (.crash (Cluster.has_of_owner? ho))
  case lose n => obtain ⟨m, hm, h⟩ := h; cases h; exact .trouble (.lose (cut hm))
  case duplicate n => obtain ⟨m, hm, h⟩ := h; cases h; exact .trouble (.duplicate (List.mem_of_getElem? hm))
  case split n k =>
    obtain ⟨m, hm, h⟩ := h
    cases m with
    | need => cases h
    | flow u kept first vals =>
      cases h
      refine .trouble (.split ?_)
      rw [List.take_append_drop]; exact cut hm
  case loseSave n => obtain ⟨r, hr, h⟩ := h; cases h; exact .trouble (.loseSave (cut hr))
  case read i =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.read (Cluster.has_of_owner? ho) hc.1 hc.2)
  case load i =>
    obtain ⟨o, ho, h⟩ := h; split at h
    · next hl =>
      obtain ⟨f, hf, h⟩ := Option.bind_eq_some_iff.mp h; cases h
      exact .work (.load (Cluster.has_of_owner? ho) hl hf)
    · cases h
  case step i =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc =>
      obtain ⟨⟨h₁, h₂, h₃, h₄⟩, _⟩ := hc
      exact .work (.step _ (Cluster.has_of_owner? ho) h₁ h₂ h₃ h₄ (fun u hu => by simp))
  case capture i =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.capture (Cluster.has_of_owner? ho) hc.1 hc.2.1 (by simpa using hc.2.2))
  case retry i => obtain ⟨o, ho, c, hc, h⟩ := h; cases h; exact .work (.retry (Cluster.has_of_owner? ho) hc)
  case commit n =>
    obtain ⟨⟨p, c⟩, hr, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.commit (List.mem_of_getElem? hr) hc)
  case confirm i =>
    obtain ⟨o, ho, c, hc, h⟩ := h; split at h <;> cases h
    next hd => obtain ⟨d, hd, h₁, h₂⟩ := hd; exact .work (.confirm (Cluster.has_of_owner? ho) hc hd h₁ h₂)
  case push i =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.push (Cluster.has_of_owner? ho) hc.1 hc.2.1 hc.2.2)
  case ask i u =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.ask (Cluster.has_of_owner? ho) hc.1 hc.2.1 hc.2.2.1 hc.2.2.2)
  case probe i =>
    obtain ⟨o, ho, h⟩ := h; split at h <;> cases h
    next hc => exact .work (.probe hc.1 (Cluster.has_of_owner? ho) hc.2.1 hc.2.2)
  case deliver n i =>
    obtain ⟨o, ho, m, hm, h⟩ := h
    have ho := Cluster.has_of_owner? ho
    have hn := cut hm
    cases m with
    | flow u kept first vals =>
      simp only [receive] at h
      split at h
      · next hc =>
        split at h
        · next hk => cases h; exact .work (.overtaken hk.1 ho hc.1 hc.2 hn hk.2)
        · next hk =>
          split at h
          · next hx => cases h; exact .work (.accept ho hc.1 hc.2 hn hk hx)
          · next hx => cases h; exact .work (.mismatch ho hc.1 hc.2 hn hk hx)
      · cases h
    | need p next saved resend =>
      simp only [receive] at h
      split at h
      · next hc => obtain ⟨hr, rfl⟩ := hc; cases h; exact .work (.need ho hr hn)
      · cases h

/-- The state after a list of events. -/
def replay (sc : Scenario P S V) (R : Rules) (events : List (Event P)) : Option (Cluster P S V) :=
  events.foldl (fun s e => s.bind (exec sc R · e)) (some .start)

theorem replay_reachable {sc : Scenario P S V} {R : Rules} {events : List (Event P)} {s : Cluster P S V}
    (h : replay sc R events = some s) : Reachable sc R s := by
  have go : ∀ (es : List (Event P)) (a : Option (Cluster P S V)), (∀ s, a = some s → Reachable sc R s) →
      ∀ s, es.foldl (fun s e => s.bind (exec sc R · e)) a = some s → Reachable sc R s := by
    intro es
    induction es with
    | nil => intro a ha s hs; exact ha s hs
    | cons e es ih =>
      intro a ha
      refine ih _ ?_
      intro s hs
      obtain ⟨t, ht, he⟩ := Option.bind_eq_some_iff.mp hs
      exact .next (ha t ht) (exec_sound he)
  exact go events _ (by intro s hs; cases hs; exact .start) s h

/-- If a run replays and its last state passes a check, some reachable state does. -/
theorem reachable_with {sc : Scenario P S V} {R : Rules} (events : List (Event P)) {check : Cluster P S V → Bool}
    (h : (replay sc R events).any check = true) : ∃ s, Reachable sc R s ∧ check s = true := by
  cases hs : replay sc R events with
  | none => rw [hs] at h; cases h
  | some s => rw [hs] at h; exact ⟨s, replay_reachable hs, h⟩

/-- Checks every checkpoint, owner and message. -/
def checkEach (sc : Scenario P S V) (C : P → Checkpoint S V → Prop) (O : Owner P S V → Prop) (M : Msg P V → Prop)
    [∀ p c, Decidable (C p c)] [∀ o, Decidable (O o)] [∀ m, Decidable (M m)] (s : Cluster P S V) : Bool :=
  sc.parts.all (fun p => (s.store p).all fun c => decide (C p c)) && s.saves.all (fun r => decide (C r.1 r.2)) &&
    s.owners.all (fun | some o => decide (O o) | none => true) && s.net.all fun m => decide (M m)

omit [DecidableEq P] [DecidableEq S] [DecidableEq V] in
theorem checkEach_sound {sc : Scenario P S V} {C : P → Checkpoint S V → Prop} {O : Owner P S V → Prop}
    {M : Msg P V → Prop} [∀ p c, Decidable (C p c)] [∀ o, Decidable (O o)] [∀ m, Decidable (M m)] {s : Cluster P S V}
    (h : checkEach sc C O M s = true) : Each C O M s := by
  simp only [checkEach, Bool.and_eq_true, List.all_eq_true, decide_eq_true_eq] at h
  obtain ⟨⟨⟨h₁, h₂⟩, h₃⟩, h₄⟩ := h
  refine ⟨fun p => h₁ p (sc.complete p), fun p c => h₂ (p, c), ?_, h₄⟩
  intro i o ho
  simpa using h₃ _ (List.mem_of_getElem? ho)

end Freshet
