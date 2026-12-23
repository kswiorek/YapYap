/-
  Solutions B and C: a council instead of an irrevocable owner.

  Check with: lean Council.lean      (Lean 4, no libraries)

  People and keys are numbers. The signer of an event is a list: the key it is signed with, and the keys that brought
  that key in for the same person (docs/fold/alternatives.md, "Who speaks for a seat"). The list follows from the
  event's own ancestry, so nobody can lie about it and nothing that arrives later changes it.
-/

namespace Council

/-! ## The algorithm -/

/-- One place in the council. -/
structure Seat where
  who   : Nat
  /-- The keys that speak for it. -/
  keys  : List Nat
  /-- How many votes it has on the next term. An admin without a vote has 0. -/
  votes : Nat
  /-- May it act alone on plain members? -/
  admin : Bool
deriving DecidableEq

/-- One term of office. Its id is a hash of its content, so nothing in it ever changes. -/
structure Term where
  id     : Nat
  /-- The ids of the terms before this one, latest first. -/
  line   : List Nat
  seats  : List Seat
  /-- How many votes the next term needs. -/
  quorum : Nat
  /-- The events this term was proposed on top of. -/
  seen   : List Nat
  /-- Acts of single admins that this term takes back. -/
  undo   : List Nat
deriving DecidableEq

structure Vote where
  signer : List Nat
  /-- The length of the longest chain of events below this one, so a device's later vote always has more. -/
  depth  : Nat
  term   : Term
deriving DecidableEq

/-- Does something signed like this speak for the seat? -/
def Seat.speaks (s : Seat) (signer : List Nat) : Bool := signer.any s.keys.contains

/-- The votes of the seats that satisfy `p`. -/
def weight (p : Seat → Bool) : List Seat → Nat
  | [] => 0
  | s :: rest => (if p s then s.votes else 0) + weight p rest

/-- The seat voted for exactly this term, whatever it voted for later. -/
def approves (E : List Vote) (P : Term) (s : Seat) : Bool :=
  E.any fun v => s.speaks v.signer && v.term == P

/-- The vote is for this term or for a later one built on it. -/
def Vote.backs (v : Vote) (P : Term) : Bool := v.term == P || v.term.line.contains P.id

/-- The seat has no newer vote than this one. -/
def newest (E : List Vote) (s : Seat) (v : Vote) : Bool :=
  E.all fun w => !s.speaks w.signer || decide (w.depth ≤ v.depth)

/-- The seat stands behind this term: its newest vote backs it. -/
def supports (E : List Vote) (P : Term) (s : Seat) : Bool :=
  E.any fun v => s.speaks v.signer && v.backs P && newest E s v

def support (E : List Vote) (T P : Term) : Nat := weight (supports E P) T.seats

/-- Somebody can act, the next term can be voted in, and nobody is listed twice. -/
def Term.ok (T : Term) : Bool :=
  T.seats.any (·.admin) && decide (0 < T.quorum) && decide (T.quorum ≤ weight (fun _ => true) T.seats) &&
    decide (T.seats.map (·.who)).Nodup && decide (T.seats.flatMap (·.keys)).Nodup

/-- `P` replaces `T`: it names `T` as the term before it, and enough of `T`'s seats voted for it. -/
def certified (E : List Vote) (T P : Term) : Bool :=
  P.line == T.id :: T.line && P.ok && decide (T.quorum ≤ weight (approves E P) T.seats)

/-- More support wins; between equals, the smaller id. -/
def beats (E : List Vote) (T P Q : Term) : Bool :=
  decide (support E T Q < support E T P ∨ support E T Q = support E T P ∧ P.id ≤ Q.id)

def next (E : List Vote) (T : Term) : Option Term :=
  let certifiedTerms := (E.map (·.term)).filter (certified E T)
  certifiedTerms.find? fun P => certifiedTerms.all (beats E T P)

def longest (E : List Vote) : Nat := E.foldr (fun v n => max v.term.line.length n) 0

def run (E : List Vote) : Nat → Term → Term
  | 0, T => T
  | n + 1, T => match next E T with
    | none => T
    | some P => run E n P

/-- The term in force: from the pinned term, move to the next one for as long as there is one. -/
def current (E : List Vote) (pin : Term) : Term := run E (longest E + 1) pin

/-! ## What the proofs assume

`Real P` says that somebody, honest or not, wrote the term `P` at some time. `bad s` says that somebody else can sign
for the seat `s`: one of its keys, or of the keys these brought in, is in the wrong hands.
-/

/-- What content-hash ids give for free: one id is one term, and a term fixes everything before it. -/
structure Hashed (Real : Term → Prop) : Prop where
  one_term : ∀ P Q, Real P → Real Q → P.id = Q.id → P = Q
  one_line : ∀ P Q, Real P → Real Q → P.id ∈ Q.line → P.id :: P.line <:+ Q.line

/-- `Q` wants to replace the same term as `P`. -/
def Rival (Real : Term → Prop) (P Q : Term) : Prop := Real Q ∧ Q.line = P.line ∧ Q ≠ P

/-! ## Counting votes -/

theorem weight_mono {p q : Seat → Bool} : ∀ seats : List Seat,
    (∀ s ∈ seats, p s = true → q s = true) → weight p seats ≤ weight q seats
  | [], _ => Nat.le_refl _
  | s :: rest, h => by
    have ih := weight_mono rest fun t ht => h t (List.mem_cons_of_mem _ ht)
    have hs := h s (List.mem_cons_self ..)
    simp only [weight]
    cases hp : p s <;> cases hq : q s <;> simp [hp, hq] at hs ⊢ <;> omega

theorem weight_congr {p q : Seat → Bool} (seats : List Seat) (h : ∀ s ∈ seats, p s = q s) :
    weight p seats = weight q seats :=
  Nat.le_antisymm (weight_mono seats fun s hs hp => (h s hs) ▸ hp)
    (weight_mono seats fun s hs hq => (h s hs).symm ▸ hq)

/-- If one group has more votes than another, some seat is in the first and not in the second. -/
theorem someone_else {p q : Seat → Bool} {seats : List Seat} (h : weight q seats < weight p seats) :
    ∃ s ∈ seats, p s = true ∧ q s = false := by
  apply Classical.byContradiction
  intro none
  have := weight_mono (p := p) (q := q) seats fun s hs hp => by
    cases hq : q s with
    | true => rfl
    | false => exact absurd ⟨s, hs, hp, hq⟩ none
  omega

theorem approves_iff {E : List Vote} {P : Term} {s : Seat} :
    approves E P s = true ↔ ∃ v ∈ E, s.speaks v.signer = true ∧ v.term = P := by
  simp [approves, List.any_eq_true]

theorem backs_iff {v : Vote} {P : Term} : v.backs P = true ↔ v.term = P ∨ P.id ∈ v.term.line := by
  simp [Vote.backs]

theorem supports_iff {E : List Vote} {P : Term} {s : Seat} :
    supports E P s = true ↔ ∃ v ∈ E, s.speaks v.signer = true ∧ v.backs P = true ∧
      ∀ w ∈ E, s.speaks w.signer = true → w.depth ≤ v.depth := by
  simp only [supports, newest, List.any_eq_true, Bool.and_eq_true, List.all_eq_true, Bool.or_eq_true,
    Bool.not_eq_true', decide_eq_true_eq, and_assoc]
  refine exists_congr fun v => and_congr_right fun _ => and_congr_right fun _ => and_congr_right fun _ => ?_
  refine forall_congr' fun w => forall_congr' fun _ => ?_
  cases s.speaks w.signer <;> simp

theorem certified_iff {E : List Vote} {T P : Term} : certified E T P = true ↔
    P.line = T.id :: T.line ∧ P.ok = true ∧ T.quorum ≤ weight (approves E P) T.seats := by
  simp [certified, and_assoc]

theorem beats_iff {E : List Vote} {T P Q : Term} : beats E T P Q = true ↔
    support E T Q < support E T P ∨ support E T Q = support E T P ∧ P.id ≤ Q.id := by
  simp [beats]

theorem quorum_pos {T : Term} (h : T.ok = true) : 0 < T.quorum := by
  simp only [Term.ok, Bool.and_eq_true, decide_eq_true_eq] at h; exact h.1.1.1.2

/-- A seat that voted has a newest vote. -/
theorem exists_newest {s : Seat} : ∀ {E : List Vote}, (∃ v ∈ E, s.speaks v.signer = true) →
    ∃ u ∈ E, s.speaks u.signer = true ∧ ∀ w ∈ E, s.speaks w.signer = true → w.depth ≤ u.depth
  | [], ⟨_, h, _⟩ => by cases h
  | x :: E, ⟨v, hv, hs⟩ => by
    by_cases rest : ∃ v ∈ E, s.speaks v.signer = true
    · obtain ⟨u, hu, hsu, top⟩ := exists_newest rest
      by_cases newer : s.speaks x.signer = true ∧ u.depth < x.depth
      · refine ⟨x, by simp, newer.1, fun w hw hsw => ?_⟩
        rcases List.mem_cons.mp hw with rfl | hw
        · exact Nat.le_refl _
        · have := top w hw hsw; omega
      · refine ⟨u, by simp [hu], hsu, fun w hw hsw => ?_⟩
        rcases List.mem_cons.mp hw with rfl | hw
        · exact Nat.le_of_not_lt fun h => newer ⟨hsw, h⟩
        · exact top w hw hsw
    · have old (w : Vote) (hw : w ∈ E) (hsw : s.speaks w.signer = true) : False := rest ⟨w, hw, hsw⟩
      rcases List.mem_cons.mp hv with rfl | hv
      · refine ⟨v, by simp, hs, fun w hw hsw => ?_⟩
        rcases List.mem_cons.mp hw with rfl | hw
        · exact Nat.le_refl _
        · exact (old w hw hsw).elim
      · exact (old v hv hs).elim

/-! ## Choosing the next term -/

theorem exists_best (E : List Vote) (T : Term) :
    ∀ l : List Term, l ≠ [] → ∃ P ∈ l, ∀ Q ∈ l, beats E T P Q = true
  | [], h => absurd rfl h
  | [a], _ => ⟨a, by simp, by simp [beats_iff]⟩
  | a :: b :: rest, _ => by
    obtain ⟨P, hP, best⟩ := exists_best E T (b :: rest) (by simp)
    by_cases h : beats E T a P = true
    · refine ⟨a, by simp, fun Q hQ => ?_⟩
      rcases List.mem_cons.mp hQ with rfl | hQ
      · simp [beats_iff]
      · have := best Q hQ; rw [beats_iff] at *; omega
    · refine ⟨P, List.mem_cons_of_mem _ hP, fun Q hQ => ?_⟩
      rcases List.mem_cons.mp hQ with rfl | hQ
      · rw [beats_iff] at *; omega
      · exact best Q hQ

theorem next_some {E : List Vote} {T P : Term} (h : next E T = some P) :
    (∃ v ∈ E, v.term = P) ∧ certified E T P = true ∧
      ∀ v ∈ E, certified E T v.term = true → beats E T P v.term = true := by
  have best := List.find?_some h
  have mem := List.mem_of_find?_eq_some h
  simp only [List.mem_filter, List.mem_map] at mem
  simp only [List.all_eq_true, List.mem_filter, List.mem_map] at best
  exact ⟨mem.1, mem.2, fun v hv hc => best _ ⟨⟨v, hv, rfl⟩, hc⟩⟩

theorem next_none {E : List Vote} {T : Term} :
    next E T = none ↔ ∀ v ∈ E, certified E T v.term = false := by
  constructor
  · intro h v hv
    cases hc : certified E T v.term with
    | false => rfl
    | true =>
      obtain ⟨P, hP, best⟩ := exists_best E T ((E.map (·.term)).filter (certified E T))
        (List.ne_nil_of_mem (List.mem_filter.mpr ⟨List.mem_map.mpr ⟨v, hv, rfl⟩, hc⟩))
      have := List.find?_eq_none.mp h P hP
      exact absurd (List.all_eq_true.mpr best) this
  · intro h
    refine List.find?_eq_none.mpr fun P hP => ?_
    obtain ⟨hP, hc⟩ := List.mem_filter.mp hP
    obtain ⟨v, hv, rfl⟩ := List.mem_map.mp hP
    rw [h v hv] at hc; cases hc

/-- The one that beats all others is the next term. -/
theorem next_eq {Real : Term → Prop} (hashed : Hashed Real) {E : List Vote} (real : ∀ v ∈ E, Real v.term)
    {T P : Term} (stored : ∃ v ∈ E, v.term = P) (hc : certified E T P = true)
    (best : ∀ v ∈ E, certified E T v.term = true → beats E T P v.term = true) : next E T = some P := by
  obtain ⟨p, hp, rfl⟩ := stored
  cases h : next E T with
  | none => rw [next_none.mp h p hp] at hc; cases hc
  | some Q =>
    obtain ⟨⟨q, hq, rfl⟩, hcq, bestQ⟩ := next_some h
    have a := best q hq hcq
    have b := bestQ p hp hc
    rw [beats_iff] at a b
    rw [hashed.one_term _ _ (real q hq) (real p hp) (by omega)]

/-- A certified term has a vote in the store, from one of the seats. -/
theorem certified_stored {E : List Vote} {T P : Term} (ok : T.ok = true) (h : certified E T P = true) :
    ∃ s ∈ T.seats, ∃ v ∈ E, s.speaks v.signer = true ∧ v.term = P := by
  have pos := quorum_pos ok
  have enough := (certified_iff.mp h).2.2
  have zero : weight (fun _ => false) T.seats = 0 := by
    induction T.seats with
    | nil => rfl
    | cons s rest ih => simp [weight, ih]
  obtain ⟨s, hs, ha, _⟩ := someone_else (p := approves E P) (q := fun _ => false) (seats := T.seats) (by omega)
  exact ⟨s, hs, approves_iff.mp ha⟩

/-! ## Following the terms -/

/-- `Reaches E S T`: starting at `S`, the fold passes through `T`. -/
inductive Reaches (E : List Vote) : Term → Term → Prop
  | here (T : Term) : Reaches E T T
  | step {S P T : Term} : next E S = some P → Reaches E P T → Reaches E S T

theorem length_le_longest {E : List Vote} {v : Vote} (h : v ∈ E) : v.term.line.length ≤ longest E := by
  induction E with
  | nil => cases h
  | cons w E ih =>
    simp only [longest, List.foldr_cons] at ih ⊢
    rcases List.mem_cons.mp h with rfl | h
    · omega
    · have := ih h; omega

theorem next_length {E : List Vote} {T P : Term} (h : next E T = some P) :
    P.line.length = T.line.length + 1 ∧ P.line.length ≤ longest E := by
  obtain ⟨⟨v, hv, rfl⟩, hc, _⟩ := next_some h
  exact ⟨by rw [(certified_iff.mp hc).1]; simp, length_le_longest hv⟩

theorem run_reaches (E : List Vote) : ∀ (n : Nat) (T : Term), Reaches E T (run E n T)
  | 0, T => .here T
  | n + 1, T => by
    unfold run
    cases h : next E T with
    | none => exact .here T
    | some P => exact .step h (run_reaches E n P)

theorem run_ends (E : List Vote) : ∀ (n : Nat) (T : Term), longest E < T.line.length + n →
    next E (run E n T) = none
  | 0, T, h => by
    show next E T = none
    cases hn : next E T with
    | none => rfl
    | some P => have := next_length hn; omega
  | n + 1, T, h => by
    unfold run
    cases hn : next E T with
    | none => exact hn
    | some P => exact run_ends E n P (by have := next_length hn; omega)

theorem reaches_current (E : List Vote) (pin : Term) : Reaches E pin (current E pin) := run_reaches ..

/-- The fold stops only where nothing is certified. -/
theorem current_is_last (E : List Vote) (pin : Term) : next E (current E pin) = none :=
  run_ends _ _ _ (by omega)

theorem last_is_unique {E : List Vote} {S T U : Term} (a : Reaches E S T) (b : Reaches E S U)
    (ha : next E T = none) (hb : next E U = none) : T = U := by
  induction a with
  | here S =>
    cases b with
    | here => rfl
    | step h _ => rw [ha] at h; cases h
  | step h _ ih =>
    cases b with
    | here => rw [hb] at h; cases h
    | step h' b => rw [h] at h'; cases h'; exact ih b ha

/-- Two stores that choose the same next term along the way end at the same term. -/
theorem current_congr {E E' : List Vote} {pin : Term}
    (same : ∀ T, Reaches E pin T → next E' T = next E T) : current E' pin = current E pin := by
  have carry : ∀ {S T}, Reaches E S T → (∀ U, Reaches E S U → next E' U = next E U) → Reaches E' S T := by
    intro S T h
    induction h with
    | here T => intro _; exact .here T
    | step h _ ih =>
      intro same
      exact .step ((same _ (.here _)).trans h) (ih fun U hU => same U (.step h hU))
  exact last_is_unique (reaches_current E' pin) (carry (reaches_current E pin) same) (current_is_last E' pin)
    ((same _ (reaches_current E pin)).trans (current_is_last E pin))

/-! ## The properties -/

/-- C1. Devices with the same votes have the same council, whatever order the votes arrived in. -/
theorem same_votes_same_council {Real : Term → Prop} (hashed : Hashed Real) {E E' : List Vote}
    (real : ∀ v ∈ E, Real v.term) (same : ∀ v, v ∈ E' ↔ v ∈ E) (pin : Term) :
    current E' pin = current E pin := by
  have hap (P : Term) : approves E' P = approves E P := by
    funext s; rw [Bool.eq_iff_iff, approves_iff, approves_iff]; simp only [same]
  have hsu (P : Term) : supports E' P = supports E P := by
    funext s; rw [Bool.eq_iff_iff, supports_iff, supports_iff]; simp only [same]
  have hce (T P : Term) : certified E' T P = certified E T P := by simp only [certified, hap]
  have hbe (T P Q : Term) : beats E' T P Q = beats E T P Q := by
    rw [Bool.eq_iff_iff, beats_iff, beats_iff]; simp only [support, hsu]
  apply current_congr
  intro T _
  cases h : next E T with
  | none => exact next_none.mpr fun v hv => by rw [hce]; exact next_none.mp h v ((same v).mp hv)
  | some P =>
    obtain ⟨⟨v, hv, hP⟩, hc, best⟩ := next_some h
    refine next_eq hashed (fun v hv => real v ((same v).mp hv)) ⟨v, (same v).mpr hv, hP⟩
      (by rw [hce]; exact hc) fun w hw hcw => ?_
    rw [hbe]; exact best w ((same w).mp hw) (by rw [← hce]; exact hcw)

theorem reaches_ok {E : List Vote} {S T : Term} (h : Reaches E S T) (ok : S.ok = true) : T.ok = true := by
  induction h with
  | here => exact ok
  | step h _ ih => exact ih (certified_iff.mp (next_some h).2.1).2.1

/-- C2. There is always an admin, and always a council that can vote in the next term. -/
theorem never_without_admins (E : List Vote) (pin : Term) (ok : pin.ok = true) :
    (∃ s ∈ (current E pin).seats, s.admin = true) ∧ 0 < (current E pin).quorum ∧
      (current E pin).quorum ≤ weight (fun _ => true) (current E pin).seats := by
  have := reaches_ok (reaches_current E pin) ok
  simp only [Term.ok, Bool.and_eq_true, decide_eq_true_eq, List.any_eq_true] at this
  exact ⟨this.1.1.1.1, this.1.1.1.2, this.1.1.2⟩

/-- Without a quorum of bad seats, every new term has an honest voter behind it. -/
theorem honest_voter {E : List Vote} {T P : Term} {bad : Seat → Bool} (few : weight bad T.seats < T.quorum)
    (h : certified E T P = true) :
    ∃ s ∈ T.seats, bad s = false ∧ ∃ v ∈ E, s.speaks v.signer = true ∧ v.term = P := by
  obtain ⟨s, hs, ha, hb⟩ := someone_else (Nat.lt_of_lt_of_le few (certified_iff.mp h).2.2)
  exact ⟨s, hs, hb, approves_iff.mp ha⟩

/-- C3. Whatever honest voters insist on holds, no matter what the bad seats sign or when. `I` is any condition
    that holds at the start, that honest voters check before they vote, and that keeps the bad seats below the
    quorum. -/
theorem a_minority_cannot_take_over {E : List Vote} {pin : Term} (bad : Seat → Bool) (I : Term → Prop)
    (start : I pin) (few : ∀ T, I T → weight bad T.seats < T.quorum)
    (careful : ∀ v ∈ E, ∀ s, bad s = false → s.speaks v.signer = true → I v.term) : I (current E pin) := by
  have : ∀ {S T}, Reaches E S T → I S → I T := by
    intro S T h
    induction h with
    | here => exact id
    | step h _ ih =>
      intro hS
      obtain ⟨s, _, good, v, hv, hs, rfl⟩ := honest_voter (few _ hS) (next_some h).2.1
      exact ih (careful v hv s good hs)
  exact this (reaches_current E pin) start

/-- C3, for the fear that started this: an attacker below the quorum cannot take away the seat of an admin whom no
    honest voter wants to lose. -/
theorem an_admin_stays {E : List Vote} {pin : Term} (bad : Seat → Bool) (a : Seat)
    (start : a ∈ pin.seats ∧ weight bad pin.seats < pin.quorum)
    (careful : ∀ v ∈ E, ∀ s, bad s = false → s.speaks v.signer = true →
      a ∈ v.term.seats ∧ weight bad v.term.seats < v.term.quorum) :
    a ∈ (current E pin).seats :=
  (a_minority_cannot_take_over bad (fun T => a ∈ T.seats ∧ weight bad T.seats < T.quorum) start
    (fun _ h => h.2) careful).1

/-- `P` is settled at `T`: no rival can win any more, whatever the bad seats sign. Either it cannot get its quorum,
    or the honest support of `P` outweighs all it could ever get. -/
def Settled (Real : Term → Prop) (E : List Vote) (bad : Seat → Bool) (T P : Term) : Prop :=
  next E T = some P ∧ ∀ Q, Rival Real P Q →
    weight (fun s => bad s || approves E Q s) T.seats < T.quorum ∨
    weight (fun s => bad s || supports E Q s) T.seats < weight (fun s => !bad s && supports E P s) T.seats

/-- C4. The heavier side decides, and that settles it: `P` has its quorum, the honest seats behind it outweigh the
    bad ones, and no honest seat stands behind a rival. What anybody voted for earlier does not matter. -/
theorem the_heavier_side_decides {Real : Term → Prop} (hashed : Hashed Real) {E : List Vote}
    (real : ∀ v ∈ E, Real v.term) {T P : Term} (bad : Seat → Bool)
    (okT : T.ok = true) (after : P.line = T.id :: T.line) (okP : P.ok = true)
    (enough : T.quorum ≤ weight (approves E P) T.seats)
    (heavier : weight bad T.seats < weight (fun s => !bad s && supports E P s) T.seats)
    (united : ∀ Q, Rival Real P Q → ∀ s ∈ T.seats, supports E Q s = true → bad s = true) :
    Settled Real E bad T P := by
  have hc : certified E T P = true := certified_iff.mpr ⟨after, okP, enough⟩
  obtain ⟨_, _, v, hv, _, hP⟩ := certified_stored okT hc
  have mine : weight (fun s => !bad s && supports E P s) T.seats ≤ support E T P :=
    weight_mono _ fun s _ hs => (Bool.and_eq_true .. ▸ hs).2
  refine ⟨next_eq hashed real ⟨v, hv, hP⟩ hc fun w hw hcw => ?_, fun Q hQ => Or.inr ?_⟩
  · by_cases h : w.term = P
    · rw [h]; simp [beats_iff]
    · have : support E T w.term ≤ weight bad T.seats :=
        weight_mono _ fun s hm hs => united _ ⟨real w hw, by rw [(certified_iff.mp hcw).1, after], h⟩ _ hm hs
      rw [beats_iff]; omega
  · refine Nat.lt_of_le_of_lt (weight_mono _ fun s hm hs => ?_) heavier
    rcases Bool.or_eq_true .. ▸ hs with hs | hs
    · exact hs
    · exact united Q hQ s hm hs

/-- C4 in one line: any honest quorum that agrees can replace anybody, lost or compromised, without their help. -/
theorem a_quorum_can_replace_anyone {Real : Term → Prop} (hashed : Hashed Real) {E : List Vote}
    (real : ∀ v ∈ E, Real v.term) {T P : Term} (bad : Seat → Bool)
    (okT : T.ok = true) (after : P.line = T.id :: T.line) (okP : P.ok = true)
    (few : weight bad T.seats < T.quorum)
    (agreed : T.quorum ≤ weight (fun s => !bad s && approves E P s && supports E P s) T.seats)
    (united : ∀ Q, Rival Real P Q → ∀ s ∈ T.seats, supports E Q s = true → bad s = true) :
    Settled Real E bad T P := by
  refine the_heavier_side_decides hashed real bad okT after okP (Nat.le_trans agreed (weight_mono _ ?_))
    (Nat.lt_of_lt_of_le few (Nat.le_trans agreed (weight_mono _ ?_))) united
  · intro s _ hs; simp only [Bool.and_eq_true] at hs; exact hs.1.2
  · intro s _ hs; simp only [Bool.and_eq_true] at hs ⊢; exact ⟨hs.1.1, hs.2⟩

/-- C4, when honest voters are split: a quorum for anything always moves the council on, and never to a term
    without an honest voter behind it. Nothing can get stuck between two proposals. -/
theorem a_quorum_always_moves_on {E : List Vote} {T P : Term} (bad : Seat → Bool) (okT : T.ok = true)
    (few : weight bad T.seats < T.quorum) (h : certified E T P = true) :
    ∃ Q, next E T = some Q ∧
      ∃ s ∈ T.seats, bad s = false ∧ ∃ v ∈ E, s.speaks v.signer = true ∧ v.term = Q := by
  cases hn : next E T with
  | some Q => exact ⟨Q, rfl, honest_voter few (next_some hn).2.1⟩
  | none =>
    obtain ⟨_, _, v, hv, _, rfl⟩ := certified_stored okT h
    rw [next_none.mp hn v hv] at h; cases h

/-- C5a. Without a split among honest voters, a term is settled the moment it has its quorum. -/
theorem settled_at_once {Real : Term → Prop} {E : List Vote} {T P : Term} {bad : Seat → Bool}
    (h : next E T = some P) (few : weight bad T.seats < T.quorum)
    (united : ∀ Q, Rival Real P Q → ∀ s ∈ T.seats, approves E Q s = true → bad s = true) :
    Settled Real E bad T P := by
  refine ⟨h, fun Q hQ => Or.inl (Nat.lt_of_le_of_lt (weight_mono _ fun s hm hs => ?_) few)⟩
  rcases Bool.or_eq_true .. ▸ hs with hs | hs
  · exact hs
  · exact united Q hQ s hm hs

/-- One vote cannot back two rivals. -/
theorem no_vote_backs_both {Real : Term → Prop} (hashed : Hashed Real) {P Q : Term} (realP : Real P)
    (rival : Rival Real P Q) {v : Vote} (real : Real v.term) (hP : v.backs P = true) (hQ : v.backs Q = true) :
    False := by
  obtain ⟨realQ, line, ne⟩ := rival
  rcases backs_iff.mp hP with eP | mP <;> rcases backs_iff.mp hQ with eQ | mQ
  · exact ne (eQ.symm.trans eP)
  · have := (hashed.one_line Q v.term realQ real mQ).length_le
    rw [eP, ← line] at this; simp at this; omega
  · have := (hashed.one_line P v.term realP real mP).length_le
    rw [eQ, line] at this; simp at this; omega
  · have onP := hashed.one_line P v.term realP real mP
    have onQ := hashed.one_line Q v.term realQ real mQ
    have same := (List.suffix_of_suffix_length_le onQ onP (by simp [line])).eq_of_length (by simp [line])
    simp only [List.cons.injEq] at same
    exact ne (hashed.one_term Q P realQ realP same.1)

/-- A seat that only builds on `P` from now on keeps standing behind it. -/
theorem keeps_supporting {E E' : List Vote} {P : Term} {s : Seat} (more : ∀ v ∈ E, v ∈ E')
    (loyal : ∀ v ∈ E', s.speaks v.signer = true → v ∈ E ∨ v.backs P = true) (h : supports E P s = true) :
    supports E' P s = true := by
  obtain ⟨v, hv, hs, hb, top⟩ := supports_iff.mp h
  obtain ⟨u, hu, hsu, topu⟩ := exists_newest ⟨v, more v hv, hs⟩
  by_cases old : u ∈ E
  · have := top u old hsu
    exact supports_iff.mpr ⟨v, more v hv, hs, hb, fun w hw hsw => Nat.le_trans (topu w hw hsw) this⟩
  · exact supports_iff.mpr ⟨u, hu, hsu, (loyal u hu hsu).resolve_left old, topu⟩

/-- C5b. A settled term stays, whatever the bad seats still sign, as long as honest voters only build on it. -/
theorem settled_stays {Real : Term → Prop} (hashed : Hashed Real) {E E' : List Vote}
    (real : ∀ v ∈ E', Real v.term) {T P : Term} {bad : Seat → Bool} (h : Settled Real E bad T P)
    (more : ∀ v ∈ E, v ∈ E')
    (loyal : ∀ v ∈ E', ∀ s ∈ T.seats, bad s = false → s.speaks v.signer = true → v ∈ E ∨ v.backs P = true) :
    next E' T = some P := by
  obtain ⟨hn, margin⟩ := h
  obtain ⟨⟨p, hp, hP⟩, hc, _⟩ := next_some hn
  obtain ⟨after, okP, enough⟩ := certified_iff.mp hc
  have realP : Real P := hP ▸ real p (more p hp)
  have hc' : certified E' T P = true := certified_iff.mpr ⟨after, okP, Nat.le_trans enough
    (weight_mono _ fun s _ hs => by
      obtain ⟨v, hv, hm, hb⟩ := approves_iff.mp hs
      exact approves_iff.mpr ⟨v, more v hv, hm, hb⟩)⟩
  refine next_eq hashed real ⟨p, more p hp, hP⟩ hc' fun w hw hcw => ?_
  by_cases hne : w.term = P
  · rw [hne]; simp [beats_iff]
  · have rival : Rival Real P w.term := ⟨real w hw, by rw [(certified_iff.mp hcw).1, after], hne⟩
    -- an honest vote for the rival is an old one
    have old (v : Vote) (hv : v ∈ E') (s : Seat) (hT : s ∈ T.seats) (good : bad s = false)
        (hs : s.speaks v.signer = true) (hb : v.backs w.term = true) : v ∈ E :=
      (loyal v hv s hT good hs).resolve_right fun hP => no_vote_backs_both hashed realP rival (real v hv) hP hb
    rcases margin _ rival with short | outweighed
    · have : weight (approves E' w.term) T.seats ≤ weight (fun s => bad s || approves E w.term s) T.seats :=
        weight_mono _ fun s hT hs => by
          cases good : bad s with
          | true => rfl
          | false =>
            obtain ⟨v, hv, hm, hb⟩ := approves_iff.mp hs
            simp only [Bool.false_or]
            exact approves_iff.mpr ⟨v, old v hv s hT good hm (backs_iff.mpr (Or.inl hb)), hm, hb⟩
      have := (certified_iff.mp hcw).2.2
      omega
    · have : support E' T w.term ≤ weight (fun s => bad s || supports E w.term s) T.seats :=
        weight_mono _ fun s hT hs => by
          cases good : bad s with
          | true => rfl
          | false =>
            obtain ⟨v, hv, hm, hb, top⟩ := supports_iff.mp hs
            simp only [Bool.false_or]
            exact supports_iff.mpr ⟨v, old v hv s hT good hm hb, hm, hb, fun u hu => top u (more u hu)⟩
      have : weight (fun s => !bad s && supports E P s) T.seats ≤ support E' T P :=
        weight_mono _ fun s hT hs => by
          simp only [Bool.and_eq_true, Bool.not_eq_true'] at hs
          exact keeps_supporting more (fun v hv => loyal v hv s hT hs.1) hs.2
      rw [beats_iff]; omega

/-- Every step from `S` to `T` is settled. -/
inductive SettledTo (Real : Term → Prop) (E : List Vote) (bad : Seat → Bool) : Term → Term → Prop
  | here (T : Term) : SettledTo Real E bad T T
  | step {S P T : Term} : Settled Real E bad S P → SettledTo Real E bad P T → SettledTo Real E bad S T

theorem settled_line {Real : Term → Prop} {E : List Vote} {bad : Seat → Bool} {P T : Term}
    (h : SettledTo Real E bad P T) : T = P ∨ P.id ∈ T.line := by
  have : T = P ∨ P.id :: P.line <:+ T.line := by
    induction h with
    | here => exact Or.inl rfl
    | @step S P T h _ ih =>
      have after := (certified_iff.mp (next_some h.1).2.1).1
      have on : S.id :: S.line <:+ P.line := after ▸ List.suffix_refl _
      rcases ih with rfl | hl
      · exact Or.inr on
      · exact Or.inr ((on.trans (List.suffix_cons ..)).trans hl)
  exact this.imp id fun h => h.subset (by simp)

/-- C5c. The whole history stays: once every step up to `T` is settled and honest voters only build on `T`, no
    late or backdated vote takes the council back to before `T`. -/
theorem settled_history_stays {Real : Term → Prop} (hashed : Hashed Real) {E E' : List Vote}
    (real : ∀ v ∈ E', Real v.term) {bad : Seat → Bool} {pin T : Term} (realT : Real T)
    (h : SettledTo Real E bad pin T) (more : ∀ v ∈ E, v ∈ E')
    (loyal : ∀ v ∈ E', ∀ s, bad s = false → s.speaks v.signer = true → v ∈ E ∨ v.backs T = true) :
    Reaches E' pin T := by
  induction h with
  | here T => exact .here T
  | @step S P T hs rest ih =>
    refine .step (settled_stays hashed real hs more fun v hv s _ good hm => (loyal v hv s good hm).imp id ?_)
      (ih realT loyal)
    -- a vote that builds on `T` builds on `P` as well, because `T` does
    intro onT
    rcases settled_line rest with rfl | hP
    · exact onT
    · rcases backs_iff.mp onT with e | m
      · exact backs_iff.mpr (Or.inr (e ▸ hP))
      · exact backs_iff.mpr (Or.inr ((hashed.one_line T v.term realT (real v hv) m).subset
          (List.mem_cons_of_mem _ hP)))

/-- C6. Moving the pin forward along the current terms changes nothing. -/
theorem the_pin_can_move_forward {E : List Vote} {pin T : Term} (h : Reaches E pin T) :
    current E T = current E pin := by
  have join : ∀ {S T U}, Reaches E S T → Reaches E T U → Reaches E S U := by
    intro S T U a b
    induction a with
    | here => exact b
    | step h _ ih => exact .step h (ih b)
  exact last_is_unique (join h (reaches_current E T)) (reaches_current E pin) (current_is_last E T)
    (current_is_last E pin)

/-- C7. Keys that speak for no seat from the pin on are powerless, however many there are and whatever they sign:
    a former owner's or a former admin's old phone cannot take the network back. -/
theorem former_seats_are_powerless {Real : Term → Prop} (hashed : Hashed Real) {E new : List Vote}
    (real : ∀ v ∈ E ++ new, Real v.term) {pin : Term} (ok : pin.ok = true)
    (former : ∀ T, Reaches E pin T → ∀ v ∈ new, ∀ s ∈ T.seats, s.speaks v.signer = false) :
    current (E ++ new) pin = current E pin := by
  apply current_congr
  intro T hT
  have okT := reaches_ok hT ok
  have mine {s : Seat} (hs : s ∈ T.seats) {v : Vote} (hv : v ∈ E ++ new) (hm : s.speaks v.signer = true) : v ∈ E :=
    (List.mem_append.mp hv).resolve_right fun hn => by rw [former T hT v hn s hs] at hm; cases hm
  have hap (P : Term) : ∀ s ∈ T.seats, approves (E ++ new) P s = approves E P s := fun s hs => by
    rw [Bool.eq_iff_iff, approves_iff, approves_iff]
    constructor
    · rintro ⟨v, hv, hm, hP⟩; exact ⟨v, mine hs hv hm, hm, hP⟩
    · rintro ⟨v, hv, h⟩; exact ⟨v, List.mem_append_left _ hv, h⟩
  have hsu (P : Term) : ∀ s ∈ T.seats, supports (E ++ new) P s = supports E P s := fun s hs => by
    rw [Bool.eq_iff_iff, supports_iff, supports_iff]
    constructor
    · rintro ⟨v, hv, hm, hP, top⟩
      exact ⟨v, mine hs hv hm, hm, hP, fun w hw => top w (List.mem_append_left _ hw)⟩
    · rintro ⟨v, hv, hm, hP, top⟩
      exact ⟨v, List.mem_append_left _ hv, hm, hP, fun w hw hsw => top w (mine hs hw hsw) hsw⟩
  have hce (P : Term) : certified (E ++ new) T P = certified E T P := by
    simp only [certified, weight_congr T.seats (hap P)]
  have hbe (P Q : Term) : beats (E ++ new) T P Q = beats E T P Q := by
    rw [Bool.eq_iff_iff, beats_iff, beats_iff]
    simp only [support, weight_congr T.seats (hsu P), weight_congr T.seats (hsu Q)]
  have back {v : Vote} (hc : certified (E ++ new) T v.term = true) : ∃ w ∈ E, w.term = v.term := by
    rw [hce] at hc
    obtain ⟨_, _, w, hw, _, h⟩ := certified_stored okT hc
    exact ⟨w, hw, h⟩
  cases h : next E T with
  | none =>
    refine next_none.mpr fun v _ => ?_
    cases hc : certified (E ++ new) T v.term with
    | false => rfl
    | true =>
      obtain ⟨w, hw, he⟩ := back hc
      rw [hce, ← he, next_none.mp h w hw] at hc; cases hc
  | some P =>
    obtain ⟨⟨v, hv, hP⟩, hc, best⟩ := next_some h
    refine next_eq hashed real ⟨v, List.mem_append_left _ hv, hP⟩ (by rw [hce]; exact hc) fun w _ hcw => ?_
    obtain ⟨u, hu, he⟩ := back hcw
    rw [hbe, ← he]; exact best u hu (by rw [he, ← hce]; exact hcw)

/-! ## Solution C: the owner keeps acting alone, trustees can overrule together

The owner has `2t - 1` votes, each trustee 2, other admins none, and a term needs `2t - 1`.
-/

theorem weight_append (p : Seat → Bool) (a b : List Seat) : weight p (a ++ b) = weight p a + weight p b := by
  induction a with
  | nil => simp [weight]
  | cons s rest ih => simp only [List.cons_append, weight, ih]; omega

theorem weight_trustees (p : Seat → Bool) (trustees : List Seat) (two : ∀ s ∈ trustees, s.votes = 2) :
    weight p trustees = 2 * trustees.countP p := by
  induction trustees with
  | nil => rfl
  | cons s rest ih =>
    simp only [weight, ih fun s hs => two s (by simp [hs]), two s (by simp), List.countP_cons]; split <;> omega

theorem weight_none (p : Seat → Bool) (others : List Seat) (zero : ∀ s ∈ others, s.votes = 0) :
    weight p others = 0 := by
  induction others with
  | nil => rfl
  | cons s rest ih => simp [weight, ih fun s hs => zero s (by simp [hs]), zero s (by simp)]

/-- The vote table of solution C. -/
structure OwnerTerm (T : Term) (owner : Seat) (trustees others : List Seat) (t : Nat) : Prop where
  seats   : T.seats = owner :: (trustees ++ others)
  quorum  : T.quorum = 2 * t - 1
  owner   : owner.votes = 2 * t - 1
  two     : ∀ s ∈ trustees, s.votes = 2
  zero    : ∀ s ∈ others, s.votes = 0

theorem owner_weight {T : Term} {owner : Seat} {trustees others : List Seat} {t : Nat}
    (table : OwnerTerm T owner trustees others t) (p : Seat → Bool) :
    weight p T.seats = (if p owner then 2 * t - 1 else 0) + 2 * trustees.countP p := by
  rw [table.seats, weight, weight_append, weight_trustees p _ table.two, weight_none p _ table.zero, table.owner]; omega

/-- D1. The owner alone can still do everything, as today. -/
theorem the_owner_acts_alone {T : Term} {owner : Seat} {trustees others : List Seat} {t : Nat}
    (table : OwnerTerm T owner trustees others t) (p : Seat → Bool) (h : p owner = true) :
    T.quorum ≤ weight p T.seats := by
  rw [owner_weight table, table.quorum]; simp [h]

/-- D2. Fewer than `t` trustees can do nothing without the owner. -/
theorem few_trustees_do_nothing {T : Term} {owner : Seat} {trustees others : List Seat} {t : Nat}
    (table : OwnerTerm T owner trustees others t) (p : Seat → Bool) (h : p owner = false)
    (few : trustees.countP p < t) : weight p T.seats < T.quorum := by
  rw [owner_weight table, table.quorum]; simp [h]; omega

/-- D3. `t` honest trustees replace the owner, plus one more for every compromised trustee. It works against a
    lost owner and against a thief with the owner's key, whatever that key signs, and for good. -/
theorem trustees_replace_the_owner {Real : Term → Prop} (hashed : Hashed Real) {E : List Vote}
    (real : ∀ v ∈ E, Real v.term) {T P : Term} {owner : Seat} {trustees others : List Seat} {t : Nat}
    (table : OwnerTerm T owner trustees others t) (bad : Seat → Bool)
    (okT : T.ok = true) (after : P.line = T.id :: T.line) (okP : P.ok = true)
    (enough : t + trustees.countP bad ≤ trustees.countP fun s => !bad s && approves E P s && supports E P s)
    (united : ∀ Q, Rival Real P Q → ∀ s ∈ T.seats, supports E Q s = true → bad s = true) :
    Settled Real E bad T P := by
  have pos := quorum_pos okT
  rw [table.quorum] at pos
  have a : trustees.countP (fun s => !bad s && approves E P s && supports E P s) ≤ trustees.countP (approves E P) :=
    List.countP_mono_left fun s _ hs => by simp only [Bool.and_eq_true] at hs; exact hs.1.2
  have b : trustees.countP (fun s => !bad s && approves E P s && supports E P s) ≤
      trustees.countP fun s => !bad s && supports E P s :=
    List.countP_mono_left fun s _ hs => by simp only [Bool.and_eq_true] at hs ⊢; exact ⟨hs.1.1, hs.2⟩
  refine the_heavier_side_decides hashed real bad okT after okP ?_ ?_ united
  · rw [owner_weight table, table.quorum]; omega
  · rw [owner_weight table, owner_weight table]; split <;> split <;> omega

/-! ## What a single admin can do -/

/-- One admin, one signature: remove the plain member `target`. -/
structure Act where
  id     : Nat
  signer : List Nat
  /-- The term the signer acted under. -/
  under  : Nat
  target : Nat
deriving DecidableEq

/-- Does something signed like this come from an admin? -/
def Term.admits (T : Term) (signer : List Nat) : Bool := T.seats.any fun s => s.admin && s.speaks signer

/-- Out of reach of a single signature: everybody the council lists. -/
def Term.protects (T : Term) (m : Nat) : Bool := T.seats.any fun s => s.who == m

/-- `T` ends the act: it takes it back by name, or its signer is no admin any more and `T` had not seen it. -/
def Term.cuts (T : Term) (a : Act) : Bool :=
  T.undo.contains a.id || (!T.admits a.signer && !T.seen.contains a.id)

/-- An act takes effect if its signer was an admin in the term it names, no term from then on protects its target,
    and no later term ends it. -/
def effective : List Term → Act → Bool
  | [], _ => false
  | T :: later, a =>
    if T.id = a.under then
      T.admits a.signer && !T.protects a.target && later.all fun N => !N.cuts a && !N.protects a.target
    else effective later a

/-- Is the plain member `m` removed? `terms` are the terms so far, oldest first. -/
def isOut (terms : List Term) (acts : List Act) (m : Nat) : Bool :=
  acts.any fun a => a.target == m && effective terms a

/-- E1. No single admin can touch anybody the council lists. -/
theorem the_council_is_out_of_reach (terms : List Term) (T : Term) (acts : List Act) (m : Nat)
    (safe : T.protects m = true) : isOut (terms ++ [T]) acts m = false := by
  have : ∀ a : Act, a.target = m → effective (terms ++ [T]) a = false := by
    intro a ha
    induction terms with
    | nil => simp [effective, ha, safe]
    | cons S rest ih =>
      rw [List.cons_append, effective]
      split
      · simp [ha, safe]
      · exact ih
  simp only [isOut, List.any_eq_false, Bool.and_eq_true, beq_iff_eq, not_and, Bool.not_eq_true]
  exact fun a _ ha => this a ha

/-- Once `N` has dropped the signer for good, an act that `N` had not seen, or takes back, has no effect. -/
theorem dropped_act_is_void (before after : List Term) (N : Term) (a : Act)
    (gone : ∀ T ∈ N :: after, T.admits a.signer = false) (unseen : a.id ∉ N.seen ∨ a.id ∈ N.undo) :
    effective (before ++ N :: after) a = false := by
  have cut : N.cuts a = true := by
    have := gone N (by simp)
    rcases unseen with h | h <;> simp [Term.cuts, this, h]
  induction before with
  | nil =>
    have : ∀ l : List Term, (∀ T ∈ l, T.admits a.signer = false) → effective l a = false := by
      intro l
      induction l with
      | nil => intro _; rfl
      | cons T l ih =>
        intro h
        rw [effective]
        split
        · simp [h T (by simp)]
        · exact ih fun U hU => h U (by simp [hU])
    exact this _ gone
  | cons S rest ih =>
    rw [List.cons_append, effective]
    split
    · simp [cut]
    · exact ih

/-- E2. Dropping an admin undoes the damage. `theirs` are the acts signed with the dropped keys: the members are
    exactly as if those keys had never signed anything the council had not seen or takes back. -/
theorem dropping_an_admin_undoes_the_damage (before after : List Term) (N : Term) (acts : List Act)
    (theirs : Act → Bool) (gone : ∀ T ∈ N :: after, ∀ a ∈ acts, theirs a = true → T.admits a.signer = false)
    (m : Nat) :
    isOut (before ++ N :: after) acts m =
      isOut (before ++ N :: after)
        (acts.filter fun a => !theirs a || (N.seen.contains a.id && !N.undo.contains a.id)) m := by
  rw [Bool.eq_iff_iff]
  simp only [isOut, List.any_eq_true, Bool.and_eq_true, beq_iff_eq, List.mem_filter]
  constructor
  · rintro ⟨a, ha, hm, he⟩
    refine ⟨a, ⟨ha, ?_⟩, hm, he⟩
    cases hx : theirs a with
    | false => rfl
    | true =>
      have void := dropped_act_is_void before after N a fun T hT => gone T hT a ha hx
      rw [he] at void
      have seen : a.id ∈ N.seen := Classical.byContradiction fun h => Bool.noConfusion (void (Or.inl h))
      have kept : a.id ∉ N.undo := fun h => Bool.noConfusion (void (Or.inr h))
      simp [seen, kept]
  · rintro ⟨a, ⟨ha, _⟩, h⟩; exact ⟨a, ha, h⟩

/-- E3. The keys of a former admin sign in vain, backdated or not. -/
theorem former_admins_are_powerless (before after : List Term) (N : Term) (acts late : List Act)
    (gone : ∀ a ∈ late, a.id ∉ N.seen ∧ ∀ T ∈ N :: after, T.admits a.signer = false) (m : Nat) :
    isOut (before ++ N :: after) (acts ++ late) m = isOut (before ++ N :: after) acts m := by
  have : isOut (before ++ N :: after) late m = false := by
    simp only [isOut, List.any_eq_false, Bool.and_eq_true, beq_iff_eq, not_and, Bool.not_eq_true]
    exact fun a ha _ => dropped_act_is_void before after N a (gone a ha).2 (Or.inl (gone a ha).1)
  simp only [isOut, List.any_append] at this ⊢
  rw [this, Bool.or_false]

/-- E4. Honest work outlives its author's time in office: an act the new term has seen and does not take back
    still counts, unless the new term protects its target. -/
theorem seen_acts_survive (terms : List Term) (N : Term) (a : Act) (h : effective terms a = true)
    (seen : a.id ∈ N.seen) (kept : a.id ∉ N.undo) (target : N.protects a.target = false) :
    effective (terms ++ [N]) a = true := by
  induction terms with
  | nil => cases h
  | cons T rest ih =>
    rw [effective] at h
    rw [List.cons_append, effective]
    split
    · next e =>
      simp only [e, ite_true, Bool.and_eq_true, List.all_eq_true] at h
      simp only [Bool.and_eq_true, List.all_eq_true, List.mem_append, List.mem_singleton]
      refine ⟨h.1, ?_⟩
      rintro M (hM | rfl)
      · exact h.2 M hM
      · simp [Term.cuts, seen, kept, target]
    · next e => rw [ite_eq_right e] at h; exact ih h

/-! ## Replays

The attacks from the document, run on the definitions above. Small numbers are people, 8 and up are puppets. Unless
a replay says otherwise, everybody has one key with the same number.
-/

section Replays

/-- An admin with one vote. -/
def one (m : Nat) (keys : List Nat := [m]) : Seat := { who := m, keys, votes := 1, admin := true }

/-- A term with one vote per admin and "more than half" as the quorum. -/
def equal (id : Nat) (before : List Nat) (seats : List Seat) (seen undo : List Nat := []) : Term :=
  { id, line := before, seats, quorum := seats.length / 2 + 1, seen, undo }

def votes (keys : List Nat) (P : Term) (depth : Nat := 1) : List Vote := keys.map fun k => ⟨[k], depth, P⟩

def people (T : Term) : List Nat := T.seats.map (·.who)

def root : Term := equal 100 [] [one 1, one 2, one 3]

/-- One compromised admin of three votes everybody else out: nothing happens. -/
example :
    let coup := equal 1 [100] [one 3]
    let stacked := equal 2 [100] [one 3, one 8, one 9]
    current (votes [3] coup ++ votes [3] stacked 9) root = root := by decide

/-- The founder is lost, compromised or unwilling: the other two go on with somebody new. -/
example :
    let P := equal 101 [100] [one 2, one 3, one 4]
    people (current (votes [2, 3] P) root) = [2, 3, 4] := by decide

/-- 1 and 2 drop 3; 3 answers with every rival it can think of, all with smaller ids. 3 stays out. -/
example :
    let P := equal 101 [100] [one 1, one 2]
    let answers := votes [3] (equal 1 [100] [one 3]) ++ votes [3] (equal 2 [100] [one 1, one 3]) 5 ++
      votes [3] (equal 3 [100] [one 2, one 3]) 6 ++ votes [3] (equal 4 [101, 100] [one 1, one 2, one 3]) 7
    current (votes [1, 2] P ++ answers) root = P := by decide

/-- 3's phone is stolen, 3 is not. 1 and 2 vote in a term that lists 3 with a new key: 3 keeps the seat, and the
    old key signs in vain. -/
example :
    let P := equal 101 [100] [one 1, one 2, one 3 [33]]
    let thief := votes [3] (equal 1 [100] [one 3]) 9 ++ votes [3] (equal 2 [101, 100] [one 3, one 8, one 9]) 9
    current (votes [1, 2] P ++ thief) root = P ∧
      people (current (votes [1, 2] P ++ thief ++ votes [2, 33] (equal 102 [101, 100] [one 2, one 3 [33]]) 2) root)
        = [2, 3] := by decide

/-- 1 wants `P`. 2 wanted the rival `R`, saw `P` and changed over. They build on `P` and drop 3, who is compromised
    and was silent so far. 3's late vote gives `R` its quorum, but not the support: 2 stands behind `P` by now. -/
example :
    let P := equal 102 [100] [one 1, one 2, one 3, one 4]
    let R := equal 101 [100] [one 1, one 2, one 3, one 5]
    let drop := equal 103 [102, 100] [one 1, one 2, one 4]
    let E := votes [2] R 1 ++ votes [1] P 1 ++ votes [2] P 2 ++ votes [1, 2, 4] drop 3
    certified (E ++ votes [3] R 9) root R = true ∧ current (E ++ votes [3] R 9) root = drop := by decide

/-- The same with two compromised admins of five, the most that five can bear. -/
example :
    let five := equal 100 [] [one 1, one 2, one 3, one 4, one 5]
    let P := equal 102 [100] [one 1, one 2, one 3, one 6]
    let R := equal 101 [100] [one 1, one 2, one 3, one 4, one 5, one 7]
    let E := votes [3] R 1 ++ votes [1, 2] P 1 ++ votes [3] P 2
    certified (E ++ votes [4, 5] R 9) five R = true ∧ current (E ++ votes [4, 5] R 9) five = P := by decide

theorem hashed_of_list (all : List Term) (h : ∀ P ∈ all, ∀ Q ∈ all,
    (P.id = Q.id → P = Q) ∧ (P.id ∈ Q.line → P.id :: P.line <:+ Q.line)) : Hashed (· ∈ all) :=
  ⟨fun P Q hP hQ => (h P hP Q hQ).1, fun P Q hP hQ => (h P hP Q hQ).2⟩

/-- The assumptions of C4 can be met together, here by the replay with three admins: `P` is settled there. -/
example :
    let P := equal 102 [100] [one 1, one 2, one 3, one 4]
    let R := equal 101 [100] [one 1, one 2, one 3, one 5]
    let drop := equal 103 [102, 100] [one 1, one 2, one 4]
    let E := votes [2] R 1 ++ votes [1] P 1 ++ votes [2] P 2 ++ votes [1, 2, 4] drop 3 ++ votes [3] R 9
    Settled (· ∈ [root, P, R, drop]) E (fun s => s.who == 3) root P := by
  intro P R drop E
  refine the_heavier_side_decides (hashed_of_list _ (by decide)) (by decide) _ (by decide) (by decide) (by decide)
    (by decide) (by decide) fun Q ⟨hQ, line, ne⟩ => ?_
  have : Q = R := by
    simp only [List.mem_cons, List.not_mem_nil, or_false] at hQ
    rcases hQ with rfl | rfl | rfl | rfl
    · exact absurd line (by decide)
    · exact absurd rfl ne
    · rfl
    · exact absurd line (by decide)
  subst this
  decide

/-- The limit of that: until the honest voters agree, the compromised 3 decides between the two terms they asked
    for, and can change its mind. -/
example :
    let P := equal 102 [100] [one 1, one 2, one 3, one 4]
    let R := equal 101 [100] [one 1, one 2, one 3, one 5]
    let E := votes [1, 3] P 1 ++ votes [2] R 1
    current E root = P ∧ current (E ++ votes [3] R 2) root = R ∧
      current (E ++ votes [3] R 2 ++ votes [3] P 3) root = P := by decide

/-- A vote cannot be taken back: 3 helped `P` to its quorum and would like to undo that. `P` stays. -/
example :
    let P := equal 102 [100] [one 1, one 2, one 3, one 4]
    current (votes [1, 3] P ++ votes [3] (equal 7 [100] [one 3]) 9) root = P := by decide

/-- A term that lists one key for two seats is no term, whoever votes for it. -/
example :
    let P := equal 101 [100] [one 1, one 2 [9], one 3 [9]]
    current (votes [1, 2, 3] P) root = root := by decide

/-- Why the pin matters. The founder alone voted in the first council and was replaced later. Whoever finds the
    old phone can rewrite that first step for a device that still starts at the founding term, and cannot for a
    device that has moved its pin on. -/
example :
    let founding := equal 50 [] [one 1]
    let first := equal 60 [50] [one 1, one 2, one 3]
    let second := equal 61 [60, 50] [one 2, one 3, one 4]
    let E := votes [1] first ++ votes [2, 3] second 2
    let thief := votes [1] (equal 99 [50] [one 9]) 9
    current E founding = second ∧
      people (current (E ++ thief) founding) = [9] ∧ current (E ++ thief) first = second := by decide

/-- 3 is compromised and removes the members 5, 6 and 7. The others drop 3 and take that back; whatever 3 signs
    afterwards does nothing. A removal by 2 from the same days stands. -/
example :
    let acts : List Act := [⟨1, [3], 100, 5⟩, ⟨2, [3], 100, 6⟩, ⟨3, [3], 100, 7⟩, ⟨4, [2], 100, 8⟩]
    let late : List Act := [⟨5, [3], 100, 5⟩, ⟨6, [3], 101, 1⟩, ⟨7, [3], 101, 6⟩]
    let drop := equal 101 [100] [one 1, one 2] (seen := [1, 2, 3, 4]) (undo := [1, 2, 3])
    [5, 6, 7, 8].map (isOut [root] acts) = [true, true, true, true] ∧
      [1, 5, 6, 7, 8].map (isOut [root, drop] (acts ++ late)) = [false, false, false, false, true] := by decide

/-- The vote table of solution C, for two trustees who overrule the owner together. -/
def owned (id : Nat) (before : List Nat) (owner : Nat) (trustees : List Seat) (admins : List Nat := []) : Term :=
  { id, line := before, quorum := 3, seen := [], undo := [],
    seats := { who := owner, keys := [owner], votes := 3, admin := true } ::
      (trustees ++ admins.map fun m => { who := m, keys := [m], votes := 0, admin := true }) }

def trustee (m : Nat) (keys : List Nat := [m]) : Seat := { who := m, keys, votes := 2, admin := false }

/-- One admin acts against another admin, against a trustee, and against a plain member. -/
example :
    let T := owned 100 [] 1 [trustee 2, trustee 3, trustee 4] [5, 6]
    [6, 2, 7].map (isOut [T] [⟨1, [5], 100, 6⟩, ⟨2, [5], 100, 2⟩, ⟨3, [5], 100, 7⟩]) = [false, false, true] := by
  decide

/-- A thief with the owner's key votes in a term that lists its own phones 9 and 11 as those of the trustees 2 and 3,
    and votes with them for a second one, full of puppets. Trustee 2 even fell for the first. Then two of the three
    trustees vote for a new owner on the same old term, and win. One trustee alone does not. -/
example :
    let start := owned 100 [] 1 [trustee 2, trustee 3, trustee 4]
    let taken := owned 1 [100] 1 [trustee 2 [9], trustee 3 [11], trustee 8]
    let puppets := votes [1, 2] taken 1 ++ votes [9, 11, 1] (owned 2 [1, 100] 9 [trustee 8, trustee 10]) 5
    let rescue := owned 200 [100] 2 [trustee 3, trustee 4, trustee 5]
    people (current puppets start) = [9, 8, 10] ∧
      people (current (puppets ++ votes [2] rescue 6) start) = [9, 8, 10] ∧
      current (puppets ++ votes [2, 3] rescue 6) start = rescue := by decide

end Replays

end Council

#print axioms Council.same_votes_same_council
#print axioms Council.never_without_admins
#print axioms Council.a_minority_cannot_take_over
#print axioms Council.an_admin_stays
#print axioms Council.the_heavier_side_decides
#print axioms Council.a_quorum_can_replace_anyone
#print axioms Council.a_quorum_always_moves_on
#print axioms Council.settled_at_once
#print axioms Council.settled_stays
#print axioms Council.settled_history_stays
#print axioms Council.the_pin_can_move_forward
#print axioms Council.former_seats_are_powerless
#print axioms Council.the_owner_acts_alone
#print axioms Council.few_trustees_do_nothing
#print axioms Council.trustees_replace_the_owner
#print axioms Council.the_council_is_out_of_reach
#print axioms Council.dropping_an_admin_undoes_the_damage
#print axioms Council.former_admins_are_powerless
#print axioms Council.seen_acts_survive
