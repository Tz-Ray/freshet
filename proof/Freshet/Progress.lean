import Freshet.Paced

/-!
# No deadlock

From every reachable state in which every partition has a live owner, the run can be finished without any further
trouble, and by any choice of one owner per partition.

The argument: take a state from which no continuation gets any chosen owner to a higher step. (There is one, because
steps are bounded.) Let everyone load and save what is due. Now look at the owner with the lowest step, and among
those the one furthest upstream. If that step is the last one, everything is finished. Otherwise it can move:

* Everyone above is strictly ahead, so the value it lacks was computed. It asks (rule 3). Either the value is sent, or
  the answer says it was dropped, and then a newer checkpoint exists (theorem 2) and reloading moves it on (rule 6).
* The partition below is not behind, and saved to within one interval of its step. So if the window is closed, it is
  only because this owner has not heard; it probes (rule 8), is told, and the window opens.
* Then it steps (rule 1).
-/

namespace Freshet

variable {P S V : Type} [DecidableEq P] [DecidableEq V]

/-! ## Continuations -/

namespace Calm

variable {sc : Scenario P S V} {R : Rules} {who : Nat → Prop} {s s' s'' : Cluster P S V}

theorem trans (h₁ : Calm sc R who s s') (h₂ : Calm sc R who s' s'') : Calm sc R who s s'' := by
  induction h₂ with
  | refl => exact h₁
  | tail _ w hw ih => exact .tail ih w hw

theorem reachable (h : Calm sc R who s s') (hs : Reachable sc R s) : Reachable sc R s' := by
  induction h with
  | refl => exact hs
  | tail _ w _ ih => exact .next ih (.work w)

theorem by_owner {i : Nat} (w : Work sc R (some i) s s') (hi : who i) : Calm sc R who s s' :=
  .tail .refl w (by intro j hj; cases hj; exact hi)

theorem by_store (w : Work sc R none s s') : Calm sc R who s s' :=
  .tail .refl w (by intro j hj; cases hj)

end Calm

/-- Nothing the workers do removes an owner, gives it another partition, or takes it back to an earlier step. -/
theorem Work.keeps {sc : Scenario P S V} {R : Rules} {w : Option Nat} {s s' : Cluster P S V} (h : Work sc R w s s')
    {j : Nat} {o : Owner P S V} (ho : s.Has j o) : ∃ o', s'.Has j o' ∧ o'.part = o.part ∧ o.step ≤ o'.step := by
  have replaced : ∀ {t : Cluster P S V} {i a a'}, t.Has j o → t.Has i a → a'.part = a.part → a.step ≤ a'.step →
      ∃ o', (t.set i a').Has j o' ∧ o'.part = o.part ∧ o.step ≤ o'.step := by
    intro t i a a' ht ha hp hs
    by_cases hij : j = i
    · subst hij
      obtain rfl := ht.unique ha
      exact ⟨a', Cluster.set_has ht, hp, hs⟩
    · exact ⟨o, Cluster.set_has_other ht hij, rfl, Nat.le_refl _⟩
  have same : ∃ o', s.Has j o' ∧ o'.part = o.part ∧ o.step ≤ o'.step := ⟨o, ho, rfl, Nat.le_refl _⟩
  cases h with
  | read ha _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | @load _ _ _ found ha _ _ =>
    refine replaced ho ha ?_ ?_ <;> cases found <;> simp only [Owner.resume] <;> (try split) <;>
      first | rfl | exact Nat.le_refl _ | (simp only; omega)
  | step _ ha _ _ _ _ _ => exact replaced ho ha rfl (Nat.le_succ _)
  | capture ha _ _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | retry _ _ => exact same
  | commit _ _ => exact same
  | confirm ha _ _ _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | clash ha _ _ _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | push ha _ _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | ask _ _ _ _ _ => exact same
  | probe _ ha _ _ => exact replaced ho ha rfl (Nat.le_refl _)
  | overtaken _ ha _ _ _ _ => exact replaced (t := { s with net := _ }) ho ha rfl (Nat.le_refl _)
  | accept ha _ _ _ _ _ => exact replaced (t := { s with net := _ }) ho ha rfl (Nat.le_refl _)
  | mismatch ha _ _ _ _ _ => exact replaced (t := { s with net := _ }) ho ha rfl (Nat.le_refl _)
  | need ha _ _ => exact replaced (t := { s with net := _ }) ho ha rfl (Nat.le_refl _)

theorem Calm.keeps {sc : Scenario P S V} {R : Rules} {who : Nat → Prop} {s s' : Cluster P S V} (h : Calm sc R who s s')
    {j : Nat} {o : Owner P S V} (ho : s.Has j o) : ∃ o', s'.Has j o' ∧ o'.part = o.part ∧ o.step ≤ o'.step := by
  induction h with
  | refl => exact ⟨o, ho, rfl, Nat.le_refl _⟩
  | tail _ w _ ih =>
    obtain ⟨o₁, h₁, p₁, l₁⟩ := ih
    obtain ⟨o₂, h₂, p₂, l₂⟩ := w.keeps h₁
    exact ⟨o₂, h₂, p₂.trans p₁, Nat.le_trans l₁ l₂⟩

/-! ## The chosen owners -/

/-- `who p` is a live owner of `p`. -/
def Chosen (who : P → Nat) (s : Cluster P S V) : Prop := ∀ p, ∃ o, s.Has (who p) o ∧ o.part = p

/-- A continuation without trouble in which only the chosen owners act. -/
abbrev Goes (sc : Scenario P S V) (who : P → Nat) (s s' : Cluster P S V) : Prop :=
  Calm sc .all (fun i => ∃ p, i = who p) s s'

theorem Calm.act {sc : Scenario P S V} {who : P → Nat} {s s' : Cluster P S V} {p : P}
    (w : Work sc .all (some (who p)) s s') : Goes sc who s s' := .by_owner w ⟨p, rfl⟩

/-- A reachable state from which no chosen owner can get to a higher step. The aim is to show that all are at the end.
-/
structure Stalled (sc : Scenario P S V) (who : P → Nat) (s : Cluster P S V) : Prop where
  reachable : Reachable sc .all s
  chosen : Chosen who s
  still : ∀ {s'}, Goes sc who s s' → ∀ {p o o'}, s.Has (who p) o → s'.Has (who p) o' → o'.step = o.step

/-- Owners other than `i` are untouched. -/
def Only (i : Nat) (s s' : Cluster P S V) : Prop := ∀ j x, j ≠ i → s.Has j x → s'.Has j x

omit [DecidableEq P] [DecidableEq V] in
theorem Only.trans {i : Nat} {s s' s'' : Cluster P S V} (h₁ : Only i s s') (h₂ : Only i s' s'') : Only i s s'' :=
  fun j x hj hx => h₂ j x hj (h₁ j x hj hx)

omit [DecidableEq P] [DecidableEq V] in
theorem Only.of_set {i : Nat} {s : Cluster P S V} {o : Owner P S V} : Only i s (s.set i o) :=
  fun _ _ hj hx => Cluster.set_has_other hx hj

omit [DecidableEq P] [DecidableEq V] in
theorem Only.refl {i : Nat} {s : Cluster P S V} : Only i s s := fun _ _ _ hx => hx

namespace Stalled

variable {sc : Scenario P S V} {who : P → Nat} {s s' : Cluster P S V}

theorem go (h : Stalled sc who s) (g : Goes sc who s s') : Stalled sc who s' where
  reachable := g.reachable h.reachable
  chosen := by
    intro p
    obtain ⟨o, ho, hp⟩ := h.chosen p
    obtain ⟨o', ho', hp', _⟩ := g.keeps ho
    exact ⟨o', ho', hp'.trans hp⟩
  still := by
    intro s'' g' p o' o'' ho' ho''
    obtain ⟨o, ho, _⟩ := h.chosen p
    rw [h.still (g.trans g') ho ho'', h.still g ho ho']

omit [DecidableEq P] [DecidableEq V] in
/-- Chosen owners of different partitions are different. -/
theorem who_ne (h : Chosen who s) {p q : P} (hpq : p ≠ q) : who p ≠ who q := by
  intro he
  obtain ⟨o, ho, hp⟩ := h p
  obtain ⟨o', ho', hq⟩ := h q
  rw [he] at ho
  exact hpq (by rw [← hp, ← hq, ho.unique ho'])

/-! ### Loading and saving -/

/-- An owner that waits for the store gets its answer. -/
theorem load (_h : Stalled sc who s) {p : P} {o : Owner P S V} (ho : s.Has (who p) o) :
    ∃ s' o', Goes sc who s s' ∧ Only (who p) s s' ∧ s'.Has (who p) o' ∧ o'.loaded = true ∧
      (o.loaded = false → o.answer = none → o' = Owner.resume { o with answer := some (newest (s.store o.part)) }
        (newest (s.store o.part))) := by
  have loads : ∀ (o : Owner P S V) f, (o.resume f).loaded = true := by
    intro o f; cases f <;> simp only [Owner.resume] <;> split <;> rfl
  cases hl : o.loaded with
  | true => exact ⟨s, o, .refl, .refl, ho, hl, by intro hf; cases hf⟩
  | false =>
    cases ha : o.answer with
    | some f =>
      exact ⟨_, _, .act (.load ho hl ha), .of_set, Cluster.set_has ho, loads _ _, by intro _ hn; cases hn⟩
    | none =>
      have ho₁ := Cluster.set_has (o' := { o with answer := some (newest (s.store o.part)) }) ho
      exact ⟨_, _, .trans (.act (.read ho hl ha)) (.act (.load ho₁ hl rfl)),
        .trans .of_set .of_set, Cluster.set_has ho₁, loads _ _, fun _ _ => rfl⟩

/-- A checkpoint that is being saved gets confirmed. -/
theorem confirm (h : Stalled sc who s) {p : P} {o : Owner P S V} (ho : s.Has (who p) o) :
    ∃ s' o', Goes sc who s s' ∧ Only (who p) s s' ∧ s'.Has (who p) o' ∧ o'.saving = none ∧ o'.loaded = o.loaded ∧
      o'.step = o.step ∧ o'.captured = o.captured := by
  cases hc : o.saving with
  | none => exact ⟨s, o, .refl, .refl, ho, hc, rfl, rfl, rfl⟩
  | some c =>
    -- Ask again, in case the first request was lost, and let the store carry it out unless it has that step already.
    have g₁ : Goes sc who s _ := .act (.retry ho hc)
    have stored : ∃ s', Goes sc who { s with saves := (o.part, c) :: s.saves } s' ∧ s'.owners = s.owners ∧
        ∃ d ∈ s'.store o.part, d.step = c.step := by
      by_cases hd : ∃ d ∈ s.store o.part, d.step = c.step
      · exact ⟨_, .refl, rfl, hd⟩
      · refine ⟨_, .by_store (.commit (p := o.part) (c := c) (List.mem_cons_self ..) ?_), rfl, c, ?_, rfl⟩
        · intro d hd' he; exact hd ⟨d, hd', he⟩
        · simp [Cluster.write]
    obtain ⟨s₂, g₂, hs₂, d, hd, he⟩ := stored
    have ho₂ : s₂.Has (who p) o := by unfold Cluster.Has; rw [hs₂]; exact ho
    -- The two states agree, by safety.
    have r := safety ((h.go g₁).go g₂).reachable
    have same : d.state = c.state := by
      rw [(r.stored _ _ hd).state, ((r.owners _ _ ho₂).saving c hc).state, he]
    refine ⟨_, _, .trans g₁ (.trans g₂ (.act (.confirm ho₂ hc hd he same))), ?_, Cluster.set_has ho₂,
      rfl, rfl, rfl, rfl⟩
    intro j x hj hx
    refine Cluster.set_has_other (s := s₂) ?_ hj
    unfold Cluster.Has; rw [hs₂]; exact hx

/-- A chosen owner loads, and saves whatever is due. -/
theorem settle (h : Stalled sc who s) (p : P) :
    ∃ s' o, Goes sc who s s' ∧ Only (who p) s s' ∧ s'.Has (who p) o ∧ o.Settled sc := by
  obtain ⟨o, ho, _⟩ := h.chosen p
  obtain ⟨s₁, o₁, g₁, only₁, ho₁, hl₁, _⟩ := h.load ho
  obtain ⟨s₂, o₂, g₂, only₂, ho₂, hs₂, hl₂, _, _⟩ := (h.go g₁).confirm ho₁
  have h₂ := (h.go g₁).go g₂
  have loaded₂ : o₂.loaded = true := hl₂.trans hl₁
  by_cases hd : o₂.Due sc
  · have run : o₂.Running := ⟨loaded₂, never_diverged h₂.reachable ho₂⟩
    have g₃ : Goes sc who s₂ _ := .act (.capture ho₂ run hd hs₂)
    have ho₃ := Cluster.set_has (o' := { o₂ with captured := o₂.step, saving := some o₂.checkpoint }) ho₂
    obtain ⟨s₄, o₄, g₄, only₄, ho₄, hs₄, hl₄, st₄, cp₄⟩ := (h₂.go g₃).confirm (p := p) ho₃
    refine ⟨s₄, o₄, g₁.trans (g₂.trans (g₃.trans g₄)), only₁.trans (only₂.trans (Only.trans .of_set only₄)), ho₄, ?_⟩
    refine ⟨hl₄.trans loaded₂, hs₄, fun hdue => ?_⟩
    have := hdue.2
    rw [st₄, cp₄] at this
    exact Nat.lt_irrefl _ this
  · exact ⟨s₂, o₂, g₁.trans g₂, only₁.trans only₂, ho₂, loaded₂, hs₂, hd⟩

/-- All chosen owners are settled. -/
def Settled (sc : Scenario P S V) (who : P → Nat) (s : Cluster P S V) : Prop :=
  ∀ p o, s.Has (who p) o → o.Settled sc

theorem settle_all (h : Stalled sc who s) : ∃ s', Goes sc who s s' ∧ Settled sc who s' := by
  have some : ∀ ps : List P, ∃ s', Goes sc who s s' ∧ ∀ p ∈ ps, ∀ o, s'.Has (who p) o → o.Settled sc := by
    intro ps
    induction ps with
    | nil => exact ⟨s, .refl, by intro p hp; cases hp⟩
    | cons p ps ih =>
      obtain ⟨s₁, g₁, hps⟩ := ih
      obtain ⟨s₂, o, g₂, only, ho, hset⟩ := (h.go g₁).settle p
      refine ⟨s₂, g₁.trans g₂, ?_⟩
      intro q hq o' ho'
      by_cases hqp : q = p
      · subst hqp; rw [ho'.unique ho]; exact hset
      · have hq : q ∈ ps := by simpa [hqp] using hq
        obtain ⟨x, hx, _⟩ := (h.go g₁).chosen q
        have := only _ x (who_ne (h.go g₁).chosen hqp) hx
        rw [ho'.unique this]; exact hps q hq x hx
  obtain ⟨s', g, hs'⟩ := some sc.parts
  exact ⟨s', g, fun p => hs' p (sc.complete p)⟩

/-! ### Exchanging messages -/

omit [DecidableEq P] [DecidableEq V] in
/-- Whether an owner is settled depends on these four fields only. -/
theorem _root_.Freshet.Owner.Settled.same {o o' : Owner P S V} (h : o.Settled sc) (h₁ : o'.loaded = o.loaded)
    (h₂ : o'.saving = o.saving) (h₃ : o'.step = o.step) (h₄ : o'.captured = o.captured) : o'.Settled sc := by
  obtain ⟨a, b, c⟩ := h
  constructor <;> simp only [Owner.Due, h₁, h₂, h₃, h₄] at * <;> assumption

omit [DecidableEq P] [DecidableEq V] in
theorem Settled.set (h : Settled sc who s) {i : Nat} {o : Owner P S V} (ho : o.Settled sc) :
    Settled sc who (s.set i o) := by
  intro p x hx
  rcases Cluster.has_set hx with ⟨_, rfl⟩ | ⟨_, hx⟩
  · exact ho
  · exact h p x hx

theorem running (h : Stalled sc who s) (hs : Settled sc who s) {p : P} {o : Owner P S V} (ho : s.Has (who p) o) :
    o.Running := ⟨(hs p o ho).loaded, never_diverged h.reachable ho⟩

omit [DecidableEq P] [DecidableEq V] in
theorem other (h : Chosen who s) {u p : P} (hu : sc.below u = some p) : who p ≠ who u :=
  who_ne h fun e => by have := sc.downhill hu; rw [e] at this; exact Nat.lt_irrefl _ this

/-- An owner that lacks a value asks for it, and the owner above, which is ahead, answers. -/
theorem ask_above (h : Stalled sc who s) (hs : Settled sc who s) {o a : Owner P S V} (ho : s.Has (who o.part) o)
    (ha : s.Has (who a.part) a) (hu : sc.below a.part = some o.part) (more : o.step < sc.steps)
    (lacks : o.wants a.part ≤ o.step) (ahead : o.step < a.step) :
    ∃ s', ∃ b : Owner P S V, Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who o.part) o ∧ b.part = a.part ∧
      b.outbox.stop = a.step ∧ s'.net = b.flowFrom (max (o.wants a.part) b.outbox.start) :: s.net := by
  have stop : (a.release o.saved).outbox.stop = a.step :=
    (Series.stop_dropBefore _ _).trans (((safety h.reachable).owners _ _ ha).whole (by simp [hu]))
  have speaks : answerTo .all (a.release o.saved) (o.wants a.part) true =
      [(a.release o.saved).flowFrom (max (o.wants a.part) (a.release o.saved).outbox.start)] := by
    have : o.wants a.part < (a.release o.saved).outbox.stop := by omega
    simp [answerTo, Rules.all, this]
  have g₁ : Goes sc who s (s.post [o.needOf a.part true]) :=
    .act (.ask ho (h.running hs ho) hu more lacks)
  have w := Work.need (sc := sc) (R := .all) (s := s.post [o.needOf a.part true]) (before := []) (after := s.net) ha
    (h.running hs ha) rfl
  simp only [speaks] at w
  refine ⟨_, a.release o.saved, g₁.trans (.act w), ?_, ?_, rfl, stop, rfl⟩
  · exact Settled.set hs ((hs _ _ ha).same rfl rfl rfl rfl)
  · exact Cluster.set_has_other (s := s) ho (other h.chosen hu)

/-- **Fetching.** If the owner of `u`, above `p`, is ahead of the owner of `p`, then the latter can get the value it
needs from `u` for its next step. -/
theorem fetch (h : Stalled sc who s) (hs : Settled sc who s) {o a : Owner P S V} (ho : s.Has (who o.part) o)
    (ha : s.Has (who a.part) a) (hu : sc.below a.part = some o.part) (more : o.step < sc.steps)
    (ahead : o.step < a.step) :
    ∃ s' o', Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who o.part) o' ∧ o'.part = o.part ∧
      o.step < o'.wants a.part ∧ ∀ w, o.wants w ≤ o'.wants w := by
  by_cases has : o.step < o.wants a.part
  · exact ⟨s, o, .refl, hs, ho, rfl, has, fun _ => Nat.le_refl _⟩
  have lacks : o.wants a.part ≤ o.step := Nat.le_of_not_lt has
  obtain ⟨s₂, b, g₂, hs₂, ho₂, part_b, stop_b, net₂⟩ := h.ask_above hs ho ha hu more lacks ahead
  have h₂ := h.go g₂
  have run := h₂.running hs₂ ho₂
  rw [Owner.flowFrom, part_b] at net₂
  by_cases dropped : o.wants a.part < b.outbox.start
  · -- The answer says that the value is gone. Then the store has a newer checkpoint, and reloading leads on.
    exfalso
    obtain ⟨c, hc, newer, _⟩ := overtaken_has_checkpoint h₂.reachable ho₂ hu
      (.message (by rw [net₂]; exact List.mem_cons_self ..)) dropped
    have g₃ := Calm.act (sc := sc) (who := who)
      (Work.overtaken (R := .all) (before := []) rfl ho₂ run hu net₂ dropped)
    obtain ⟨s₄, o₄, g₄, _, ho₄, _, got⟩ := (h₂.go g₃).load (p := o.part) (Cluster.set_has ho₂)
    have step₄ : o₄.step = c.step := by
      rw [got rfl rfl]
      show (Owner.resume _ (newest (s₂.store o.part))).step = _
      rw [hc]; simp [Owner.resume, newer]
    have := h₂.still (g₃.trans g₄) ho₂ ho₄
    omega
  · -- The answer has the value.
    have first : max (o.wants a.part) b.outbox.start = o.wants a.part := by omega
    rw [first] at net₂
    have right := safety h₂.reachable
    have sent : RightMsg sc (.flow a.part _ _ _) := right.net _ (by rw [net₂]; exact List.mem_cons_self ..)
    obtain ⟨y, hy, _, _, stop_y⟩ := Series.offer_true _ ((right.owners _ _ ho₂).inbox a.part hu) sent
    have g₃ := Calm.act (sc := sc) (who := who)
      (Work.accept (R := .all) (before := []) ho₂ run hu net₂ (fun hk => dropped hk.2) hy)
    have long : a.step ≤ y.stop := by
      rw [ite_eq_left (show o.wants a.part ≤ (o.inbox a.part).stop from Nat.le_refl _),
        Series.since_length _ (by omega), stop_b] at stop_y
      omega
    refine ⟨_, o.setInbox a.part y, g₂.trans g₃, Settled.set hs₂ ((hs _ _ ho).same rfl rfl rfl rfl),
      Cluster.set_has ho₂, rfl, ?_, ?_⟩
    · simp only [Owner.wants, Owner.setInbox, ite_true]; omega
    · intro w
      simp only [Owner.wants, Owner.setInbox]
      split
      · next e => subst e; simp only [Owner.wants] at lacks; omega
      · exact Nat.le_refl _

/-- An owner stopped by its window repeats its last value. The owner below, which is not behind, has it already and
answers how far it is saved. -/
theorem probe_below (h : Stalled sc who s) (hs : Settled sc who s) {o b : Owner P S V} (ho : s.Has (who o.part) o)
    (hb : s.Has (who b.part) b) (hq : sc.below o.part = some b.part) (notBehind : o.step ≤ b.step)
    (blocked : o.Blocked sc) :
    ∃ s' next, Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who o.part) { o with sent := o.outbox.stop } ∧
      s'.net = .need o.part next b.saved false :: s.net := by
  have stop : o.outbox.stop = o.step := ((safety h.reachable).owners _ _ ho).whole (by simp [hq])
  have seen : b.step ≤ b.wants o.part := step_le_wants h.reachable hb hq
  have far := blocked.2.2
  have := sc.window_ok
  have := sc.every_pos
  obtain ⟨s₁, g₁, hs₁, ho₁, hb₁, net₁⟩ : ∃ s₁, Goes sc who s s₁ ∧ Settled sc who s₁ ∧
      s₁.Has (who o.part) { o with sent := o.outbox.stop } ∧ s₁.Has (who b.part) b ∧
      s₁.net = o.flowFrom (o.outbox.stop - 1) :: s.net :=
    ⟨_, .act (.probe rfl ho (h.running hs ho) blocked), Settled.set hs ((hs _ _ ho).same rfl rfl rfl rfl),
      Cluster.set_has ho, Cluster.set_has_other (s := s) hb (other h.chosen hq), rfl⟩
  have right := safety (h.go g₁).reachable
  have sent : RightMsg sc (o.flowFrom _) := right.net _ (by rw [net₁]; exact List.mem_cons_self ..)
  obtain ⟨y, hy, _⟩ := Series.offer_true _ ((right.owners _ _ hb₁).inbox o.part hq) sent
  have g₂ := Calm.act (sc := sc) (who := who)
    (Work.accept (R := .all) (before := []) hb₁ (h.running hs hb) hq net₁ (fun hk => by have := hk.2; omega) hy)
  have old : o.outbox.stop - 1 < b.wants o.part := by omega
  simp only [old, ite_true] at g₂
  exact ⟨_, _, g₁.trans g₂, Settled.set hs₁ ((hs _ _ hb).same rfl rfl rfl rfl),
    Cluster.set_has_other (s := s₁) ho₁ (Ne.symm (other h.chosen hq)), rfl⟩

/-- **Opening the window.** If the owner of the partition below is not behind, the window can open. -/
theorem open_window (h : Stalled sc who s) (hs : Settled sc who s) {o b : Owner P S V} (ho : s.Has (who o.part) o)
    (hb : s.Has (who b.part) b) (hq : sc.below o.part = some b.part) (notBehind : o.step ≤ b.step) :
    ∃ s' o', Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who o.part) o' ∧ o'.part = o.part ∧ ¬ o'.Blocked sc ∧
      o'.inbox = o.inbox := by
  by_cases blocked : o.Blocked sc
  case neg => exact ⟨s, o, .refl, hs, ho, rfl, blocked, rfl⟩
  obtain ⟨s₂, next, g₂, hs₂, ho₂, net₂⟩ := h.probe_below hs ho hb hq notBehind blocked
  have h₂ := h.go g₂
  have g₃ := Calm.act (sc := sc) (who := who)
    (Work.need (R := .all) (before := []) ho₂ (h₂.running hs₂ ho₂) net₂)
  refine ⟨_, _, g₂.trans g₃, Settled.set hs₂ ((hs _ _ ho).same rfl rfl rfl rfl), Cluster.set_has ho₂, rfl, ?_, rfl⟩
  -- The owner below is saved to within one interval of its step, and an interval fits into the window.
  have close := (hs _ _ hb).close ((paced h.reachable).owners _ _ hb)
  have stop : o.outbox.stop = o.step := ((safety h.reachable).owners _ _ ho).whole (by simp [hq])
  have := sc.window_ok
  have := sc.every_pos
  intro still
  have := still.2.2
  simp only [Owner.release, Series.start_dropBefore] at this
  omega

/-! ### The slowest owner can move -/

omit [DecidableEq P] [DecidableEq V] in
theorem exists_least (f : P → Nat) : ∀ {ps : List P}, ps ≠ [] → ∃ p ∈ ps, ∀ q ∈ ps, f p ≤ f q
  | [], h => absurd rfl h
  | [p], _ => ⟨p, by simp, by simp⟩
  | p :: q :: ps, _ => by
    obtain ⟨r, hr, least⟩ := exists_least f (ps := q :: ps) (by simp)
    by_cases h : f p ≤ f r
    · refine ⟨p, by simp, ?_⟩
      intro x hx
      rcases List.mem_cons.mp hx with rfl | hx
      · exact Nat.le_refl _
      · exact Nat.le_trans h (least x hx)
    · refine ⟨r, List.mem_cons_of_mem _ hr, ?_⟩
      intro x hx
      rcases List.mem_cons.mp hx with rfl | hx
      · omega
      · exact least x hx

/-- The step of owner `i`. -/
def _root_.Freshet.Cluster.stepOf (s : Cluster P S V) (i : Nat) : Nat :=
  match s.owners[i]? with
  | some (some o) => o.step
  | _ => 0

omit [DecidableEq P] [DecidableEq V] in
theorem _root_.Freshet.Cluster.Has.stepOf {i : Nat} {o : Owner P S V} (h : s.Has i o) : s.stepOf i = o.step := by
  unfold Cluster.Has at h; simp [Cluster.stepOf, h]

/-- The slowest owner, and among the slowest the one furthest upstream, can get every input for its next step. -/
theorem fetch_all (h : Stalled sc who s) (hs : Settled sc who s) {p : P} {o : Owner P S V} (ho : s.Has (who p) o)
    (more : o.step < sc.steps) (ahead : ∀ u, sc.below u = some p → o.step < s.stepOf (who u)) :
    ∃ s' o', Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who p) o' ∧ o'.part = p ∧
      ∀ u, sc.below u = some p → o.step < o'.wants u := by
  have some : ∀ us : List P, ∃ s' o', Goes sc who s s' ∧ Settled sc who s' ∧ s'.Has (who p) o' ∧ o'.part = p ∧
      ∀ u ∈ us, sc.below u = some p → o.step < o'.wants u := by
    intro us
    induction us with
    | nil =>
      obtain ⟨o', ho', hp⟩ := h.chosen p
      exact ⟨s, o', .refl, hs, ho', hp, by intro u hu; cases hu⟩
    | cons u us ih =>
      obtain ⟨s₁, o₁, g₁, hs₁, ho₁, hp₁, got⟩ := ih
      have same := h.still g₁ ho ho₁
      by_cases hu : sc.below u = some p
      · obtain ⟨a, ha, hau⟩ := h.chosen u
        obtain ⟨a₁, ha₁, hau₁⟩ := (h.go g₁).chosen u
        have aheadu := ahead u hu
        rw [ha.stepOf, ← h.still g₁ ha ha₁] at aheadu
        subst hp₁ hau₁
        obtain ⟨s₂, o₂, g₂, hs₂, ho₂, hp₂, hw, mono⟩ := (h.go g₁).fetch hs₁ ho₁ ha₁ hu (by omega) (by omega)
        refine ⟨s₂, o₂, g₁.trans g₂, hs₂, ho₂, hp₂, ?_⟩
        intro w hw' hb
        rcases List.mem_cons.mp hw' with rfl | hw'
        · omega
        · exact Nat.lt_of_lt_of_le (got w hw' hb) (mono w)
      · refine ⟨s₁, o₁, g₁, hs₁, ho₁, hp₁, ?_⟩
        intro w hw' hb
        rcases List.mem_cons.mp hw' with rfl | hw'
        · exact absurd hb hu
        · exact got w hw' hb
  obtain ⟨s', o', g, hs', ho', hp, got⟩ := some sc.parts
  exact ⟨s', o', g, hs', ho', hp, fun u => got u (sc.complete u)⟩

/-- If no chosen owner can get to a higher step, all are at the last one. -/
theorem at_end (h : Stalled sc who s) (hs : Settled sc who s) {p : P} {o : Owner P S V} (ho : s.Has (who p) o) :
    o.step = sc.steps := by
  -- `l` has the lowest step; `p'` is furthest upstream among the owners at that step.
  obtain ⟨l, _, lowest⟩ := exists_least (fun q => s.stepOf (who q)) (List.ne_nil_of_mem (sc.complete p))
  obtain ⟨p', hp', upstream⟩ := exists_least sc.depth
    (ps := sc.parts.filter (fun q => s.stepOf (who q) = s.stepOf (who l)))
    (List.ne_nil_of_mem (a := l) (by simp [sc.complete]))
  have level : s.stepOf (who p') = s.stepOf (who l) := by simpa [sc.complete] using hp'
  obtain ⟨o₀, ho₀, _⟩ := h.chosen p'
  have inTime := ((safety h.reachable).owners _ _ ho).inTime
  have low := lowest p (sc.complete p)
  simp only [ho.stepOf, ← level, ho₀.stepOf] at low
  by_cases more : o₀.step < sc.steps
  case neg => omega
  exfalso
  have ahead : ∀ u, sc.below u = some p' → o₀.step < s.stepOf (who u) := by
    intro u hu
    have h₁ := lowest u (sc.complete u)
    simp only [← level, ho₀.stepOf] at h₁
    rcases Nat.lt_or_eq_of_le h₁ with h₁ | h₁
    · exact h₁
    · have := upstream u (by simp [sc.complete, ← h₁, ← level, ho₀.stepOf])
      have := sc.downhill hu
      omega
  -- Its inputs can arrive,
  obtain ⟨s₁, o₁, g₁, hs₁, ho₁, hp₁, got⟩ := h.fetch_all hs ho₀ more ahead
  have st₁ := h.still g₁ ho₀ ho₁
  -- its window can open,
  have opened : ∃ s' o', Goes sc who s₁ s' ∧ Settled sc who s' ∧ s'.Has (who p') o' ∧ o'.part = p' ∧
      ¬ o'.Blocked sc ∧ o'.inbox = o₁.inbox := by
    cases hq : sc.below p' with
    | none => exact ⟨s₁, o₁, .refl, hs₁, ho₁, hp₁, fun hb => hb.2.1 (by rw [hp₁, hq]), rfl⟩
    | some q =>
      obtain ⟨b, hb, _⟩ := h.chosen q
      obtain ⟨b₁, hb₁, hbq⟩ := (h.go g₁).chosen q
      have h₁ := lowest q (sc.complete q)
      simp only [← level, ho₀.stepOf, hb.stepOf] at h₁
      have := h.still g₁ hb hb₁
      subst hp₁ hbq
      exact (h.go g₁).open_window hs₁ ho₁ hb₁ hq (by omega)
  obtain ⟨s₂, o₂, g₂, hs₂, ho₂, hp₂, notBlocked, inbox₂⟩ := opened
  have h₂ := (h.go g₁).go g₂
  have st₂ := h.still (g₁.trans g₂) ho₀ ho₂
  -- and then it steps, although it was not supposed to be able to.
  have r := (safety h₂.reachable).owners _ _ ho₂
  have inputs : ∀ u (_ : sc.below u = some o₂.part), (o₂.inbox u).get? o₂.step = some (sc.value u o₂.step) := by
    intro u hu
    have have_it : o₂.step < (o₂.inbox u).stop := by
      rw [inbox₂, st₂]; exact got u (hp₂ ▸ hu)
    obtain ⟨v, hv⟩ := Series.get?_isSome (Nat.le_of_eq (r.current u hu)) have_it
    rw [hv, (r.inbox u hu).get? hv]
  have g₃ : Goes sc who s₂ _ := .by_owner (.step (fun u _ => sc.value u o₂.step) ho₂ (h₂.running hs₂ ho₂) (by omega)
    notBlocked (hs₂ _ _ ho₂).notDue inputs) ⟨_, rfl⟩
  have := h₂.still g₃ ho₂ (Cluster.set_has ho₂)
  simp [Owner.advance] at this

end Stalled

/-! ## The theorem -/

/-- Steps the chosen owners still have to take, all together. -/
def remaining (sc : Scenario P S V) (who : P → Nat) (s : Cluster P S V) : List P → Nat
  | [] => 0
  | p :: ps => (sc.steps - s.stepOf (who p)) + remaining sc who s ps

/-- Every reachable state has a continuation to a stalled one. -/
theorem exists_stalled {sc : Scenario P S V} {who : P → Nat} {s : Cluster P S V} (h : Reachable sc .all s)
    (hw : Chosen who s) : ∃ s', Goes sc who s s' ∧ Stalled sc who s' := by
  -- Along any continuation nobody falls back, so `remaining` does not grow; and if somebody moves, it shrinks.
  have up : ∀ {s s'}, Chosen who s → Goes sc who s s' → ∀ p, s.stepOf (who p) ≤ s'.stepOf (who p) := by
    intro s s' hw g p
    obtain ⟨o, ho, _⟩ := hw p
    obtain ⟨o', ho', _, hle⟩ := g.keeps ho
    rw [ho.stepOf, ho'.stepOf]; exact hle
  have mono : ∀ {s s'}, Chosen who s → Goes sc who s s' → ∀ ps, remaining sc who s' ps ≤ remaining sc who s ps := by
    intro s s' hw g ps
    induction ps with
    | nil => exact Nat.le_refl _
    | cons p ps ih => have := up hw g p; simp only [remaining]; omega
  have strict : ∀ {s s'}, Reachable sc .all s' → Chosen who s → Goes sc who s s' → ∀ {p}, ∀ ps, p ∈ ps →
      s.stepOf (who p) < s'.stepOf (who p) → remaining sc who s' ps < remaining sc who s ps := by
    intro s s' hr hw g p ps
    induction ps with
    | nil => intro hp; cases hp
    | cons q ps ih =>
      intro hp hlt
      have := up hw g q
      have := mono hw g ps
      simp only [remaining]
      rcases List.mem_cons.mp hp with rfl | hp
      · obtain ⟨o, ho, _⟩ := hw p
        obtain ⟨o', ho', _⟩ := g.keeps ho
        have := ((safety hr).owners _ _ ho').inTime
        rw [ho'.stepOf] at *; omega
      · have := ih hp hlt; omega
  generalize hn : remaining sc who s sc.parts = n
  induction n using Nat.strongRecOn generalizing s with
  | ind n ih =>
    by_cases move : ∃ s', Goes sc who s s' ∧ ∃ p, s.stepOf (who p) < s'.stepOf (who p)
    · obtain ⟨s', g, p, hlt⟩ := move
      have hw' : Chosen who s' := by
        intro p
        obtain ⟨o, ho, hp⟩ := hw p
        obtain ⟨o', ho', hp', _⟩ := g.keeps ho
        exact ⟨o', ho', hp'.trans hp⟩
      have less := strict (g.reachable h) hw g sc.parts (sc.complete p) hlt
      obtain ⟨s'', g', hs⟩ := ih _ (by omega) (g.reachable h) hw' rfl
      exact ⟨s'', g.trans g', hs⟩
    · refine ⟨s, .refl, h, hw, ?_⟩
      intro s' g p o o' ho ho'
      have h₁ := up hw g p
      have h₂ : ¬ _ := fun hlt => move ⟨s', g, p, hlt⟩
      rw [ho.stepOf, ho'.stepOf] at h₁ h₂
      omega

/-- Owner `i` of partition `p` knows that `p` is finished, which is what it reports to the coordinators; and it is so:
the store has the final checkpoint, with the result of the sequential computation. -/
def Finished (sc : Scenario P S V) (s : Cluster P S V) (p : P) (i : Nat) : Prop :=
  (∃ o, s.Has i o ∧ o.part = p ∧ o.saved = sc.steps) ∧
    ∃ c ∈ s.store p, c.step = sc.steps ∧ c.state = sc.state p sc.steps

/-- **Theorem 3.** Take any reachable state and any choice of one live owner per partition. The run has a continuation
without crash, loss, duplicate or change of owner, in which only the chosen owners act, and at whose end each of them
has finished its partition. -/
theorem no_deadlock {sc : Scenario P S V} {s : Cluster P S V} (h : Reachable sc .all s) {who : P → Nat}
    (hw : ∀ p, ∃ o, s.Has (who p) o ∧ o.part = p) :
    ∃ s', Calm sc .all (fun i => ∃ p, i = who p) s s' ∧ ∀ p, Finished sc s' p (who p) := by
  obtain ⟨s₁, g₁, h₁⟩ := exists_stalled h hw
  obtain ⟨s₂, g₂, hs⟩ := h₁.settle_all
  have h₂ := h₁.go g₂
  refine ⟨s₂, g₁.trans g₂, fun p => ?_⟩
  obtain ⟨o, ho, hp⟩ := h₂.chosen p
  have saved := (hs p o ho).finished ((paced h₂.reachable).owners _ _ ho) (h₂.at_end hs ho)
  refine ⟨⟨o, ho, hp, saved⟩, ?_⟩
  subst hp
  have far : o.saved ≤ savedUpTo (s₂.store o.part) := ((kept h₂.reachable).owners _ _ ho).saved
  have := sc.steps_pos
  obtain ⟨c, _, hc, he⟩ := exists_savedUpTo (cs := s₂.store o.part) (by omega)
  have := ((safety h₂.reachable).stored _ _ hc).inTime
  have last : c.step = sc.steps := by omega
  exact ⟨c, hc, last, finished_right h₂.reachable hc last⟩

/-- The cluster after somebody was made owner of each of the listed partitions. -/
def Cluster.withNew (sc : Scenario P S V) (s : Cluster P S V) (ps : List P) : Cluster P S V :=
  { s with owners := s.owners ++ ps.map (fun p => some (.fresh sc p)) }

theorem withNew_reachable {sc : Scenario P S V} {R : Rules} (ps : List P) : ∀ {s : Cluster P S V}, Reachable sc R s →
    Reachable sc R (s.withNew sc ps) := by
  induction ps with
  | nil => intro s h; simpa [Cluster.withNew] using h
  | cons p ps ih =>
    intro s h
    have := ih (.next h (.trouble (.takeOver p)))
    simpa [Cluster.withNew] using this

/-- Theorem 3 without the assumption that every partition has an owner: whatever has happened, giving an owner to each
partition that has none is enough. -/
theorem can_always_finish {sc : Scenario P S V} {s : Cluster P S V} (h : Reachable sc .all s) :
    ∃ orphans : List P, (∀ p ∈ orphans, ∀ i o, s.Has i o → o.part ≠ p) ∧
      ∃ (who : P → Nat) (s' : Cluster P S V), Calm sc .all (fun i => ∃ p, i = who p) (s.withNew sc orphans) s' ∧
        ∀ p, Finished sc s' p (who p) := by
  classical
  let orphans := sc.parts.filter fun p => ∀ i o, s.Has i o → o.part ≠ p
  refine ⟨orphans, by intro p hp; simpa [orphans, sc.complete] using hp, ?_⟩
  have owned : ∀ p, ∃ i o, (s.withNew sc orphans).Has i o ∧ o.part = p := by
    intro p
    by_cases hp : ∃ i o, s.Has i o ∧ o.part = p
    · obtain ⟨i, o, ho, hpart⟩ := hp
      refine ⟨i, o, ?_, hpart⟩
      simp only [Cluster.Has, Cluster.withNew]
      rw [List.getElem?_append_left (List.getElem?_eq_some_iff.mp ho).1]; exact ho
    · have : some (Owner.fresh sc p) ∈ (s.withNew sc orphans).owners := by
        refine List.mem_append_right _ (List.mem_map.mpr ⟨p, ?_, rfl⟩)
        simp only [orphans, List.mem_filter, sc.complete, decide_eq_true_eq, true_and]
        intro i o ho hpart; exact hp ⟨i, o, ho, hpart⟩
      obtain ⟨i, hi⟩ := List.mem_iff_getElem?.mp this
      exact ⟨i, _, hi, rfl⟩
  obtain ⟨who, hw⟩ := Classical.axiomOfChoice owned
  obtain ⟨s', g, hf⟩ := no_deadlock (withNew_reachable orphans h) hw
  exact ⟨who, s', g, hf⟩

end Freshet
