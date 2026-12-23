/-
  What no fold can promise, whatever its rules are.

  Check with: lean Limits.lean      (Lean 4, no libraries)

  A fold is modelled as any function from the stored events to "who is still an admin". Nothing else is assumed:
  it may use ranks, ids, times, the order of the events or anything else it finds in them.
-/

namespace Limits

/-- One signed statement: `signer` wants `target` gone. -/
structure Removal where
  signer : Nat
  target : Nat

/-! ### 1. One signature is not enough -/

/-- Two admins, one signature per removal. No fold can both keep an honest admin whom only compromised keys
    want gone (`safe`) and drop a compromised admin whom an honest one removed (`effective`). -/
theorem no_fold_settles_a_duel (active : List Removal → Nat → Prop) (a b : Nat) (hab : a ≠ b)
    (safe : ∀ (bad : Nat → Prop) (E : List Removal) (h : Nat),
      ¬ bad h → (∀ r ∈ E, r.target = h → bad r.signer) → active E h)
    (effective : ∀ (bad : Nat → Prop) (E : List Removal) (r : Removal),
      r ∈ E → ¬ bad r.signer → bad r.target → ¬ active E r.target) : False := by
  -- the same two events, read in a world where `b` is the thief and in one where `a` is
  let E : List Removal := [⟨a, b⟩, ⟨b, a⟩]
  have stays : active E a := by
    apply safe (fun x => x = b) E a hab
    intro r hr ht
    simp only [E, List.mem_cons, List.not_mem_nil, or_false] at hr
    rcases hr with rfl | rfl
    · exact absurd ht.symm hab
    · rfl
  exact effective (fun x => x = a) E ⟨b, a⟩ (by simp [E]) (fun h => hab h.symm) rfl stays

/-! ### 2. How many admins it takes -/

/-- How many of the admins `0 … n-1` satisfy `p`. -/
def count (n : Nat) (p : Nat → Bool) : Nat := (List.range n).countP p

/-- Up to `c` compromised admins cannot remove an honest one: if every request to remove `h` was signed by a
    compromised key, `h` stays. -/
def Safe (n c : Nat) (active : List Removal → Nat → Prop) : Prop :=
  ∀ (bad : Nat → Bool) (E : List Removal) (h : Nat), h < n → count n bad ≤ c → bad h = false →
    (∀ r ∈ E, r.target = h → r.signer < n → bad r.signer = true) → active E h

/-- With up to `c` compromised and up to `l` lost admins, the others can remove a compromised one: once each of
    them has signed, it is out. -/
def Recoverable (n c l : Nat) (active : List Removal → Nat → Prop) : Prop :=
  ∀ (bad lost : Nat → Bool) (E : List Removal) (x : Nat), x < n → count n bad ≤ c → count n lost ≤ l →
    bad x = true → (∀ h, h < n → bad h = false → lost h = false → ⟨h, x⟩ ∈ E) → ¬ active E x

theorem count_between (n lo hi : Nat) :
    count n (fun x => decide (lo ≤ x ∧ x < hi)) = min n hi - lo := by
  induction n with
  | zero => simp [count]
  | succ n ih =>
    simp only [count, List.range_succ, List.countP_append, List.countP_cons, List.countP_nil] at ih ⊢
    rw [ih]
    by_cases h : lo ≤ n ∧ n < hi
    · simp only [h, and_self, decide_true, ite_true]; omega
    · simp only [h, decide_false]; simp only [Bool.false_eq_true, ite_false]; omega

/-- Fewer than `2c + l + 1` admins cannot tolerate `c` compromised and `l` lost ones, under any fold. -/
theorem too_few_admins (n c l : Nat) (active : List Removal → Nat → Prop) (hn : 2 ≤ n) (hc : 1 ≤ c)
    (few : n ≤ 2 * c + l) (safe : Safe n c active) (recoverable : Recoverable n c l active) : False := by
  -- two camps `[0,p)` and `[p,p+q)` of at most `c` each ask for each other's removal, the rest is lost
  obtain ⟨p, q, hp, hq, hpc, hqc, hpq, hrest⟩ :
      ∃ p q, 1 ≤ p ∧ 1 ≤ q ∧ p ≤ c ∧ q ≤ c ∧ p + q ≤ n ∧ n - (p + q) ≤ l :=
    ⟨min c (n - 1), min c (n - min c (n - 1)), by omega, by omega, by omega, by omega, by omega, by omega⟩
  let first : Nat → Bool := fun x => decide (0 ≤ x ∧ x < p)
  let second : Nat → Bool := fun x => decide (p ≤ x ∧ x < p + q)
  let lost : Nat → Bool := fun x => decide (p + q ≤ x ∧ x < n)
  let E : List Removal :=
    (List.range n).flatMap fun s => ((List.range n).filter fun t =>
      (first s && second t) || (second s && first t)).map fun t => ⟨s, t⟩
  have mem (s t : Nat) : (⟨s, t⟩ : Removal) ∈ E ↔
      s < n ∧ t < n ∧ ((first s && second t) || (second s && first t)) = true := by
    simp only [E, List.mem_flatMap, List.mem_range, List.mem_map, List.mem_filter, Removal.mk.injEq]
    constructor
    · rintro ⟨s', hs, t', ⟨ht, hst⟩, rfl, rfl⟩; exact ⟨hs, ht, hst⟩
    · rintro ⟨hs, ht, hst⟩; exact ⟨s, hs, t, ⟨ht, hst⟩, rfl, rfl⟩
  -- `p` belongs to the second camp
  have stays : active E p := by
    apply safe first E p (by omega) (by rw [count_between]; omega) (by simp [first])
    rintro ⟨s, t⟩ hr ht hs
    simp only at ht hs ⊢
    subst ht
    have := ((mem s t).mp hr).2.2
    simp only [first, second, Nat.zero_le, true_and, Nat.lt_irrefl, decide_false, Bool.and_false, Bool.or_false,
      Bool.and_eq_true, decide_eq_true_eq] at this ⊢
    exact this.1
  refine recoverable second lost E p (by omega) (by rw [count_between]; omega) (by rw [count_between]; omega)
    (by simp [second]; omega) ?_ stays
  intro h hh notSecond notLost
  refine (mem h p).mpr ⟨hh, by omega, ?_⟩
  simp only [second, lost, decide_eq_false_iff_not] at notSecond notLost
  simp [first, second]
  omega

/-- The fold "out once `c + 1` admins ask for it". -/
def threshold (n c : Nat) (E : List Removal) (x : Nat) : Prop :=
  count n (fun s => E.any fun r => r.signer == s && r.target == x) ≤ c

theorem count_mono (n : Nat) (p q : Nat → Bool) (h : ∀ x, x < n → p x = true → q x = true) :
    count n p ≤ count n q :=
  List.countP_mono_left fun x hx => h x (List.mem_range.mp hx)

theorem count_cover (n : Nat) (p q r : Nat → Bool) (h : ∀ x, x < n → (p x || q x || r x) = true) :
    n ≤ count n p + count n q + count n r := by
  induction n with
  | zero => omega
  | succ n ih =>
    have := ih fun x hx => h x (by omega)
    have last := h n (by omega)
    simp only [count, List.range_succ, List.countP_append, List.countP_cons, List.countP_nil] at this ⊢
    cases hp : p n <;> cases hq : q n <;> cases hr : r n <;> simp [hp, hq, hr] at last ⊢ <;> omega

/-- `2c + l + 1` admins are enough, so the bound is exact. -/
theorem enough_admins (n c l : Nat) (enough : 2 * c + l + 1 ≤ n) :
    Safe n c (threshold n c) ∧ Recoverable n c l (threshold n c) := by
  constructor
  · intro bad E h _ hbad _ onlyBad
    refine Nat.le_trans (count_mono n _ bad ?_) hbad
    intro s hs asked
    simp only [List.any_eq_true, Bool.and_eq_true, beq_iff_eq] at asked
    obtain ⟨r, hr, rfl, rfl⟩ := asked
    exact onlyBad r hr rfl hs
  · intro bad lost E x _ hbad hlost _ allSigned hactive
    have := count_cover n bad lost (fun s => E.any fun r => r.signer == s && r.target == x) (by
      intro s hs
      cases hb : bad s <;> cases hl : lost s <;> simp
      exact ⟨_, allSigned s hs hb hl, rfl, rfl⟩)
    unfold threshold at hactive
    omega

/-! ### 3. Why today's restart loop can swing -/

/-- `v` reads the events consistently: an event counts exactly when nothing that counts cuts it. -/
def Consistent {n : Nat} (cuts : Fin n → Fin n → Bool) (v : Fin n → Bool) : Prop :=
  ∀ e, v e = true ↔ ∀ r, cuts r e = true → v r = false

instance {n : Nat} (cuts : Fin n → Fin n → Bool) (v : Fin n → Bool) : Decidable (Consistent cuts v) :=
  inferInstanceAs (Decidable (∀ _, _))

/-- Two removals that cut each other have two consistent readings, one per winner. -/
theorem two_that_cut_each_other :
    let cuts : Fin 2 → Fin 2 → Bool := fun r e => r != e
    Consistent cuts (fun e => e == 0) ∧ Consistent cuts (fun e => e == 1) := by decide

/-- Three removals in a circle have none at all. -/
theorem three_in_a_circle (v : Fin 3 → Bool) :
    ¬ Consistent (fun r e : Fin 3 => e == r + 1) v := by
  intro h
  have h0 := h 0; have h1 := h 1; have h2 := h 2
  simp only [beq_iff_eq] at h0 h1 h2
  have e0 : (v 0 = true ↔ v 2 = false) := by
    rw [h0]; exact ⟨fun k => k 2 (by decide), fun k r hr => by
      have : r = 2 := by revert hr; revert r; decide
      rw [this]; exact k⟩
  have e1 : (v 1 = true ↔ v 0 = false) := by
    rw [h1]; exact ⟨fun k => k 0 (by decide), fun k r hr => by
      have : r = 0 := by revert hr; revert r; decide
      rw [this]; exact k⟩
  have e2 : (v 2 = true ↔ v 1 = false) := by
    rw [h2]; exact ⟨fun k => k 1 (by decide), fun k r hr => by
      have : r = 1 := by revert hr; revert r; decide
      rw [this]; exact k⟩
  revert e0 e1 e2
  cases v 0 <;> cases v 1 <;> cases v 2 <;> simp

end Limits

#print axioms Limits.no_fold_settles_a_duel
#print axioms Limits.too_few_admins
#print axioms Limits.enough_admins
#print axioms Limits.two_that_cut_each_other
#print axioms Limits.three_in_a_circle
