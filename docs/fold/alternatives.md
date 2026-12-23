# Admins without an irrevocable owner

Status: **proposal**, December 2026. Nothing here is built. The app still uses the fold described in
[`global events.md`](../global%20events.md).

This document looks for a better way to decide who runs a network. It covers what goes wrong with the current fold,
three alternatives, the properties each of them has to have, and the proofs that it does.

| File | What it holds |
|---|---|
| [`proofs/Limits.lean`](proofs/Limits.lean) | What no fold can do (§3) |
| [`proofs/Ranked.lean`](proofs/Ranked.lean) | Solution A, and everything below the council in solutions B and C |
| [`proofs/Council.lean`](proofs/Council.lean) | Solutions B and C |
| [`current-fold-weaknesses.patch`](current-fold-weaknesses.patch) | Tests that show the weaknesses listed in §2 |

The proofs are checked by Lean 4. §11 says how to run them and what they leave out.

Two words are used throughout. A key is **lost** when nobody can sign with it any more. It is **compromised** when
somebody else can: a stolen phone, a leaked recovery key, or an admin who turned against the others. Whoever holds a
compromised key is called the thief.

## 1. Short answer

Today one signature is enough to remove an admin. Under that rule nobody can tell who is right when two admins remove
each other, so somebody has to be exempt, and that is the owner. A cleverer fold does not help: §3 proves that with
single signatures no fold can both protect honest admins and get rid of compromised ones. The way out is to ask for
more than one signature, but only for changes to the admin list.

**Recommended: solution B, a council.** The admins hold seats, and changing the seats takes more than half of the
votes. A vote is an ordinary stored event, so nobody has to be online at the same time, and no clock or server is
involved. The others can vote out a lost admin and a compromised one, and the founder is no exception. Daily work
stays as it is: one admin alone can still remove a plain member.

**For networks with one or two admins: solution C, an owner with trustees.** It is the same algorithm with other
numbers. The owner keeps acting alone, and two of three trustees together can replace the owner. Trustees can be
plain members.

**Solution A, ranked admins,** needs no votes and is the smallest change. It helps when the owner's key is lost, but
not when it is stolen.

| | Owner's key lost | Owner's key stolen | Price |
|---|---|---|---|
| Today | stuck for good | thief cannot be removed | – |
| A. Ranked admins | next in rank carries on | thief cannot be removed | ranks are fixed in advance |
| B. Council | the others replace it | the others replace it | changes to the admin list need several people; at least three admins |
| C. Owner with trustees | trustees replace it | trustees replace it, if they act in time (§7.5) and their votes get through (§7.8) | the thief rules until they do |

**The current fold also has weaknesses that go beyond the owner** (§2). Tests show that a removed admin can undo its own
removal, that a former owner's key can take the network back after a handover, and that one event from an outsider can
stop the control room. Four repairs should fix about half of them right away, and every solution needs these repairs
anyway (§5). The rest are duels between single signatures and need one of the solutions.

No algorithm helps a founder who never appointed anybody. The app should ask every founder early on to name others.

## 2. What is wrong today

### 2.1 The owner

The founder's account is the owner. The only way to pass the slot on is for the owner to leave and name a successor.

- If the owner's keys are lost, the slot is stuck. The admins can go on, but any one of them can then remove all the
  others, and nobody can undo that (row 10 below).
- If the owner's key is compromised, the thief holds the one account that nobody can remove.

### 2.2 What else goes wrong

Every row is a test in [`current-fold-weaknesses.patch`](current-fold-weaknesses.patch). Rows 1 to 10 use the real
fold, projector, `ingest` and crypto with stores in memory, and ran on 40 fresh networks each. Rows 11 and 12 call the
room fold directly, once each. The result was the same every time.

| # | Who | Signs | Result | Why |
|---|---|---|---|---|
| 1 | An admin whose device was just removed | An earlier-dated `RemoveAccount` of the remover | The admin is back, the remover is out | The forged removal sorts first, and removing an account leaves no seal (`GlobalFold.kt:206`) |
| 2 | One compromised admin against the two that removed it | The same, for both | It beats both | As row 1 |
| 3 | A removed admin | Earlier-dated bans of the remover and of everybody else | All of them are banned. Only the owner's devices are out of reach | The restart loop swings and keeps the walk with the most removals, here the attacker's (`GlobalFold.kt:121`) |
| 4 | An admin that the *owner* removed, if it had ever written an event | An earlier-dated `GrantAdmin` for an account it controls (a puppet) | The puppet is an admin | No seal, as in row 1 |
| 5 | The former owner's old key, after a handover | A second, earlier-dated handover | A puppet owns the network, the real successor does not | The first handover in order wins, and the signer picks the time |
| 6 | Nobody. An honest removal of an account that had ever written an event | – | The loop swings. The removed account can then add a device that counts as active | The second walk skips the removed account's devices. Its old events lose their author, and everything built on them is pending, the removal included |
| 7 | An outsider | One `AddDevice` for the founder's account, dated first | All honest events are pending, and the owner cannot write any more | The first self-signed device of that account is taken for the founder's, without checking the account key (`GlobalEventProjector.kt:617`) |
| 8 | An outsider | A root of its own with more events below it than the real one | The outsider is the owner | The root is chosen by counting descendants (`GlobalEventProjector.kt:562`) |
| 9 | An admin | Two events with the same id | Two devices that hold the same ids disagree for good | The author picks the id, and the first event to arrive stays |
| 10 | One admin, while the owner is out of reach | Removals of all the others | It is the only admin | By design: only the owner could repair it |
| 11 | A former room owner | An earlier-dated handover | A puppet owns the room | As row 5 |
| 12 | A banned room admin | Earlier-dated bans of the two admins that banned it, and of a bystander | All three are banned, it stays an admin | As row 3 |

The outsider in rows 7 and 8 needs one member's device to deliver the events, because routers drop packets from unknown
devices. Any member will do: nothing compares the author of an event with the device that delivers it.

Row 6 needs no attacker. Every device publishes a new signed prekey about once a month, so nearly every account has
written an event.

### 2.3 Why the loop swings

The restart loop looks for a set of removals that agrees with itself. When two removals void each other, there are two
such sets, one per winner. With three in a circle there is none (`two_that_cut_each_other`, `three_in_a_circle`). So
the loop needs a tie-break, and "most removals wins" favors whoever signs the most removals.

## 3. What no fold can do

**One signature cannot settle a duel.** Anna signs "remove Ben" and Ben signs "remove Anna". In one world Ben's phone
is stolen, in the other Anna's. The stored events can be exactly the same in both, times and order included, because
a thief is free to choose those. A fold sees only the events, so it gives the same answer in both worlds. It therefore
cannot promise both of these (`no_fold_settles_a_duel`):

- An admin stays if only compromised keys want it gone.
- A compromised admin is gone once an honest one has removed it.

Every design gives something up here. Today's fold gives up the first promise and exempts the owner. Solution A keeps
both, but only downwards in rank. Solutions B and C ask for more signatures.

**How many admins it takes.** To stand `c` compromised admins (one or more) and `l` lost ones at the same time, a
network needs at least `2c + l + 1` admins, whatever its rules (`too_few_admins`). The argument is the same: with
fewer, two camps of at most `c` admins accuse each other while everybody else is silent, and no fold can tell which
camp is honest. That many are also enough, with the rule "out once `c + 1` admins ask for it" (`enough_admins`). One
compromised admin therefore takes three admins, one compromised and one lost take four, and two compromised take five.

## 4. What a fold has to guarantee

These seven properties are what "correct" means in this document. The names refer to theorems in the proof files.

| Property | Today | A. Ranked | B. Council | C. Trustees |
|---|---|---|---|---|
| **Same events, same result**, in whatever order they arrive | only with honest ids (row 9) | `same_events_same_result` | `same_votes_same_council` | as B |
| **One reading**: no loop, no guess | no | `one_reading` | a direct count, then `one_reading` below the council | as B |
| **Never without admins** | only the owner is safe | `the_top_is_irrevocable` | `never_without_admins` | as B |
| **No takeover** by compromised keys | no (rows 1–5) | only from below: `no_influence_upward` | `a_minority_cannot_take_over` | trustees below the threshold: `few_trustees_do_nothing` |
| **Always repairable** by the honest rest | not without the owner | only from above: `senior_removes_junior` | `a_quorum_can_replace_anyone` | `trustees_replace_the_owner` |
| **Settled stays settled**, also against earlier-dated events | no (rows 1–5) | against anybody of the same rank or below: `removal_lasts` | `settled_history_stays`, `former_seats_are_powerless` | as B |
| **Damage can be undone** | in part | a removal voids what it has not seen | `dropping_an_admin_undoes_the_damage` | as B |

## 5. Four repairs that every solution needs

The solutions build on these. On their own they should already fix rows 4 and 6 to 9 of §2, but none of them has been
built or tested yet.

1. **An event's id is the hash of its content.** Today `MessageId` is a random UUID (`DefaultDagEngine.kt:114`). With a
   hash, one id means one event, and an event fixes everything it builds on. The id should grow from 16 to 32 bytes:
   16 bytes give only 64 bits of security against somebody who prepares two events with the same id.
2. **The starting point comes with the invitation, not from a count.** The sponsor's reply (`Intro`) names it, and so
   does the reply to a device that recovers its account.
3. **Whether an event is genuine depends only on the events it builds on, never on who counts at the moment.** Two
   questions have to be kept apart: "who signed this?" and "does it count?". A removal may change the second answer,
   never the first. The founder's first device must also carry the signature of the account key.
4. **Removing an account seals, like removing a device does.** What the removal has not seen is void.

Rows 1, 2, 3 and 5 are duels between two signatures and need one of the solutions below.

## 6. Solution A: ranked admins

A line of succession. Everybody has a rank, and removals only work downwards.

### Rules

1. The founder has rank 0. An appointment gives a rank below the appointer's own, that is, a larger number.
2. Every event names the appointment it is signed under, and has the rank that this appointment gives.
3. An event counts if its appointment counts and no removal voids it. A removal can void an event only if it has a
   higher rank and counts itself.
4. A removal of an admin voids what that admin signed and the removal has not seen, and what the removal names.
   Events signed under a newer appointment are not affected, so somebody can be appointed again.
5. Members and their devices rank below all admins (§7.7).

```
for e in events, by rank 0, 1, 2, ...:
    counts(e) = counts(appointment(e)) and
                no r with rank(r) < rank(e), counts(r) and voids(r, e)
```

Whether an event counts depends only on events of a higher rank. One pass by rank is enough, and nothing can swing.

### Properties and proofs

- **`one_reading`**: exactly one reading of the events follows the rules. *Proof:* take two readings and compare them
  rank by rank. If they agree on everything above rank `k`, they agree on rank `k`, because the rule for such an event
  mentions only higher ranks.
- **`same_events_same_result`**: the order of arrival does not matter. *Proof:* the rules do not mention it, and there
  is only one reading.
- **`no_influence_upward`**: nothing signed at rank `k` or below changes whether an event of rank `k` or above counts,
  earlier-dated or not. *Proof:* the rule for such an event never looks at rank `k` or below.
- **`removal_lasts`** and **`senior_removes_junior`**: a removal that counts keeps its effect, however the removed admin
  or anybody else of the remover's rank or below answers. *Proof:* by the previous property the removal still counts.
- **`post_is_safe_from_below`**: admins lose their post only to somebody above them. Two admins of the same rank cannot
  touch each other.
- **`the_top_is_irrevocable`**: nothing outranks rank 0, so nothing ever voids what it signs.

### Price

- The last property is also the limit. With a stolen founder's key everything is lost, as it is today (last replay in
  the file).
- When the founder is lost, the highest remaining rank takes over the role, and becomes irrevocable in practice.
- A compromised senior beats all honest juniors.

Solution A moves the problem one rank down instead of removing it. Its rule is still worth having: below the council,
solutions B and C use it (§7.7).

## 7. Solution B: a council

### 7.1 By example

Anna, Ben and Cleo are the admins. The control room holds **term 1**: three seats with one vote each, and two votes
are needed for the next term.

Cleo's phone is stolen. Anna proposes term 2. It follows term 1, keeps the three seats, and lists the key of Cleo's new
phone instead of the old one. Ben is offline and votes two days later. From then on, every device that holds both votes
is in term 2. The thief can propose terms as well, dated however it likes, but has only one of the two votes that
term 1 asks for:

```
term 1 ──┬── term 2     Anna, Ben, Cleo's new phone     2 votes: Anna, Ben     in force
         └── term 2'    the thief's own accounts        1 vote: the old phone  never enough
```

If Cleo had turned against the others, term 2 would simply leave Cleo out.

### 7.2 Rules

**A term** is an event that holds:

- the id of the term it replaces
- the seats: for each person the keys, the number of votes, and whether the person is an admin
- the quorum: how many votes the *next* term needs, by default more than half
- what it takes back: acts of single admins, and devices of people with a seat, such as a stolen phone

A term is valid if it has an admin, its quorum can be reached, and no person and no key is listed twice.

**A vote** is an event that names a term. Proposing a term counts as a vote for it. A device writes each vote on top of
its earlier ones.

**The term in force** follows from the stored votes:

```
T = the pinned term                                              (§7.5)
repeat:
    C = valid terms that replace T, and for which T's seats approve with T's quorum
    if C is empty: T is in force
    T = the term in C with the most support, and among equals the one with the smaller id

a seat approves P  if any of its votes was for P
a seat supports P  if its newest vote is for P, or for a later term built on P
```

Finding the newest vote takes no clock. It is the one with the longest chain of events below it, and because votes build
on each other, a device's later vote always has a longer chain than its earlier ones.

**A single admin** can remove a plain member or one of a plain member's devices. The act names the term it is made
under. It counts if

- its signer is an admin in that term,
- its target has no seat, neither in that term nor in a later one,
- no later term takes it back, and
- every later term that no longer lists the signer as an admin had already seen the act.

Two of these choices deserve a reason:

- **Approval lasts, support follows the newest vote.** If approval could be withdrawn, a compromised seat could topple
  a term that it had helped to elect. If old votes kept counting as support, a compromised seat could wait: once an
  honest voter has changed from proposal R to proposal P, the thief adds its vote to R much later, and the council
  falls back to R, past every term voted in since. With the rule above, the changed vote no longer supports R.
- **Support counts later terms too.** The votes for term 3 also hold term 2 in place. Otherwise a late vote could swap
  term 2 for a rival after everybody had moved on.

### 7.3 Who speaks for a seat

A seat lists keys: the person's devices, and normally the recovery key. An event speaks for the seat if it is signed

- with one of these keys, or
- by a device that one of these keys brought in for the same person, directly or through further devices.

So an admin can move to a new phone without a vote. The old phone keeps speaking for the seat until a new term leaves it
out, so the app should propose that at the next occasion. Three points matter for safety:

- **The chain comes from the vote's own history** (repair 3 in §5), so nothing that arrives later changes it. Inviting
  another person does not make you speak for them, because the chain stays within one account.
- **Votes on replacing term T are judged by the keys that T lists**, not by the lists in newer terms. Otherwise a thief
  could write a term that lists the thief's phone as Anna's, and then vote as Anna.
- **One stolen device compromises the whole seat**, until a new term lists fresh keys for the same person. The person
  keeps the seat, and the old keys are out.

People with a seat cannot leave the network with one signature either, or a stolen phone could do it for them. They
ask for a term without their seat first.

### 7.4 Properties and proofs

The proofs assume that signatures cannot be forged and that ids are hashes. `bad` marks the seats for which somebody
else can sign. A bad seat may sign anything, date it freely, and show different votes to different people.

**Same votes, same council** (`same_votes_same_council`). Two devices that hold the same votes have the same term in
force, whatever order the votes arrived in. *Proof:* approval, support and ids depend only on the set of votes, so both
devices choose the same next term at every step. A choice is never open, because two different terms never share an id.

**Never without admins** (`never_without_admins`). Every term in force has an admin and a quorum that can be reached.
*Proof:* the starting term is valid, and only valid terms can follow.

**A minority cannot take over** (`a_minority_cannot_take_over`, `an_admin_stays`). Take any condition that holds for the
starting term, that every honest voter checks before voting, and that includes "the bad seats have fewer votes than the
quorum". It holds for the term in force, whatever the bad seats sign. For example: "Anna has a seat". *Proof:* one step
at a time. If the condition holds for term T, the bad seats alone cannot reach T's quorum. So the next term has the vote
of an honest seat, whose holder checked the condition.

**The heavier side decides** (`the_heavier_side_decides`, `a_quorum_can_replace_anyone`). P replaces T, for good, if P
has T's quorum, the honest seats that support P outweigh the bad seats, and no honest seat supports a rival. *Proof:*
only bad seats support a rival, so its support is at most their weight, and P has more. In particular, when the bad
seats have no quorum of their own, any honest quorum that agrees can replace anybody, the founder included, without
that person's help.

**A quorum always moves on** (`a_quorum_always_moves_on`). If honest voters split over two proposals and one of them
reaches the quorum, the council moves on, and only ever to a term that an honest seat voted for. Nothing gets stuck.

**Settled stays settled** (`settled_at_once`, `settled_stays`, `settled_history_stays`). P is *settled* if no rival can
win any more, whatever the bad seats sign: a rival cannot reach the quorum even with all of them, or the honest support
for P outweighs everything the rival could still get.

- If no honest voter ever voted for a rival, and the bad seats have no quorum of their own, P is settled as soon as it
  has its quorum.
- After a split, P is settled once the conditions of "the heavier side decides" hold.
- A settled term stays, as long as honest voters only build on it. *Proof:* their newest votes are for P or something
  built on P, so the honest support for P does not shrink. A rival gains no honest vote, because one vote cannot back
  both sides: a term fixes every term before it. So the rival stays below the limit.
- Step by step, the same holds for the whole history up to the term in force.

**The pin can move** (`the_pin_can_move_forward`). Starting from any later term that is on the way to the one in force
gives the same result. *Proof:* the fold from the old pin passes through that term, and does the same from there on.

**Former seats are powerless** (`former_seats_are_powerless`). Keys that speak for no seat from the pin on change
nothing, however many they are and whatever they sign. *Proof:* every count runs over the seats of such a term.

For what single admins do:

- **`the_council_is_out_of_reach`**: no single admin can remove anybody who has a seat.
- **`dropping_an_admin_undoes_the_damage`**: once a term drops an admin for good, the members are exactly as if the
  dropped keys had never signed anything that the term had not seen or takes back.
- **`former_admins_are_powerless`**: whatever those keys sign afterwards changes nothing, earlier-dated or not.
- **`seen_acts_survive`**: what the term had seen and does not take back stays, unless its target got a seat.

### 7.5 The pin

Every device keeps a **pin**, the term where its fold starts. New members get the pin of their sponsor, and a device
that recovers its account gets the pin of the member that answers. Both already trust that member today to show them
the right network. The pinned term fixes all terms before it, so acts made under older terms can still be judged.

The pin is needed because early terms have few seats. The very first has one, and the founder alone voted in the
second. If the founder's old phone turns up years later, a fold that starts at the first term would accept a new second
term signed by that one key, and drop everything since. With a later pin the key is powerless. A replay shows both
cases.

A device moves its pin to a later term once that term has been on the way to the term in force for a set time. The time
is counted on the device's own clock, and only over days on which it had contact with others. Moving the pin changes
nothing by itself. The time is a value to choose; 30 days would be a starting point.

The price is that a device does not go back past its pin. If a term is replaced by a rival after some devices have
moved past it, these devices stay on the old line until somebody sets their pin by hand, for example by scanning
another member's code. Settled terms are never replaced, so this takes one of three things: honest voters who had not
agreed by then, more compromised votes than the council can stand, or trustees who act too late in solution C.

Every device should therefore show each change of the council to its user. That is how a theft gets noticed in time.

### 7.6 How many admins

With one vote per seat and "more than half" as the quorum:

| Seats | Votes needed | No takeover with up to | Still repairable with up to |
|---|---|---|---|
| 1 | 1 | 0 compromised | 0 lost or compromised |
| 2 | 2 | 1 compromised | 0 lost or compromised |
| 3 | 2 | 1 compromised | 1 lost or compromised |
| 4 | 3 | 2 compromised | 1 lost or compromised |
| 5 | 3 | 2 compromised | 2 lost or compromised |
| 7 | 4 | 3 compromised | 3 lost or compromised |

With `n` seats and quorum `q`, a takeover needs `q` compromised seats, and a repair needs `q` honest seats that are not
lost. An odd number of seats is the better choice. With two seats, one lost admin freezes the admin list, although
daily work goes on. That is why solution C exists.

### 7.7 Below the council

Members, their devices and their keys are folded in one pass by rank, with the rules of solution A. Nobody assigns
these ranks. They follow from how a key came in:

| Rank | Events | Voided by |
|---|---|---|
| 0 | the terms in force | nothing, the votes decide |
| 1 | acts of single admins | a later term (§7.2) |
| 2 | everything else that people sign under a term that lists them | a term or an admin that removes the signer |
| 3, 4, … | everything signed under an invitation or an added device: one more than that event | the same, or a removal signed further up in the same account |

- Every event names the event that brought in its signer's key: an invitation, an added device, or a term. The author
  chooses this, so nobody else can move an honest device under an introduction of their own.
- People with a seat sign under the term that lists them. Otherwise a single admin could hurt them indirectly, by
  removing the member who once invited them.
- An account's recovery key ranks right above the devices of that account.
- A removal voids what it has not seen, and what it names.
- A removal by an equal, such as one of your phones removing the other, still ends the use of that device: nobody
  encrypts to it any more. But it voids nothing that the device signed. So two devices of one person cannot void each
  other's events, and nothing is left that could swing.

For a stolen phone this means: remove it with the recovery key, or ask an admin. If its owner has a seat, a new term is
needed.

New members invited by a thief go the same way. When an admin removes the thief's account, invitations that the removal
has not seen are void, and it can name the others.

### 7.8 Getting terms and votes through

A vote only helps once it arrives. Today a router drops everything that comes from a removed device, and nobody sends to
such a device any more. A thief with the owner's key could use that in solution C: vote the trustees out, remove them
from the network, and their votes would never reach anybody.

Terms and votes therefore need an exception. Every device accepts them from, and sends them to, all devices that speak
for a seat in any term since its pin, removed or not. This is safe, because a vote is judged by its signature and by the
term it replaces, not by who delivers it. Everything else stays closed to removed devices. Because a ban also deletes
the encrypted sessions, the exception needs a path that works without one, like the recovery request does today. And the
app has to let people vote who have just been removed.

### 7.9 Price and limits

- **Changes to the admin list need several people.** With offline members that can take days.
- **Until the vote is through, a compromised admin can remove plain members and invite new ones.** The new term takes
  back the removals that it names or has not seen. But removed members need fresh sessions, because a ban makes every
  device forget theirs ([`e2ee.md`](../e2ee.md), "Bans and keys"). And whatever the thief has read stays read.
- **While honest voters are split, a compromised seat decides between their proposals**, and can change its mind. It
  can never bring in a term that no honest voter voted for. The split ends when the honest voters agree. The app should
  show rival proposals side by side and suggest the one with more votes.
- **Acts made under a term that loses to a rival are void** and have to be repeated.
- **An open proposal stays open until another term wins.** To clear old ones, the council can vote in a new term with
  the same seats.
- **Honest voters must not approve a term that gives compromised keys a quorum.** The app should show what a proposal
  changes, new keys included.
- **Beyond the numbers in §7.6 nothing helps.** That is the limit from §3, not a weakness of this algorithm.

## 8. Solution C: an owner with trustees

The algorithm is the one from §7. Only the votes differ. For a chosen number `t`:

| Seat | Votes | Admin |
|---|---|---|
| Owner | `2t − 1` | yes |
| Trustee | 2 | as the owner likes |
| Further admins | 0 | yes |

The quorum is `2t − 1`. A typical choice is three trustees with `t = 2`: the owner has 3 votes, each trustee 2, and 3
are needed. So the owner is enough alone, one trustee is not, and two trustees outvote the owner by 4 to 3.

### Properties and proofs

Everything in §7.4 holds here too, and in addition:

- **`the_owner_acts_alone`**: the owner reaches the quorum without anybody's help, so daily life does not change.
- **`few_trustees_do_nothing`**: fewer than `t` trustees cannot change anything without the owner.
- **`trustees_replace_the_owner`**: `t` honest trustees who agree replace the owner for good, whether the key is lost or
  stolen and whatever it signs. Every compromised trustee takes one more honest one. *Proof:* `t` trustees have `2t`
  votes and the owner's key has `2t − 1`, so the trustees are the heavier side. A compromised trustee adds 2 votes to
  the thief, and one more honest trustee adds 2 on the other side.

It does not help a thief to throw the trustees out first. The rescue replaces the last honest term, and there the
trustees still have their votes. But the votes have to arrive, so this solution depends on the exception in §7.8.

With `t = 2`, three trustees can stand a stolen owner's key and one lost trustee at the same time. A stolen owner's key
together with a compromised trustee takes four trustees.

### Price

- With the owner's key a thief rules until the trustees act. They have to act before the devices move their pins past
  the last honest term (§7.5). That time is the real protection in this solution.
- `t` trustees who conspire can depose the owner. The owner should choose people who would not do that together.
- A term sets its own votes, so a network can start with solution C and move to equal votes later by voting in such a
  term.

## 9. Comparison by situation

| Situation | Today | A. Ranked | B. Council | C. Trustees |
|---|---|---|---|---|
| The founder loses all keys | the slot is stuck | the next rank carries on, rank 0 stays empty | the others vote in a term without the founder | `t` trustees vote in a new owner |
| The founder's key is stolen | the thief cannot be removed | the thief cannot be removed | one seat of several; it gets voted out | the thief rules until `t` trustees act |
| One admin is compromised | can beat the other admins (§2) | can remove everybody below; a senior undoes that | can remove plain members until voted out; the new term undoes that | as B, and the owner alone can drop it |
| A removed admin signs earlier-dated events | wins (rows 1–4) | no effect | no effect | no effect |
| An old phone of a former owner turns up | takes the network back (row 5) | is still rank 0 | no effect once the pin has moved past the founder's term | as B |
| Two honest admins fight | both can fall | the senior wins | nothing changes without a majority | the owner decides |
| Nobody else is online | one signature is enough | one signature is enough | daily work: yes; admin list: wait for the votes | the owner: yes |

## 10. Objections and other ideas

[`global events.md`](../global%20events.md) §11 rejects several ideas that come close to this proposal. The reasons
given there, in short, still hold for those ideas. They do not apply here:

- **Co-signatures need members online, and their times cannot be trusted.** Votes are stored events without a time
  window. They may arrive days apart and in any order.
- **Consensus is heavy and conflicts with offline use.** Nobody has to agree on an order. Each device counts the votes
  it holds, and devices with the same votes get the same result. What consensus would add is that a result never
  changes. Here that holds under the conditions of "settled stays settled", and not during an open split.
- **Leases and dead-man's switches need a trusted clock.** The fold reads no clock. The pin uses the device's own
  clock, only to decide when to stop looking back.
- **Two signatures fail for people with one device.** Adding a device still takes one signature. Only the admin list
  takes several, and those come from different people.
- **If admins can remove the owner, a compromised group can lock the owner out.** True with one signature each. With
  votes, a group below the quorum cannot, and a group above it is beyond what any fold can stand (§3).

Other ideas that were considered:

- **Let a majority of today's admins remove the owner.** One admin can appoint as many admins as it likes, and so make
  its own majority. Votes mean something only if the list of voters itself changes only by votes.
- **Let the first removal win, or void both.** Both rules let the attacker survive, and §3 shows that no rule for single
  signatures solves this.
- **Split the owner's recovery key among friends.** That solves only the loss. Whoever collects the parts holds the
  whole irrevocable key, and a part cannot be taken back.
- **A trusted server that fixes the order of events.** It would work, but YapYap has no servers that others depend on.

## 11. What is proven, and what is not

Check the proofs with Lean 4. No library is needed, and each file takes about a second:

```
cd docs/fold/proofs
lean Limits.lean
lean Ranked.lean
lean Council.lean
```

Lean prints an error if a proof is wrong. The listed `propext`, `Classical.choice` and `Quot.sound` are Lean's standard
axioms; `sorryAx` in that list would mean a gap. The files were checked with Lean 4.37.1. Rocq is not needed: it would
only repeat the same proofs.

`Ranked.lean` and `Council.lean` also replay the attacks from this document on small examples. One of them checks that
the assumptions of "the heavier side decides" can all hold at once, so that the theorem is not true for empty reasons.
As a test of the tests, 13 rules of the two algorithms were broken on purpose, one at a time, and each time at least one
replay failed.

Not covered by the proofs:

- **The code.** The theorems are about the rules in the Lean files. A Kotlin version needs its own tests: the replays as
  unit tests, the properties of §4 as checks in the fold fuzzers.
- **Cryptography.** Signatures and hashes are assumed to be safe.
- **Delivery.** The theorems compare devices that hold the same events. Getting them there is the job of the sync, with
  the exception in §7.8.
- **Who signed what.** The model is given the chain of keys behind each event (§7.3). Working it out is up to the code.
- **The ranks in §7.7.** The theorems hold for any ranks. That these ranks fit all event types is argued here, not
  proven.
- **The behavior of people**, and the waiting time of the pin.

To see the weaknesses of §2 in the current code, apply the test patch, and take it back afterwards:

```
git apply docs/fold/current-fold-weaknesses.patch
./gradlew :core:jvmTest --tests "*FoldWeaknessesTest"
git apply -R docs/fold/current-fold-weaknesses.patch
```

Each of these tests asserts the *bad* outcome, so they pass today and should fail once the fold is repaired.

## 12. What would change in YapYap

Suggested order: the four repairs, then the council with both vote tables, then the GUI, then rooms.

| Where | Change |
|---|---|
| `protocol/envelopes/GlobalEventPayload.kt` | New events for a term and a vote. `GrantAdmin`, `RemoveAdmin` and the successor in `RemoveAccount` go |
| `MessageId`, `orchestrator/dag/DefaultDagEngine.kt` | Ids become content hashes of 32 bytes, on the wire and in the database |
| `protocol/envelopes/BootstrapHeader.kt` (`Intro`) | Carries the pin |
| `orchestrator/fold/global/GlobalFold.kt` | The restart loop, the pair rules and the owner checks go. The count of the votes and one pass by rank replace them |
| `orchestrator/fold/global/GlobalEventProjector.kt` | The start comes from the pin instead of `resolveGenesis` and `genesisSelfIntroKey`. The pin is stored on the device |
| `routing/inbound/InboundEnvelopeProcessor.kt` and the fan-out | The exception for terms and votes (§7.8) |
| `orchestrator/runtime/admin/` | Propose a term, vote, list open proposals. `OwnerIrrevocable` goes |
| GUI | Who has a seat, open proposals and what they change, a notice for every change of the council |
| `docs/global events.md` §2, §3, §6.2, §11 and `docs/gui-api.md` | Rewritten in the same change |

There is no migration in this plan, because the format is still pre-release: a test network would be set up again.

**Rooms and spaces** have the same owner slot, and at least the weaknesses in rows 11 and 12. The same functions work
there, with the room's admins as seats and the room's first event as the start.

## 13. Open questions

1. **Which votes should a new network start with?** Suggestion: the founder alone, then solution C as soon as there are
   three trustees, then equal votes once there are three or more admins.
2. **How long should a device wait before it moves its pin?** Longer gives trustees more time to act. Shorter closes the
   window for old keys sooner.
3. **Should a change of the owner or the trustees wait longer than other terms?** That would give the trustees more time
   where they need it most.
4. **Should a seat list the recovery key by default?** It lets people come back after losing all devices, but a leaked
   recovery key then compromises the seat.
5. **Do rooms need votes at all**, or is it enough if the network's council can name a new room owner?

## 14. Related work

- **"Duelling admins"** is the name for the problem of §3 in [ERA](https://arxiv.org/abs/2601.22963) (Dougal, 2026). ERA
  solves it with a trusted node that fixes the order of events.
- [GUARDTs](https://arxiv.org/abs/2611.08083) (Kuessner et al., 2026) lets only the person who granted a right take it
  back. The root stays irrevocable.
- [Matrix, room version 12](https://spec.matrix.org/v1.19/rooms/v12/) gives the creators of a room unlimited power, which
  makes them irrevocable owners.
- [Notes on automerge-auth](https://gist.github.com/HerbCaudill/038b949e97d8d3140833a07a257c5620) compare a transferable
  owner with seniority, the idea behind solution A.
- [p2panda-auth](https://docs.rs/crate/p2panda-auth/0.5.0) (version 0.5.0) uses "strong removal": when two admins remove
  each other, both removals apply. That is close to today's mutual destruction.
- [local-first-web/auth](https://github.com/local-first-web/auth/discussions/35) discusses seniority and majority votes,
  and drops votes because the result "would no longer be a CRDT". Here the votes are a set that only grows and the
  council is a function of that set, so devices still converge.
- [Kleppmann and Howard](https://arxiv.org/abs/2012.00472) (2020) use hashes as event ids to keep replicas consistent
  among any number of malicious ones, which is repair 1 in §5.
- [Weak subjectivity](https://ethereum.org/en/developers/docs/consensus-mechanisms/pos/weak-subjectivity/) in
  proof-of-stake chains is the same idea as the pin: old keys can rewrite old history, so a newcomer starts from a
  recent point that somebody trusted hands over.
