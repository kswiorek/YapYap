/-
  Solution A: ranked admins. Also the rule for everything below the council in solutions B and C.

  Check with: lean Ranked.lean      (Lean 4, no libraries)
-/

namespace Ranked

/-- What the content of an event fixes about it. Ids are content hashes, so nobody can change any of it later,
    and an event that lies about it (an appointment that names someone else, say) is dropped before the fold. -/
structure Rules (Ev : Type) where
  /-- The rank the event is signed with. 0 is the top. -/
  rank  : Ev → Nat
  /-- The appointment that gave the signer this rank; none for the founder. -/
  under : Ev → Option Ev
  /-- `cuts r e`: `r` takes `e` back by name, or `r` removes the signer of `e` without having seen `e`, and `e` was
      not signed under an appointment newer than `r`. -/
  cuts  : Ev → Ev → Bool

variable {Ev : Type} [DecidableEq Ev] (R : Rules Ev)

/-- An event counts when it is stored, its appointment counts, and no removal from a higher rank that counts
    cuts it. The number only bounds the recursion: ranks go down at every step. -/
def countsAt (E : List Ev) : Nat → Ev → Bool
  | 0, _ => false
  | n + 1, e =>
    decide (e ∈ E) &&
    (match R.under e with
      | none => true
      | some g => decide (R.rank g < R.rank e) && countsAt E n g) &&
    E.all fun r => !(R.cuts r e && decide (R.rank r < R.rank e) && countsAt E n r)

/-- The fold: one pass by rank, no restart. -/
def counts (E : List Ev) (e : Ev) : Bool := countsAt R E (R.rank e + 1) e

/-- The rule itself, for any candidate reading `v` of the events. -/
def Reading (E : List Ev) (v : Ev → Bool) : Prop :=
  ∀ e, v e = true ↔
    e ∈ E ∧
    (∀ g, R.under e = some g → R.rank g < R.rank e ∧ v g = true) ∧
    (∀ r ∈ E, R.cuts r e = true → R.rank r < R.rank e → v r = false)

theorem countsAt_iff (E : List Ev) (n : Nat) (e : Ev) :
    countsAt R E (n + 1) e = true ↔
      e ∈ E ∧
      (∀ g, R.under e = some g → R.rank g < R.rank e ∧ countsAt R E n g = true) ∧
      (∀ r ∈ E, R.cuts r e = true → R.rank r < R.rank e → countsAt R E n r = false) := by
  simp only [countsAt, Bool.and_eq_true, decide_eq_true_eq, List.all_eq_true, Bool.not_eq_true',
    Bool.and_eq_false_imp, and_assoc]
  refine and_congr Iff.rfl (and_congr ?_ ?_)
  · cases R.under e with
    | none => simp
    | some g => simp
  · constructor
    · intro h r hr hc hk; exact h r hr ⟨hc, hk⟩
    · intro h r hr hck; exact h r hr hck.1 hck.2

/-- Any bound above the rank gives the same answer. -/
theorem countsAt_eq (E : List Ev) :
    ∀ (k : Nat) (e : Ev) (n m : Nat), R.rank e < k → R.rank e < n → R.rank e < m →
      countsAt R E n e = countsAt R E m e := by
  intro k
  induction k with
  | zero => intro e _ _ h; omega
  | succ k ih =>
    intro e n m hk hn hm
    obtain ⟨n, rfl⟩ : ∃ i, n = i + 1 := ⟨n - 1, by omega⟩
    obtain ⟨m, rfl⟩ : ∃ i, m = i + 1 := ⟨m - 1, by omega⟩
    rw [Bool.eq_iff_iff, countsAt_iff, countsAt_iff]
    have same (x : Ev) (hx : R.rank x < R.rank e) : countsAt R E n x = countsAt R E m x :=
      ih x n m (by omega) (by omega) (by omega)
    refine and_congr Iff.rfl (and_congr ?_ ?_)
    · refine forall_congr' fun g => forall_congr' fun _ => and_congr_right fun hg => ?_
      rw [same g hg]
    · refine forall_congr' fun r => forall_congr' fun _ => forall_congr' fun _ => forall_congr' fun hr => ?_
      rw [same r hr]

/-- The fold obeys the rule. -/
theorem counts_is_a_reading (E : List Ev) : Reading R E (counts R E) := by
  intro e
  unfold counts
  rw [countsAt_iff]
  refine and_congr Iff.rfl (and_congr ?_ ?_)
  · refine forall_congr' fun g => forall_congr' fun _ => and_congr_right fun hg => ?_
    rw [countsAt_eq R E _ g (R.rank e) (R.rank g + 1) (Nat.lt_succ_self _) hg (Nat.lt_succ_self _)]
  · refine forall_congr' fun r => forall_congr' fun _ => forall_congr' fun _ => forall_congr' fun hr => ?_
    rw [countsAt_eq R E _ r (R.rank e) (R.rank r + 1) (Nat.lt_succ_self _) hr (Nat.lt_succ_self _)]

omit [DecidableEq Ev] in
/-- Two readings of two stores agree on every event up to rank `k` if the stores agree below rank `k`.
    Everything else in this file follows from this. -/
theorem readings_agree {E E' : List Ev} {v v' : Ev → Bool} (hv : Reading R E v) (hv' : Reading R E' v')
    (k : Nat) (same : ∀ x, R.rank x < k → (x ∈ E ↔ x ∈ E')) :
    ∀ e, R.rank e ≤ k → (e ∈ E ↔ e ∈ E') → v e = v' e := by
  have main : ∀ (j : Nat) (e : Ev), R.rank e < j → R.rank e ≤ k → (e ∈ E ↔ e ∈ E') → v e = v' e := by
    intro j
    induction j with
    | zero => intro e h; omega
    | succ j ih =>
      intro e hj hk he
      have lower (x : Ev) (hx : R.rank x < R.rank e) : v x = v' x :=
        ih x (by omega) (by omega) (same x (by omega))
      rw [Bool.eq_iff_iff, hv e, hv' e]
      refine and_congr he (and_congr ?_ ?_)
      · refine forall_congr' fun g => forall_congr' fun _ => and_congr_right fun hg => ?_
        rw [lower g hg]
      · constructor
        · intro h r hr hc hlt; rw [← lower r hlt]; exact h r ((same r (by omega)).mpr hr) hc hlt
        · intro h r hr hc hlt; rw [lower r hlt]; exact h r ((same r (by omega)).mp hr) hc hlt
  exact fun e => main _ e (Nat.lt_succ_self _)

/-! ### The properties -/

/-- A1. There is exactly one way to read the events. No restart loop, no tie-break. -/
theorem one_reading (E : List Ev) (v : Ev → Bool) (hv : Reading R E v) : v = counts R E := by
  funext e
  exact readings_agree R hv (counts_is_a_reading R E) (R.rank e) (fun _ _ => Iff.rfl) e (Nat.le_refl _) Iff.rfl

/-- A2. Devices that hold the same events agree, whatever order they arrived in and however often. -/
theorem same_events_same_result (E E' : List Ev) (same : ∀ e, e ∈ E ↔ e ∈ E') : counts R E = counts R E' := by
  funext e
  exact readings_agree R (counts_is_a_reading R E) (counts_is_a_reading R E') (R.rank e)
    (fun x _ => same x) e (Nat.le_refl _) (same e)

/-- A3. Nothing signed at rank `k` or below it changes whether an event of rank `k` or above counts:
    not now, not later, not backdated. -/
theorem no_influence_upward (E new : List Ev) (k : Nat) (low : ∀ x ∈ new, k ≤ R.rank x)
    (e : Ev) (he : R.rank e ≤ k) (stored : e ∈ E) : counts R (E ++ new) e = counts R E e := by
  apply readings_agree R (counts_is_a_reading R _) (counts_is_a_reading R _) k _ e he (by simp [stored])
  intro x hx
  simp only [List.mem_append]
  exact ⟨fun h => h.resolve_right fun hn => by have := low x hn; omega, Or.inl⟩

/-- A4. A removal that counts keeps its effect, whatever anyone at the remover's rank or below adds. -/
theorem removal_lasts (E new : List Ev) (r e : Ev) (stored : r ∈ E) (hr : counts R E r = true)
    (cut : R.cuts r e = true) (above : R.rank r < R.rank e) (low : ∀ x ∈ new, R.rank r ≤ R.rank x) :
    counts R (E ++ new) e = false := by
  have still : counts R (E ++ new) r = true := by
    rw [no_influence_upward R E new (R.rank r) low r (Nat.le_refl _) stored]; exact hr
  cases h : counts R (E ++ new) e with
  | false => rfl
  | true =>
    have := ((counts_is_a_reading R (E ++ new) e).mp h).2.2 r (by simp [stored]) cut above
    rw [still] at this; exact this

/-- The post that appointment `g` gives, of rank `post g`: held while `g` counts and no removal from above that
    rank ends it. `ends r g`: `r` removes the person `g` appoints and `g` is not newer than `r`. -/
def holds (post : Ev → Nat) (ends : Ev → Ev → Bool) (E : List Ev) (g : Ev) : Bool :=
  counts R E g && E.all fun r => !(ends r g && decide (R.rank r < post g) && counts R E r)

/-- A5. An admin loses the post only to someone above: nothing signed at the admin's own rank or below it
    makes a difference. -/
theorem post_is_safe_from_below (post : Ev → Nat) (ends : Ev → Ev → Bool) (E new : List Ev) (g : Ev)
    (down : R.rank g < post g) (stored : g ∈ E) (low : ∀ x ∈ new, post g ≤ R.rank x) :
    holds R post ends (E ++ new) g = holds R post ends E g := by
  have same (x : Ev) (hx : R.rank x < post g) (hs : x ∈ E) : counts R (E ++ new) x = counts R E x :=
    no_influence_upward R E new (post g) low x (by omega) hs
  unfold holds
  rw [same g down stored, Bool.eq_iff_iff]
  simp only [Bool.and_eq_true, List.all_eq_true, Bool.not_eq_true', Bool.and_eq_false_imp, decide_eq_true_eq,
    List.mem_append]
  refine and_congr Iff.rfl ⟨?_, ?_⟩
  · intro h r hr hc; rw [← same r hc.2 hr]; exact h r (Or.inl hr) hc
  · intro h r hr hc
    have hr : r ∈ E := hr.resolve_right fun hn => by have := low r hn; omega
    rw [same r hc.2 hr]; exact h r hr hc

/-- A6. An admin whose own act counts can always remove anyone below, for good, however the others answer. -/
theorem senior_removes_junior (post : Ev → Nat) (ends : Ev → Ev → Bool) (E new : List Ev) (r g : Ev)
    (stored : r ∈ E) (hr : counts R E r = true) (hends : ends r g = true) (above : R.rank r < post g)
    (low : ∀ x ∈ new, R.rank r ≤ R.rank x) :
    holds R post ends (E ++ new) g = false := by
  have still : counts R (E ++ new) r = true := by
    rw [no_influence_upward R E new (R.rank r) low r (Nat.le_refl _) stored]; exact hr
  cases h : holds R post ends (E ++ new) g with
  | false => rfl
  | true =>
    simp only [holds, Bool.and_eq_true, List.all_eq_true, Bool.not_eq_true', Bool.and_eq_false_imp,
      decide_eq_true_eq] at h
    have := h.2 r (by simp [stored]) ⟨hends, above⟩
    rw [still] at this; exact this

/-- The price: nothing ever cuts what the top signs, so a stolen top key cannot be stopped by this rule. -/
theorem the_top_is_irrevocable (E : List Ev) (e : Ev) (top : R.rank e = 0) (founder : R.under e = none)
    (stored : e ∈ E) : counts R E e = true := by
  rw [counts_is_a_reading R E e]
  exact ⟨stored, by simp [founder], fun _ _ _ h => by omega⟩

/-! ## Replays

A concrete event format, and the attacks from the document run on it.
-/

section Replays

/-- `post = some r` appoints `who` at rank `r`; `post = none` removes `who`. -/
structure Act where
  id     : Nat
  signer : Nat
  rank   : Nat
  /-- The id of the appointment it is signed under; 0 for the founder, whose rank is 0. -/
  under  : Nat
  who    : Nat
  post   : Option Nat
  /-- The ids it was written on top of. -/
  seen   : List Nat
deriving DecidableEq

def find (all : List Act) (id : Nat) : Option Act := all.find? fun e => e.id == id

/-- What is checked before the fold: the event really holds the rank it claims, and only appoints below it. -/
def honestForm (founder : Nat) (all : List Act) (e : Act) : Bool :=
  (match find all e.under with
    | none => e.under == 0 && e.signer == founder && e.rank == 0
    | some g => g.who == e.signer && g.post == some e.rank) &&
  (match e.post with | none => true | some r => decide (e.rank < r))

def rules (all : List Act) : Rules Act where
  rank := (·.rank)
  under e := find all e.under
  cuts r e := r.post.isNone && r.who == e.signer && !r.seen.contains e.id &&
    (match find all e.under with | none => true | some g => !g.seen.contains r.id)

def ends (r g : Act) : Bool := r.post.isNone && r.who == g.who && !g.seen.contains r.id

/-- Who holds a post after the fold. -/
def admins (founder : Nat) (stored : List Act) : List Nat :=
  let E := stored.filter (honestForm founder stored)
  (E.filter fun g => g.post.isSome && holds (rules E) (fun g => g.post.getD 0) ends E g).map (·.who)

/-- The founder 1 appoints 2, 3 and 4, in this order of rank. -/
def start : List Act :=
  [⟨11, 1, 0, 0, 2, some 1, []⟩, ⟨12, 1, 0, 0, 3, some 2, [11]⟩, ⟨13, 1, 0, 0, 4, some 3, [11, 12]⟩]

example : admins 1 start = [2, 3, 4] := by decide

/-- 3 is compromised. 2 removes it, 3 answers with backdated removals of everybody. Only 3 is gone. -/
example :
    let removal : Act := ⟨20, 2, 1, 11, 3, none, [11, 12, 13]⟩
    let answers : List Act :=
      [⟨21, 3, 2, 12, 2, none, [12]⟩, ⟨22, 3, 2, 12, 4, none, [12]⟩, ⟨23, 3, 2, 12, 1, none, [12]⟩]
    admins 1 (start ++ answers) = [2, 3] ∧ admins 1 (start ++ answers ++ [removal]) = [2, 4] := by decide

/-- 3 claims rank 0 without an appointment that says so: dropped before the fold. -/
example :
    let forged : List Act := [⟨31, 3, 0, 0, 2, none, []⟩, ⟨32, 3, 0, 12, 2, none, [12]⟩]
    admins 1 (start ++ forged) = [2, 3, 4] := by decide

/-- Two admins of the same rank cannot touch each other. -/
example :
    let equals : List Act := [⟨11, 1, 0, 0, 2, some 1, []⟩, ⟨12, 1, 0, 0, 3, some 1, [11]⟩]
    let duel : List Act := [⟨21, 2, 1, 11, 3, none, [11, 12]⟩, ⟨22, 3, 1, 12, 2, none, [11, 12]⟩]
    admins 1 (equals ++ duel) = [2, 3] := by decide

/-- The founder is lost. 2 removes 3 and appoints 5 without it; 3 is appointed again later and is back. -/
example :
    let acts : List Act :=
      [⟨20, 2, 1, 11, 3, none, [11, 12, 13]⟩, ⟨24, 2, 1, 11, 5, some 4, [11, 12, 13, 20]⟩]
    let back : Act := ⟨25, 2, 1, 11, 3, some 5, [11, 12, 13, 20, 24]⟩
    admins 1 (start ++ acts) = [2, 4, 5] ∧ admins 1 (start ++ acts ++ [back]) = [2, 4, 5, 3] := by decide

/-- 3 appointed 5 and is removed later. 5 keeps the post if the removal has seen it, and loses it otherwise. -/
example :
    let hired : Act := ⟨30, 3, 2, 12, 5, some 4, [12]⟩
    let removal (seen : List Nat) : Act := ⟨20, 2, 1, 11, 3, none, seen⟩
    admins 1 (start ++ [hired, removal [11, 12, 13, 30]]) = [2, 4, 5] ∧
      admins 1 (start ++ [hired, removal [11, 12, 13]]) = [2, 4] := by decide

/-- The limit: with the founder's key a thief removes everybody, and nobody can answer. -/
example :
    let theft : List Act :=
      [⟨41, 1, 0, 0, 2, none, []⟩, ⟨42, 1, 0, 0, 3, none, []⟩, ⟨43, 1, 0, 0, 4, none, []⟩]
    let answer : Act := ⟨44, 2, 1, 11, 1, none, [11]⟩
    admins 1 (start ++ theft ++ [answer]) = [] := by decide

end Replays

end Ranked

#print axioms Ranked.one_reading
#print axioms Ranked.same_events_same_result
#print axioms Ranked.no_influence_upward
#print axioms Ranked.removal_lasts
#print axioms Ranked.post_is_safe_from_below
#print axioms Ranked.senior_removes_junior
#print axioms Ranked.the_top_is_irrevocable
