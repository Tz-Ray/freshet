import Freshet.Model

/-!
# Facts that hold of every part of a cluster

Each invariant in this proof says something about every checkpoint, every owner and every message. The bookkeeping of
"nothing else changed" is the same for all of them and is done once, here.
-/

namespace Freshet

variable {P S V : Type}

/-- `C` holds of every checkpoint, stored or on its way there, `O` of every live owner, and `M` of every message. -/
structure Each (C : P → Checkpoint S V → Prop) (O : Owner P S V → Prop) (M : Msg P V → Prop) (s : Cluster P S V) :
    Prop where
  stored : ∀ p, ∀ c ∈ s.store p, C p c
  saves : ∀ p c, (p, c) ∈ s.saves → C p c
  owners : ∀ i o, s.Has i o → O o
  net : ∀ m ∈ s.net, M m

namespace Cluster

/-- After replacing owner `i`, every owner is either the new one or one that was there before. -/
theorem has_set {s : Cluster P S V} {i j : Nat} {o o' : Owner P S V} (h : (s.set i o).Has j o') :
    (j = i ∧ o' = o) ∨ (j ≠ i ∧ s.Has j o') := by
  simp only [Has, set, List.getElem?_set] at h
  split at h
  · next hij =>
    split at h
    · exact .inl ⟨hij.symm, by simpa using h.symm⟩
    · cases h
  · next hij => exact .inr ⟨fun e => hij e.symm, h⟩

theorem set_has {s : Cluster P S V} {i : Nat} {o o' : Owner P S V} (h : s.Has i o) : (s.set i o').Has i o' := by
  have := (List.getElem?_eq_some_iff.mp h).1
  simp [Has, set, this]

theorem set_has_other {s : Cluster P S V} {i j : Nat} {o o' : Owner P S V} (h : s.Has j o) (hij : j ≠ i) :
    (s.set i o').Has j o := by
  simp only [Has, set, List.getElem?_set]
  rw [ite_eq_right (fun e => hij e.symm)]; exact h

theorem Has.unique {s : Cluster P S V} {i : Nat} {o o' : Owner P S V} (h : s.Has i o) (h' : s.Has i o') : o = o' := by
  simp only [Has] at h h'
  rw [h] at h'
  simpa using h'

end Cluster

namespace Each

variable {C : P → Checkpoint S V → Prop} {O : Owner P S V → Prop} {M : Msg P V → Prop} {s : Cluster P S V}

theorem start : Each C O M (.start : Cluster P S V) where
  stored := by intro p c h; cases h
  saves := by intro p c h; cases h
  owners := by intro i o h; simp [Cluster.Has, Cluster.start] at h
  net := by intro m h; cases h

theorem set (h : Each C O M s) {i : Nat} {o : Owner P S V} (ho : O o) : Each C O M (s.set i o) where
  stored := h.stored
  saves := h.saves
  owners := by
    intro j o' h'
    rcases Cluster.has_set h' with ⟨_, rfl⟩ | ⟨_, h'⟩
    · exact ho
    · exact h.owners j o' h'
  net := h.net

theorem post (h : Each C O M s) {ms : List (Msg P V)} (hm : ∀ m ∈ ms, M m) : Each C O M (s.post ms) where
  stored := h.stored
  saves := h.saves
  owners := h.owners
  net := by
    intro m h'
    rcases List.mem_append.mp h' with h' | h'
    · exact hm m h'
    · exact h.net m h'

/-- Adds a request to store a checkpoint. -/
theorem save (h : Each C O M s) {p : P} {c : Checkpoint S V} (hc : C p c) :
    Each C O M { s with saves := (p, c) :: s.saves } where
  stored := h.stored
  saves := by
    intro q d h'
    rcases List.mem_cons.mp h' with h' | h'
    · cases h'; exact hc
    · exact h.saves q d h'
  owners := h.owners
  net := h.net

/-- The message that a transition takes off the network. -/
theorem message (h : Each C O M s) {before after : List (Msg P V)} {m : Msg P V} (hn : s.net = before ++ m :: after) :
    M m := h.net m (by simp [hn])

/-- The network with one message fewer. -/
theorem rest (h : Each C O M s) {before after : List (Msg P V)} {m : Msg P V} (hn : s.net = before ++ m :: after) :
    Each C O M { s with net := before ++ after } where
  stored := h.stored
  saves := h.saves
  owners := h.owners
  net := by
    intro m' h'
    refine h.net m' ?_
    rw [hn]
    rcases List.mem_append.mp h' with h' | h'
    · exact List.mem_append_left _ h'
    · exact List.mem_append_right _ (List.mem_cons_of_mem _ h')

/-- Weakening. Used when the store has grown. -/
theorem imp {C' : P → Checkpoint S V → Prop} {O' : Owner P S V → Prop} {M' : Msg P V → Prop} (h : Each C O M s)
    (hC : ∀ p c, C p c → C' p c) (hO : ∀ o, O o → O' o) (hM : ∀ m, M m → M' m) : Each C' O' M' s where
  stored p c hc := hC p c (h.stored p c hc)
  saves p c hc := hC p c (h.saves p c hc)
  owners i o ho := hO o (h.owners i o ho)
  net m hm := hM m (h.net m hm)

/-- The store carries out a request. -/
theorem write [DecidableEq P] (h : Each C O M s) {p : P} {c : Checkpoint S V} (hc : (p, c) ∈ s.saves) :
    Each C O M (s.write p c) where
  stored := by
    intro q d hd
    simp only [Cluster.write] at hd
    split at hd
    · next hq =>
      rcases List.mem_cons.mp hd with hd | hd
      · subst hd hq; exact h.saves _ _ hc
      · exact h.stored q d hd
    · exact h.stored q d hd
  saves := h.saves
  owners := h.owners
  net := h.net

/-- Trouble preserves everything that holds of a new owner and of both parts of a message that is cut in two. -/
theorem trouble {sc : Scenario P S V} (h : Each C O M s) {s' : Cluster P S V} (t : Trouble sc s s')
    (hfresh : ∀ p, O (.fresh sc p))
    (hsplit : ∀ u kept first vals more, M (.flow u kept first (vals ++ more)) →
      M (.flow u kept first vals) ∧ M (.flow u kept (first + vals.length) more)) : Each C O M s' := by
  cases t with
  | takeOver p =>
    refine ⟨h.stored, h.saves, ?_, h.net⟩
    intro i o ho
    simp only [Cluster.Has, List.getElem?_append] at ho
    split at ho
    · exact h.owners i o ho
    · have := List.mem_of_getElem? ho
      simp at this
      subst this
      exact hfresh p
  | @crash i o _ =>
    refine ⟨h.stored, h.saves, ?_, h.net⟩
    intro j o' ho
    simp only [Cluster.Has, List.getElem?_set] at ho
    split at ho
    · split at ho <;> simp at ho
    · exact h.owners j o' ho
  | lose hn => exact h.rest hn
  | duplicate hm => exact h.post (by intro m' h'; simp at h'; subst h'; exact h.net _ hm)
  | @split u kept first vals more before after hn =>
    have ⟨h₁, h₂⟩ := hsplit _ _ _ _ _ (h.message hn)
    have hr := h.rest hn
    refine ⟨h.stored, h.saves, h.owners, ?_⟩
    intro m hm
    simp only [List.mem_append, List.mem_cons] at hm
    rcases hm with hm | rfl | rfl | hm
    · exact hr.net m (List.mem_append_left _ hm)
    · exact h₁
    · exact h₂
    · exact hr.net m (List.mem_append_right _ hm)
  | @loseSave r before after hs =>
    refine ⟨h.stored, ?_, h.owners, h.net⟩
    intro p c hc
    refine h.saves p c ?_
    rw [hs]
    rcases List.mem_append.mp hc with hc | hc
    · exact List.mem_append_left _ hc
    · exact List.mem_append_right _ (List.mem_cons_of_mem _ hc)

end Each

/-! ## The newest checkpoint -/

theorem newest_mem {cs : List (Checkpoint S V)} {c : Checkpoint S V} (h : newest cs = some c) : c ∈ cs := by
  induction cs generalizing c with
  | nil => cases h
  | cons a cs ih =>
    simp only [newest] at h
    split at h
    · cases h; simp
    · next d hd => split at h <;> cases h <;> simp [ih hd]

theorem savedUpTo_cons (c : Checkpoint S V) (cs : List (Checkpoint S V)) :
    savedUpTo (c :: cs) = max c.step (savedUpTo cs) := by
  cases h : newest cs with
  | none => simp [savedUpTo, newest, h]
  | some d =>
    simp only [savedUpTo, newest, h]
    by_cases hd : d.step < c.step
    · simp only [hd, ite_true]; omega
    · simp only [hd, ite_false]; omega

theorem le_savedUpTo {cs : List (Checkpoint S V)} {c : Checkpoint S V} (h : c ∈ cs) : c.step ≤ savedUpTo cs := by
  induction cs with
  | nil => cases h
  | cons a cs ih =>
    rw [savedUpTo_cons]
    rcases List.mem_cons.mp h with rfl | h
    · omega
    · have := ih h; omega

theorem savedUpTo_of_newest {cs : List (Checkpoint S V)} {c : Checkpoint S V} (h : newest cs = some c) :
    savedUpTo cs = c.step := by simp [savedUpTo, h]

/-- If anything at all is saved, there is a checkpoint that far. -/
theorem exists_savedUpTo {cs : List (Checkpoint S V)} (h : 0 < savedUpTo cs) :
    ∃ c, newest cs = some c ∧ c ∈ cs ∧ c.step = savedUpTo cs := by
  cases hn : newest cs with
  | none => simp [savedUpTo, hn] at h
  | some c => exact ⟨c, rfl, newest_mem hn, (savedUpTo_of_newest hn).symm⟩

/-- Saves are never undone. -/
theorem savedUpTo_write [DecidableEq P] (s : Cluster P S V) (p : P) (c : Checkpoint S V) (q : P) :
    savedUpTo (s.store q) ≤ savedUpTo ((s.write p c).store q) := by
  by_cases h : 0 < savedUpTo (s.store q)
  · obtain ⟨d, _, hd, he⟩ := exists_savedUpTo h
    rw [← he]
    refine le_savedUpTo ?_
    simp only [Cluster.write]
    split
    · exact List.mem_cons_of_mem _ hd
    · exact hd
  · omega

end Freshet
