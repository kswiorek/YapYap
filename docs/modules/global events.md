# Global Events & RBAC Projector — design decisions

This doc compiles the agreed design for the global control DAG, the RBAC projector, and
identity/RBAC enforcement. It is written so implementation can resume without re-deriving
the reasoning. The verification-state substrate (tri-state ingest, store-don't-drop,
`reverifyPendingFor` / `reverifyAllPending`, the `verificationStateChanges` flow, GUI rejection
handling) is implemented and assumed here; the `DeviceAdded` → reverify hook and the boot sweep are
wiring steps that land with the projector (§9 step 0, §10).

Sprint-4 revisions: §2 (fold input — the chainable graph; the earlier "fold everything"
draft is withdrawn in favor of the chainable-graph unification, see §11) and §3 (generalized
revocation seal — device bans plus the demotion seal, opposing-pair rules for both, and the
6.2 doctrine; the earlier "absolute ban rules" draft was rejected on device-rotation UX
grounds, see §11) supersede earlier drafts; §11 records the rejected alternatives so they are
not re-derived. The fold algorithm is diagrammed in [`fold diagram.mmd`](fold diagram.mmd).

Related: [`guide.md`](../guide.md), [`e2ee.md`](e2ee.md), [`ban diagram.mmd`](ban diagram.mmd),
[`Onboarding diagram.mmd`](Onboarding diagram.mmd), [`db schema.mmd`](db schema.mmd).

---

## 1. Core model

- The global control room (`RoomId.GLOBAL`) is the **single source of truth** for identity and RBAC.
- The `accounts` / `devices` tables are a **materialized view** (projection) of the global event log.
  The projector (`RbacProjector`) is the **sole writer** of their chain-derived columns.
- Every message carries an author signature; security comes from being able to follow the chain of
  signed events back to the origin device. No event is trusted in isolation — validity is a function
  of the fold state at the event's position in the chain, plus the revocation seals that reach
  beyond any single position: a revocation seals the frontier it was appended at, and the revoked
  principal's authority-exercising events outside that seal are void (§3). The uniform doctrine:
  **in a validity paradox, the contested principal loses** (fail-closed on authorization,
  fail-closed on revocation-evasion).
- Events contain **as little information as possible**: only keys and bindings that cannot be derived.
  Everything else (role, membership, removal state) is derived from the log.

### Event types (typed `GlobalEventPayload` codec, replacing the raw `eventBytes` TODO in `MessageEnvelope.kt`)

| Event                   | Carries (non-derivable only)                                                                                                                                                                                                       | Notes                                                                            |
|-------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| `AddAccount`            | account_id (pub key), account signing pub key, display name                                                                                                                                                                        | Genesis variant: `prevId == null`                                                |
| `AddDevice`             | device_id, signing + encryption pub keys, onion address, device_type, account_id, `key_signature` (account signs device keys), optional SPK trio (id + pub key + device-key signature, for E2EE initiation straight from the fold) | Sponsor-appended; QR payload embedded in a signed message                        |
| `GrantAdmin`            | target account_id                                                                                                                                                                                                                  |                                                                                  |
| `RemoveAdmin`           | target account_id                                                                                                                                                                                                                  | Owner irrevocable (§3)                                                           |
| `RemoveAccount`         | target account_id, optional successor (owner handover)                                                                                                                                                                             | Removes all its devices; owner's own leave requires a valid successor (§3)       |
| `RemoveDevice`          | target device_id                                                                                                                                                                                                                   | Owner's devices unbannable by admins (§3)                                        |
| `SetSignedPreKey`       | signed prekey pub key + device-key signature over it (the author device is the subject; SPK id derives from the key)                                                                                                               | Device-authored SPK rotation (docs/modules/e2ee.md "SPK rotation")                       |
| `UpdateAccountMetadata` | text entries `(key, value)` plus typed media refs `(key, fileId, mimeType, totalBytes, pixelSize)`; the author's account is the subject                                                                                            | Whole replace of the account's metadata (§3 "Account metadata follows the fold") |
| `SetDeviceServices`     | the services the author device offers (`IceServer` urls/username/credential; `PushGateway` public Firebase identifiers; one entry per kind, unknown kinds kept verbatim); the author device is the subject                                                                                        | Whole replace of the device's offered services (§3 "Device services follow the fold")|
| `SetNetworkPolicySource` | the https url of the network's policy file (at most 256 bytes); empty returns to the upstream default                                                                                                                             | Admins only; the last valid one wins (§3 "The policy source follows the fold")    |
| `SetPushTarget`         | the author device's push target (FCM: Firebase project ID + token; UnifiedPush: WebPush endpoint, `p256dh`, `auth`; an alert endpoint), or none to clear it | The author device is the subject (`docs/modules/mobile/push-notifications.md`)                               |

Codec style mirrors `SystemPayload` (sealed interface, kind byte, encode/decode per type). Every event body ends in an
optional `WireExtensions` block (an empty block is not written; a body ending where it would start reads as empty; a
present block holds at least one entry); each kind keeps unknown tags (`unknownExtensions`) and re-encodes them. An
unknown kind decodes to `GlobalEventPayload.Unknown`.

**Device services and push targets on the wire** ([`mobile/push-notifications.md`](mobile/push-notifications.md),
§2):

- `SetDeviceServices` (kind 11; 9 was never released, don't reuse it) is a list of at most 16 entries
  (`DeviceService.MAX_SERVICES`), one per kind. An entry is its kind byte and a length-prefixed body of at most 4096
  bytes, so a decoder keeps an entry of a kind it does not know (`DeviceService.Unknown`) and writes it back unchanged.
  The entry kinds:
    - **1, `IceServer`:** a STUN or TURN server's urls, username and credential
      ([`headless/plan.md`](headless/plan.md) §9).
    - **2, `PushGateway`:** the gateway's four public Firebase identifiers (`FcmClientConfig`: project id,
      application id, API key, sender id). Several devices may offer one project.
    - Every member reads every entry: the gateway's service-account key stays on it, while a TURN credential is
      shared with the whole network by design.
- `SetPushTarget` (kind 10) holds an optional target: its kind byte and a length-prefixed body. The target kinds:
    - **1, `Fcm`:** the Firebase project ID the phone registered with, and its token there.
    - **2, `UnifiedPush`:** the WebPush endpoint, `p256dh` and `auth`.
    - **3, `Alert`:** an endpoint that shows the device's user a notification instead of waking the app.
    - None names a gateway: any device that can reach the target may push to it.
    - A kind this version does not know decodes as `PushTarget.Unknown`. A token, an endpoint with its `auth`
      secret, or an alert endpoint lets anyone push to the device, so none is ever printed.
- A `PushWake` (SYSTEM kind 9) names only the target device, never a token or what it is for: the gateway reads the
  target's committed `SetPushTarget` and pushes when it can reach it. It answers once the push service did: an ACK, a
  NACK `DECLINED` when it can't push to that phone, or `UNAVAILABLE` (reason 7) when the push service failed. The
  optional `sealedPayload` is reserved: senders leave it null and gateways ignore it.

## 2. Canonical order and the fold

- **Fold order**: topological order over the `prevIds` edges present in the stored set
  (Kahn's algorithm; `(created_at ASC, message_id ASC)` tiebreak between ready nodes).
  Edge-following order is correct by construction — parents always replay before their
  children — with no dependence on any scalar clock. Nodes that never become ready
  (a forged causality cycle) replay last, deterministically.
- **Always fold in canonical order — never apply events in arrival order.** Concurrent opposing
  writes (e.g. `GrantAdmin(A)` vs `RemoveAdmin(A)` as siblings from two admins) resolve differently
  per node under arrival-order application; canonical order makes the fold deterministic and
  convergent for any node holding the same message set.
- **The fold is a pure function of the stored message set — and it folds the chainable
  graph.** Fold descent = messages reachable from the winning genesis root over
  present edges (one downward pass); eligibility is computed inline in canonical order —
  reachable AND every ancestor `VERIFIED` (missing ancestors have no verdict, so they fail
  closed; no loop needed, cycles/tail fail closed). This is the same graph the append path
  builds on (`selectRoomFrontier` refuses to chain off unverifiable ancestry) — one notion of
  the verified DAG, evaluated by the fold. Everything else (incomplete ancestry, detached
  sub-DAGs, the losing genesis root and its private branch) stays PENDING: not folded, not
  rejected, just not considered. A permanently lost event therefore parks only its own branch —
  the rest of the control plane keeps folding and appending — and if the event was lost
  everywhere, every node excludes that branch consistently. Convergence is preserved because
  the fold still depends only on the set. (This reverses the earlier "fold everything" draft;
  see §11.) The projector commits both columns (verdict = own bytes, flag = reachable ∧
  ancestors `VERIFIED`, monotone false→true); the engine writes no flags in GLOBAL
  (remote ingest lands provisional false).
- **`verification_state` is authenticity-only** (§6 storage criterion: well-formed + signature
  valid + author ever existed). REJECTED = proven forgery only (bad signature, undecodable,
  wrong payload type, id-derivation mismatch) — permanent, and poisoning structural
  descendants (they stay PENDING: we do not trust events stemming from a proven forgery).
  Authorization-invalid / cut / sealed / duplicate events are **ignored** — stored VERIFIED,
  given no shadow effect — so bans and policy failures never fork the chainable graph.
  Unresolvable author / unreachable / incomplete ancestry / poisoned → PENDING. Proven-forgery
  checks run before every policy disposition (a poisoned node with a bad signature of its own
  is still REJECTED). VERIFIED is
  terminal (crypto facts never change, ancestry only grows, the genesis margin only grows),
  so chaining off VERIFIED is safe forever.
- **Unknown kind, body version or node type → UNSUPPORTED, never REJECTED for being unreadable.** The global fold
  assigns the verdict (`FoldNode.unsupported`) only after the reachability and ancestor gate, derivation, author key
  and signature checks: a forged unreadable node is REJECTED (poisoning its descendants) and one with an unresolvable
  author PENDING. An authentic one is stored, advertised and served, never folded, and its descendants are PENDING.
  Relevance is per DAG: only `GLOBAL_EVENT` nodes and unknown types are unreadable here; an unreadable `ROOM_EVENT` in
  GLOBAL is a wrong payload type, a forgery. The fold re-reads every node on each fold, so an upgrade that adds the
  decoder needs no separate sweep (spaces.md §C.10).
- **Unresolvable author → PENDING, never REJECTED.** An event whose author is not in shadow
  state (its credentials sit in a gap, or never existed) is skipped and stays PENDING — the
  global-room analogue of `UNKNOWN_AUTHOR → PENDING` in the chat tier. We cannot confirm any
  of that author's signatures until the missing events arrive.
- **Verdicts are per-chain, never whole-room.** There is no room-wide "gap open" flag: a chain
  with unverifiable ancestry is PENDING (unfolded) while a clearly forged message on a
  complete chain is REJECTED regardless of some unrelated stranger's orphan elsewhere.
  PENDING → VERIFIED flips on re-fold (gap closure, late siblings) are expected and handled
  by the retraction-aware commit (§7); REJECTED never flips.
- **Re-fold triggers**: new global-room insert (orphan creation included), gap closed (the arriving
  parent is itself a global-room insert), and once at boot. At 20–40 users the global log is tiny —
  a full re-fold on every trigger is correct and cheap; optimize with watermarks only if ever needed.
- The fold maintains its own **shadow state** (accounts + devices maps with keys and RBAC). It cannot
  consult the live tables mid-rebuild — that is the whole point of replay.

## 3. Authorization rules (deterministic functions of fold state at the event's position)

- `AddDevice(A)` valid iff:
    - (A exists in fold state AND signer's account == A) — own-device add, **or**
    - (A absent AND an `AddAccount(A)` by the **same signer** appears earlier in canonical order) —
      new-account onboarding (sponsor appends the pair back-to-back), **or**
    - the event carries a `key_signature` that verifies under A's account pub key **at that fold
      position** — account-key-authorized device add (§8.2 recovery, where no device of A exists yet to
      sign; the signature is relayed as data by any member, and possession of the recovery key is the
      authorization). This is what makes recovery on a fresh device possible without a sponsor. It
      composes with the revocation seal below (rule 2): a tombstoned account invalidates
      account-key-signed AddDevices *anywhere in the fold* — a leaked recovery key of a banned
      account re-enters nothing (positional validity alone was evadable by backdating).
- `GrantAdmin` / `RemoveAdmin` / `RemoveDevice(other)` / `RemoveAccount(other)`: signer's account
  holds an admin role (ADMIN or OWNER — `AccountRole`, owner implies admin) **at that fold position**.
- `RemoveDevice(own)`: signer belongs to the target device's account. Non-admins can
  remove their own devices, nobody else's. Admins cannot remove the OWNER's devices —
  the owner's repair path (see the owner slot below); the owner removes their own via
  this same own-account branch.
- `RemoveAccount(own)`: signer belongs to the target account — except the owner's own
  leave, which is the handover (see the owner slot below): honored only carrying a valid
  successor, ignored (removal included) otherwise. Non-owner, non-admin accounts can
  remove their own account, nobody else's.
- **Any existing device can sponsor an `AddAccount`** (member-level, matching the onboarding diagram's
  non-admin Sponsor). Deliberate RBAC decision — document in UI.
- **Genesis**: the `AddAccount` with `prevId == null` (DAG root) is OWNER by definition — with
  one hardening the self-declared positions force. `prevIds == []` is forgeable, so a banned
  device could append a second root for a fresh account (or the same account) with a forged
  `createdAt` sorting first and steal genesis-owner / displace the true root. So **each device holds
  to one genesis**: the SHA-256 of its signed bytes (`GenesisHash`; the message id alone would not do,
  its author chooses it), kept in `network_genesis` and never replaced. The creator of a network pins it
  with the append. A newcomer or recovering device follows its own addition: the sponsor (or responder)
  signed that `AddDevice` on top of the history it holds to, so the root among its ancestors is the
  genesis, pinned as soon as all of them have arrived. Only an `AddDevice` signed with the key from the
  intro (§8) counts, since anybody who knows the newcomer's id can sign one on a root of their own. Until
  the whole history behind it has arrived everything stays PENDING. Only the pinned root confers owner-by-definition;
  other roots and what hangs off them stay PENDING.
  A device confirmed by a version without pins follows the addition it has stored as VERIFIED. Those
  versions elected the root with the most transitive descendants in every fold, which whoever signs more
  events on a root of their own than the network has wins. A sponsor still on such a version can be
  fooled, and its newcomer with it.
  The genesis device's key comes only from an `AddDevice` of the device that signed the genesis, whose
  id derives from that key, so no forged introduction can take its place. GUI surfaces this as "create new network"; the
  counterpart "join existing network" is the same provisioning path
  minus the genesis event. (`insertLocalAccount` seeds the genesis role locally — the projector's first
  fold confirms it from the genesis event; fold immediately after genesis append so the GUI reflects it.)
- **The owner slot: genesis account initially, transferable by a deterministic handover**
  (mirrors the room tier's slot, `room events.md` §2). The fold's shadow state carries one
  owner account. The owner is an irrevocable admin — `RemoveAdmin` and admin-gated
  `RemoveAccount` targeting the owner are ignored, and admin-gated `RemoveDevice` targeting
  the owner's devices is ignored — so mutual-destruction collateral (§3 opposing pairs, §6.2)
  can never strip the network of its repair path; the owner is exempt from being dragged
  down (unlike every other principal, for whom "the revoker's device may fall too" still holds).
  The owner's own exit is the handover: a `RemoveAccount(self)` carrying `successorAccountId`,
  honored only in that shape — the successor must be ACTIVE with at least one ACTIVE device
  that is not a `HEADLESS` relay at that fold position (a device-less or relay-only successor
  would soft-lock the slot behind an account that cannot author room content) and must not be
  the leaver; on success the successor becomes admin + owner
  atomically and the leaver is tombstoned with its devices (sealing the leaver's backdated
  acts like any removal). Fail closed on every bad shape: owner self-leave without a valid
  successor → ignored whole (the owner slot is never empty — the owner cannot leave without
  naming a successor); any other `RemoveAccount` carrying a successor (non-owner author, or
  targeting another account) → ignored whole (the field is owner-only — no smuggling). One
  event, not a separate handover kind: a single atomic transition, no zero- or two-owner
  window; if two handovers ever compete, first in canonical order wins (the second's target
  is already tombstoned at its position). The projection maps the slot to `AccountRole.OWNER`
  (sibling enum of `RoomMemberRole`, not shared with it — the tiers evolve role vocabularies
  independently); the owner implies admin authority in the fold, so admin reads (`isLocalAccountAdmin`, the sponsor
  fail-fast) stay true for the owner with no special-casing.
- **Don't cut off the branch**: validity is evaluated against fold state *at the event's position*.
  A removed admin's earlier grants remain valid; only its later events become invalid. Same principle
  applies to chat history (see §6). Deliberate exception: every revocation additionally seals the
  frontier it was appended at (see below) — the revoked principal's authority-exercising events
  outside the seal are void even when they sort before the revocation.
- **A relay has none of its owner's authority.** From a `HEADLESS` device only `SetSignedPreKey`, `SetDeviceServices` and
  an `AddDevice` with a `key_signature` (recovery: the account key authorizes it, not the relay) have an effect. Any
  other event it signs is ignored. Its type comes from its own `AddDevice`, which a thief cannot change.
- Duplicate `AddDevice` for an existing (or tombstoned) device_id → invalid. Re-adding after removal
  requires a fresh key set → new device_id → effectively a new device. This is what makes removal a ban.
  Device ids are self-certifying (`peerIdFromPublicKey`, as account ids are): the fold asserts the
  derivation, so a forged add carrying attacker keys for a victim device_id cannot match — sibling
  impersonation via backdated duplicates is structurally impossible.
- Duplicate `AddAccount` for an existing (active or tombstoned) account_id → invalid. Without this,
  re-adding a banned account is a trivial bypass of the account-key ban rule.

### Revocation seal (backdating defense)

Positions are self-declared: `prevIds` and `createdAt` are attacker-controlled and signed
by the attacker's own valid key, so a backdated event — sibling or orphan — can be placed *before* its author's
revocation while remaining structurally valid. Positional validity
therefore cannot stop a revoked principal from smuggling one last authorization past its
revocation, in any DAG shape — at the device level (a banned device backdating an `AddDevice`)
or the admin level (a demoted admin backdating a `RemoveAdmin` of its demoter, or a `GrantAdmin`
for an ally). Worse: a forged backdated event and a legitimate pre-revocation event are *cryptographically identical*
under positional semantics — no rule evaluated on event content
and position can distinguish them. The fix introduces the only unforgeable ordering dimension
the system has for free: **what the revoker had actually synced when the revocation was
appended** — the revocation node's own ancestry, signed by the revoker and immutable. *A revocation seals the frontier
it was appended at.*

Mechanism: `DagEngine.append` references the room's full covering antichain, so a revocation
node is a merge point over everything the revoker had stored and could fold. Its **vouching
set** = the transitive closure of its `prevIds` = every chainable (ancestry-complete,
non-REJECTED) stored event at append time. Parked orphans (open gaps) and REJECTED events are
excluded (`selectRoomFrontier`): the revoker vouches only for what it could fold. The node's
`prevIds` are fixed and signed at append time, so a forgery created afterwards can never enter
the closure no matter what position it declares; a collaborating relay can store and broadcast
it (store-don't-drop is untouched) — the fold judges it outside the vouching set. All rules
below remain pure functions of the stored set (ancestry is derived from `prevIds` edges), so
§2's convergence argument applies unchanged.

1. **Device bans seal everything (full scope, terminal).** **Every** valid `RemoveDevice(D)` —
   any author, self-removal included — seals D. An event authored by D that is **not an
   ancestor of all of them** is ignored: backdated or
   concurrent, device adds or admin acts (a banned admin's backdated `GrantAdmin` dies with
   its backdated adds). Transitivity comes free: a cut device never enters shadow state, so
   its adds fail, so its puppets' adds fail too. Terminality is what makes this absolute: a
   banned device never returns (re-adding requires a fresh key set → new device_id), so the
   seal never needs to open again. The seal is minted even when the ban node itself is a
   no-op (its target already dead — e.g. cascade-removed by an earlier-sorting `RemoveAccount`):
   the seal is defined by the ban's own vouching set, not by its effect; without this, a
   backdated forgery that pre-kills the ban's target would void the seal (the owner-handover
    + self-ban shape). Bans of never-existent targets stay pure no-ops (no seal — a typo'd
      ban must not brick a future device id that can never be unbanned).
   Every ban counts, not only the first in canonical order: otherwise a banned device signs a
   grant, then a ban of itself on top of it, dates both before the honest ban, and its own ban
   vouches for the grant.
   **`RemoveAccount(A)` seals each device of A the same way**, the owner handover included, and also
   when A is already removed. Two exceptions keep seals from being turned around: an admin's
   removal of a *former owner* or its devices does nothing (the handover sealed them already, and
   a backdated one would otherwise seal the handover itself out), and an account removal never
   voids a `RemoveDevice` of one's own device (else a discarded owner device voids its own
   discarding with a backdated handover). The genesis device's self-introduction is never sealed
   out: every other event rests on it.
2. **Account-key adds die with the account (absolute, unchanged).** A `key_signature`-authorized
   `AddDevice` (branches 2/3) targeting account A is valid only if A is not tombstoned anywhere
   in the fold. The relay's authorship is transport, not authorization — the account key is —
   so device bans never touch these events, and account bans kill them at every position.
   Account removal is rare and the account key is the crown jewel: no UX cost to being absolute
   here. Narrowly scoped exemption, uniform for the genesis owner and every successor: a
   carried tombstone never kills the historical intro of a device that is itself already
   carried-banned, nor the structurally pinned genesis self-intro. The ban seal re-applies
   to such a device regardless (its events outside the ban's ancestry stay cut, and any
   replayed ban re-bans it), so the intro is history, not re-entry — but without the intro
   the device's authorship un-resolves mid-loop and the ban can't re-mint, oscillating the
   restart into the attacker's fixpoint (a backdated forged handover sorts before the honest
   self-ban and cascade-kills the ban's target; the successor's sponsored intro is no safer
   than the genesis one). Fresh device ids are never carried-banned, so rule 2 still governs
   re-entry; self-certifying ids pin every intro to the real device keys.
3. **Admin demotions seal admin authority (interval-scoped, reversible).** An admin-gated event (`GrantAdmin`,
   `RemoveAdmin`, `RemoveDevice`/`RemoveAccount` of another account) authored by
   a device of account A is valid only if, for every authorized demotion (`RemoveAdmin(A)`, also
   one that finds A demoted already) sorting after it in canonical order, it is an ancestor of
   that demotion node. This kills
   backdated counter-demotions and backdated grants by soon-demoted admins, while re-grants
   restore positional validity going forward — the seal is interval-scoped by construction (a
   seal only voids what its demoter never vouched for), and vouches inherit transitively (once
   an event is inside one demotion's ancestry, every later demotion chains from a frontier
   containing it). Own-account operations are untouched by demotions: a demoted (not banned)
   device keeps its own devices. Collateral matches the device cut exactly: the demoted
   account's concurrent-but-unsynced admin events die — rare (admin acts are human-paced),
   re-grantable/re-doable by surviving admins.

An invalidated AddDevice projects as an **implied `RemoveDevice` at the revocation's
position** (§5 machinery: status flip, keys stay resolvable, re-add requires a fresh
device_id) — never a retraction to "never existed", which would make the device's pre-ban
messages unverifiable. The removed device's own messages keep positional validity (pre-ban
positions valid, post-ban invalid).

**Invariant:** after `RemoveDevice(D)` lands, D can never again cause a valid authorization —
anything D signs afterwards is either positioned after the ban (positional kill) or positioned
before it but outside the ban's ancestry (seal). D's account's device set is its
account-key-authorized baseline **plus the inside-the-ancestry subtree that the banner
declined to cascade-ban**. After `RemoveAdmin(A)` lands, A's account exercises no admin
authority outside the demotion's seal — until a re-grant opens a new interval.

**Sponsorship untouched:** sponsored members and account-key-added devices are unaffected by a
device ban — their AddDevices are authorized by their own account keys — so banning a prolific
sponsor (even the genesis device) is a routine single-account recovery, not a network reset.
`AddAccount` sponsorship is untouched: mesh re-entry as a *fresh* account is open by design and
grants no access to existing rooms (E2EE room membership is separate).

**Collateral (accepted, small):** events the revoker had not synced — concurrent with the
revocation, still in flight, or parked as orphans at revocation time — are sealed out. The
honest case is rare (control events are human-paced; the window is sync latency) and
recoverable (re-onboard a cut device from a surviving sibling with a fresh device_id; re-grant
or re-issue a cut admin act from a surviving admin). The malicious case is exactly the puppet
window the seal must kill.

**Residual (accepted — forced by the rotation UX requirement, not by this design):** devices D
added *while still active*, whose adds synced before the ban landed, are ancestors of the ban
and survive — and they are cryptographically indistinguishable from legitimate siblings (the
rotation scenario's PC). Sparing the one means sparing the other; the UX requirement is
precisely that decision. Mitigation: the ban UI surfaces "devices D added" (the still-active
authorization subtree) with an optional **cascade-ban**, sequenced **ban-first-then-query** —
append `RemoveDevice(D)`, fold, then offer `RemoveDevice(E)` per survivor; the subtree is
frozen once the ban lands (post-ban arrivals are auto-cut), so the query is stable and
complete. A second `RemoveDevice(D)` can never kill a survivor — killing E always requires
`RemoveDevice(E)`. The add-spam race terminates for the same reason: adds synced pre-ban are
visible and cascade-bannable in one selection; adds in flight or forged post-ban are auto-cut
on arrival, everywhere, forever. Pre-ban-active puppets can read traffic during their active
window — bounded by ban propagation (each sender stops encrypting to a device once its fold
commits the ban; per-device-pair E2EE leaves the banned device no key to the rest), not by
control-plane rules or key rotation ([`e2ee.md`](e2ee.md#bans-and-keys)).

**Self-removal seals too.** Otherwise the discard-old-phone-then-stolen flow reopens the attack
through self-removal (a thief backdates an add positioned before the self-removal). An honest
self-removal naturally includes all of D's own adds in its ancestry — D authored them, so they
are in its stored frontier. Residual: a malicious D can self-ban off a deliberately stale
frontier to grief its own account's devices — no access gain, auditable, accepted.

**Opposing pairs (the depth-1 paradox, closed by mutual destruction).** A backdated
counter-ban (A forges `Ban(B)` before B's `Ban(A)`) or counter-demotion (A forges
`RemoveAdmin(B)` before B's `RemoveAdmin(A)`) voids its own trigger: the forgery invalidates
the revocation that would have sealed it. Ancestry distinguishes sequential duels (the first
move is an ancestor of the retaliation — positional logic already handles it: the retaliator
is tombstoned and the retaliation fails) from concurrent ones (neither in the other's ancestry
— which includes *every* backdated counter-revocation, since a post-hoc forgery can never
enter the real revocation's ancestry). Concurrent opposing pairs — each `RemoveDevice`
targeting the other's author, each `RemoveAdmin` or `RemoveAccount` targeting the other's author's account, both
authorization-plausible (each author was admin or the target's account-sibling at its
position) — resolve as **mutual destruction: both revocations stand**. The plausibility gate
is load-bearing: a non-admin's forged counter-revocation fails authorization, forms no pair,
and cannot drag its revoker down — only principals who could legitimately have revoked the
revoker (admins, account siblings, already in a symmetric power duel) trigger the mutual case.
Honest cost: any revoked admin or sibling can always drag their revoker's device down with
them — the guarantee becomes "the revoked principal always loses; the revoker's device may
fall too" — **except against the owner**: counter-revocations targeting the owner's account
or devices fail authorization outright (owner irrevocable, owner devices unbannable), form
no pair, and leave the owner's revocation standing alone. The owner is the network's repair
path (mirrors the room tier's slot); exempting it is the price of keeping a repair path
under forgery duels. Recovery is the existing machinery (the revoker's account survives a device ban;
demotions are re-grantable; an account lost to a `RemoveAccount` joins again as a new one). A persistent compromised admin burns one of its own devices per
mutual destruction — attrition favors the network at 20–40 users. This is the price of
single-signer authority without quorums, and the depth-1 instance of the general doctrine:
**in a validity paradox, the contested principal loses** (griefing over spying).

**Deeper cycles (§6.2).** Pairs close depth 1, where the cycle is declared in the event
payloads. Longer cycles run through fold state (a ban's validity ← the banner's adminship ←
a grant's validity ← the granter's status ← a ban of the granter…) and have no bounded
syntactic signature, so no structural pre-scan generalizes the pair rule. Four properties
bound them: (1) the restart loop is a deterministic pure function of the stored set — every
node traces the identical walk sequence, so the mesh can never *fork* over a cycle (only the
fixpoint choice is ever at issue); (2) **positionally-invalid retaliations die immediately** —
a counter-event whose target does not exist yet at its forged position, or whose author is
already cut, never enters the carried set (a counter-event by a cut device additionally dies
to unresolvable authorship); (3) **positionally-valid retaliations oscillate, and oscillation
is decided** — a counter-event that *is* valid at its forged position (e.g. banning the
banner's authority source off a stale fork that still contains the target's add) is discovered
in walk 1, voids the honest chain in walk 2 via the carried seal, and is re-discovered in
walk 3: the loop detects the repeated revocation-state and keeps the visited fixpoint with
the most revocations in effect (ties: canonical node order — arbitrary but universal). That is
the contested-principal-loses doctrine (§1) as an implementable rule, and it systematically
disfavors the attacker (an attacker-favorable fixpoint always has fewer revocations in
effect — the attacker's own revocation void). The residual collateral is griefing-only (a valid-at-position retaliation
may take an innocent sibling down with the attacker),
auditable and recoverable; (4) **owner immunity** — cycles can only entangle grant-derived
authority (owner-ness is structural at genesis and handover-derived afterwards — an
own-account event, untouched by demotion seals — and the genesis device's add is the
exempt trust-root intro), so the owner account always retains an unentangled re-grant/re-ban
path. What remains outside cycles is pre-emptive grooming (decapitating grant-derived admins *before* any revocation
exists) — visible in the log, auditable, recoverable, never touching
the owner.

**Edge rules:**

- Duplicate revocations: each authorized one seals, also when its target is already dead or
  demoted (rules 1 and 3): the seal is defined by the revocation's own vouching set, not by its
  effect. Two admins who ban a device at the same time void what either had not seen. Backdated duplicate
  revocations are authorable only by admins/account siblings (trusted or
  already-compromised principals) — griefing-only, auditable.
- A revocation never seals itself: a node is trivially outside its own ancestry, so the seal
  explicitly exempts the revocation node itself. Without the exemption a carried revocation
  would void its own re-validation, oscillate the restart loop, and — via the
  maximal-revocation pick — commit a walk in which backdated forgeries validate (exactly the
  attack the seal exists to kill).
- The vouching set is frozen at append time: open gaps in GLOBAL at that moment are
  permanently unsealed. Rare at 20–40 users; affected chains stay PENDING (per-chain, §2),
  never wrongly rejected.
- Scope: the device seal is full-scope (all events by the banned device); the demotion seal
  covers admin-gated events only (own-account operations survive demotion). Message
  authorship is untouched by either (§5).
- A second `RemoveDevice(D)` can never kill a survivor of D's seal; a re-grant after a
  demotion opens a new interval and does not retro-validate sealed events.

**Structural prerequisite:** the `TODO(append-guard)` in `DefaultDagEngine` (empty-frontier
fallback to the newest single message) must be resolved to refuse-and-error — a revocation
appended through the fallback vouches for a single chain only and would seal out the
revoked principal's entire legitimate subtree. (Landed: `DagException.FrontierUnavailable`.)

**Residual (accepted):** pre-ban-active puppets and pre-demotion backdated grants that *did*
sync into the seal survive as auditable log entries with no effect beyond what their authors
could honestly have done at that position; living admins revoke/re-grant, and ban propagation
bounds the data-exposure window ([`e2ee.md`](e2ee.md#bans-and-keys)). No data loss at the storage/sync layer (store-don't-drop; re-added devices
sync full history); readable *decrypted* history on a
fresh E2EE device is a key-sharing question (see [`e2ee.md`](e2ee.md)), separate from
revocation semantics.

## 4. Verification architecture (two tiers)

- **Chat rooms are externally verified**: at ingest, against the live tables — which are chain-derived
  once the projector owns them, so this is automatically chain-backed. Tri-state classification
  (`VALID` / `INVALID` / `UNKNOWN_AUTHOR`) → `VERIFIED` / `REJECTED` / `PENDING`. Already implemented.
- **The global room is self-verifying**: its authors are defined by its own earlier content, so
  ingest stores global events as `PENDING` (per-room verification policy) and the **projector owns
  verification**: during the fold it verifies each event's signature against its running shadow-state
  keys and writes verdicts via `updateVerificationState` — PENDING → VERIFIED flips as the stored
  set grows, UNSUPPORTED while an authentic node's kind or version is unknown to this device, REJECTED permanent once
  proven (`verification_state` is an output cache, never a
  fold input; §2). Verdicts are authenticity-only: authorization-invalid / sealed / duplicate
  events are stored VERIFIED and ignored (no shadow effect).
- This is principled, not a special-case hack: the two tiers already differ by design
  (`RoomId.GLOBAL` is a fixed room with no membership list). Express as an explicit
  `verificationPolicy: (RoomId) -> VerificationMode`, not an `if (roomId == GLOBAL)` in the engine.
- **Bootstrap ordering is self-enforcing by causality**: a fresh device cannot request sync from
  peers it does not know (no onion, no keys), so the global room syncs first by itself. The only
  residual — a chat message arriving before the author's `AddDevice` — is the `PENDING` path,
  resolved by the re-verification trigger (implemented).

## 5. Removal = status flip, not deletion

- Removal events project to **status** fields — settled: one shared `ACTIVE` / `BANNED` enum for
  both `accounts` and `devices` — never row deletion. Reasons:
    1. The firewall (sprint 4d) must distinguish *banned* from *never seen* — absence is ambiguous.
       (The ban diagram itself specifies `UPDATE ... SET status = 'BANNED'`.)
    2. Historical message verification: `verifyMessageAuthorship` resolves author keys from the
       devices table. Deleting rows makes pre-removal delayed messages unverifiable → permanent
       un-closable causal holds. Tombstoned keys keep history verifiable while routing/firewall/PING
       ignore the device.
    3. Re-add detection: a tombstone lets the fold deterministically reject reuse of a removed device_id.
- Removal is still effectively a ban: returning requires a completely new key set → new device_id.
- Invalidated AddDevices (§3 seal, rules 1–2) project the same way: an implied `RemoveDevice`
  at the revocation's position — a tombstone, never a "never-existed" retraction (the device's
  pre-ban messages must stay verifiable).
- `devices` needs a **status column** (schema change; `accounts` already has one). Also consider
  recording the canonical position of removal for audit.
- Enforcement layering (storage vs policy):
    - **Storage criterion** (must converge on all nodes): well-formed + signature valid + author ever
      existed (tombstones make this decidable). Retroactively rejecting post-removal messages would
      fork the DAG (nodes that stored vs dropped) and re-create neverending sync loops.
    - **Policy enforcement**: banned-source check near dedup (envelope `source`), socket-level firewall
      (sprint 4d), display policy. "People can read the messages, but cannot send new ones."
- Once status exists, **relay selection (sprint 4b) filters on it** — banned devices are not relay
  candidates.
- Relay policy decision (pick one and document): evict store-and-forward packets queued by a device
  at ban time, or deliver in-flight ones (legitimate at send time).

## 6. Sync / storage invariants (implemented substrate, restated as rules)

- **Store everything, flag state, never permanently drop** — the orphan machinery philosophy,
  extended to verification. Nothing is ever missing from the DB, so the sync machinery never chases
  a message it will re-drop (the neverending sync-loop is structurally impossible).
- **Structural queries see everything; behavioral queries filter.** Gap closure,
  counts, orphan checks are unfiltered. Only tail computation (`selectRoomTail`) and display (the renderable queries)
  exclude `REJECTED` and `UNSUPPORTED`. Never chain off a `REJECTED` message.
- **Sync serves stored messages regardless of verification state** — they are signed, tamper-evident
  bytes; each node verifies independently. Refusing to serve `REJECTED` exports the loop to peers.
- **No positional checks.** There is no scalar clock to forge: causal order is derived
  from `prevIds` edges at read time (sync streaming, fold), so a forged position is
  meaningless by construction. The one unorderable shape — a causality cycle (A→B→A) —
  is detected structurally: its members never become ready in a topological sort and
  replay last, keeping their ancestry incomplete.
- The `messages` FKs to `accounts`/`devices` were removed: the log is the source of truth, the tables
  are derived, and authorship validity is position-dependent — a static row-existence FK was
  semantically wrong anyway. `room_id` and `causal_hold` FKs stay.

## 7. Projector component sketch

```
org.yapyap.orchestrator.rbac (or globalevents)

RbacProjector(
    pipeline: InboundMessagePipeline,       // collect ingestResults for triggers
    messageRepository: MessageRepository,   // fold source (global room)
    identityWriter: IdentityWriter,  // commit target (sole writer of identity/RBAC columns)
    cryptoProvider,                         // primitive only — fold verifies signatures against
                                            // shadow-state keys; NOT SignatureProvider (live-table backed)
)
```

- `stateChanges: Flow<RbacStateChange>` — emits `DeviceAdded`, `DeviceRemoved`, `AccountAdded`,
  `AccountRemoved`, `AdminGranted`, `AdminRevoked`, `OwnerTransferred` (owner handover: the
  successor also emits `AdminGranted`; the genesis commit from an empty baseline is silent),
  `AccountMetadataChanged`, `DeviceServicesChanged` and `PushTargetChanged`.
  Consumers: banned-source check, sprint 4d socket
  firewall, UI, and (once wired) the pending-reverify trigger. (Crypto forgets banned peers by a
  maintenance sweep over `devices.status`, not through this flow — [`e2ee.md`](e2ee.md#bans-and-keys).)
- **Signed prekeys follow the fold.** `SetSignedPreKey` is valid iff its author device is ACTIVE
  and not cut off by a ban seal at that position and the signature verifies; the last valid one in
  canonical order (else the defining `AddDevice`'s SPK trio) is the device's current SPK, which the
  commit writes through `IdentityWriter.setDeviceSignedPreKey` ([`e2ee.md`](e2ee.md#spk-rotation)).
- **Device services follow the fold.** `SetDeviceServices` (docs/modules/headless/plan.md §9) is judged as
  `SetSignedPreKey` is: valid iff its author device is ACTIVE and unsealed at that position, the author is the
  subject, and the last valid one in canonical order is the device's list (`FoldDevice.servicesNodeId`). The commit
  writes it to `device_services`; tombstoning the device deletes its rows, and readers take only confirmed ACTIVE
  devices of ACTIVE accounts. An entry of a kind this version does not know is stored as it came, and read after an
  upgrade. A device publishes its list only through `DeviceServicesPublisher`, which keeps the ICE server from the
  settings and the push gateway from its setup side by side. The list is checked when decoded (bounded counts and sizes, `stun:`/`turn:`/`turns:`
  urls), so a malformed one is a forgery of a known kind.
- **The policy source follows the fold.** `SetNetworkPolicySource` ([`updates.md`](updates.md) §2.2) is admin-gated
  as `GrantAdmin` is: valid iff its author device is live and its account an effective admin, unsealed, at that
  position; a url that is neither empty nor https stays VERIFIED with no effect. The last valid one in canonical order
  is the network's (`FoldOutput.networkPolicySourceNodeId`). Nothing is stored: the projector publishes it as
  `GlobalEventProjector.networkPolicySource` on every commit (`Unfolded` until the first since start), and the policy
  loader follows it. It cannot stop delivery: a url that does not answer leaves the cached policy in force.
- **Account metadata follows the fold.** `UpdateAccountMetadata` has no target and no seals: its subject is the
  header's `senderAccountId`, so it can only ever change the author's own profile. It is valid iff its author device
  is ACTIVE and belongs to that account, the account is ACTIVE, and no ban seal voids it at that position. Shape rules
  are judged by the fold (`MetadataBounds`), not the decoder: keys match `[a-z0-9._-]{1,64}` and are unique within the
  event; text values and media refs are non-null (a whole replace has no removals); `"name"` is non-blank and within
  64 characters / 256 bytes. An ill-formed event is stored VERIFIED with no effect. The last valid one in canonical
  order wins and replaces the whole state (text entries and media together); dropping a key is the removal path, so
  there is no clear event. Media keys other than the hot set (`avatar`, `bg`) are committed as references the transfer
  path never fetches automatically.
    - **Commit:** `accounts.display_name` is the `"name"` entry, else the `AddAccount` name. The other text entries pass
      through `admitWithinBudget` to the `metadataBudgetBytes` network setting (2 KiB default, `FieldSource.NETWORK`),
      dropping whole keys past it and never truncating a value. This is receive-side and local (A2): the stored node
      keeps
      every entry, so trimming is a view, and a raised budget re-admits trimmed keys on the next re-fold. Entries go to
      `metadata_entries`, refs to `media_refs`, and the commit emits `AccountMetadataChanged(accountId)`.
    - **Hot media:** after the commit the publisher pushes the `avatar` and `bg` refs to the other ACTIVE GLOBAL member
      accounts; receivers pull them on `AccountMetadataChanged` (and at boot), only when the declared size is within the
      small-file cap and the MIME type is an image. Mechanics: [`spaces/spaces.md`](spaces/spaces.md) Module A.
- **Push targets follow the fold** ([`mobile/push-notifications.md`](mobile/push-notifications.md)). `SetPushTarget`
  has the rules of `SetDeviceServices` and is tracked apart from it: the last valid one in canonical order sets the
  device's push target, and one without a target clears it. A target of a kind this version does not know wins like any
  other, and is committed as no target (the device has moved to a target this version cannot use). Either way the event
  stays VERIFIED, so nothing after it waits on it.
    - **Commit:** `device_push_targets`, rewritten when the defining node moves, through
      `IdentityWriter.setDevicePushTarget`. A ban's tombstone deletes it, so a banned device is never woken. The commit
      emits `PushTargetChanged(deviceId)`, a ban included. Routing reads the target through `DeviceDirectory`, the
      orchestrator through `IdentityReader` (`getPushTarget`).
- **Commit is a merge, never a blind swap.** Preserve local-only fields:
  `is_local_account` / `is_local_device`, `reliability_score`, `last_seen_timestamp`,
  and the `signed_prekeys` table (a device's push target is chain-derived: `SetPushTarget`, above). Chain-derived fields: account pub key,
  `role` (`AccountRole`: MEMBER / ADMIN / OWNER — owner implies admin), status, display name; device keys, account
  binding, device_type, status — and the
  onion endpoint only for fresh/provisional rows (a live-updated onion on a confirmed row is
  preserved: Tor rotation has no chain event, so the fold must not clobber it).
- **Absence is ambiguous; the fold disambiguates.** A row present in the DB but absent from the fold
  output is either (a) *unverifiable* — its Add event was skipped (unreachable, incomplete ancestry,
  unresolvable author, or poisoned by a forged ancestor; stays PENDING) — leave untouched, or (b) *invalidated* — its
  Add event was processed and failed (explicit Remove, §3 seal, or per-position authorization;
  stored VERIFIED but ignored) — project the removal and emit the reversal `IdentityStateChange`.
  The fold knows which case applies; a gap must never cause (a) to be treated as (b).
- **Verdicts may flip PENDING → VERIFIED as the stored set grows** (gap closure, late siblings).
  REJECTED never flips (crypto facts are permanent). The commit overwrites chain-derived fields on
  every fold, so reversals are natural merges; `stateChanges` consumers must tolerate
  add-then-reverse sequences.
- Runs on **all nodes including headless relays** (relays need the projection for the 4d firewall).
  The global room syncs through the same gap machinery as any room.

## 8. Onboarding flow

The onboarding family is three roles a node can play, all fed by one BOOTSTRAP flow on the router
(`Router.bootstrapPackets`, dispatched consumer-side by payload kind — the same
per-packet-type/per-variant rule as `incomingMessages`/`MessagePayload`). `BootstrapPayload` kinds:
`INTRO` (sponsor→newcomer, AEAD), `INVITE` (newcomer→sponsor, **out-of-band QR/CLI only — never on
the wire**), `RECOVERY_REQUEST` (recovering device→mesh node, plaintext + account signature). The `BootstrapEnvelope`
header carries the **protection scheme** in plaintext (AAD-bound) — how to open
it — while the payload kind lives inside the payload, mirroring `MessageEnvelope.securityScheme` vs its
payload type; a wire-borne INVITE is rejected.

| Role      | Component                   | Lifecycle                                       | Modes       |
|-----------|-----------------------------|-------------------------------------------------|-------------|
| Newcomer  | `OnboardingProvider`        | ephemeral — disables at COMPLETE, secret burned | all         |
| Sponsor   | runtime `OnboardingService` | on-demand, interactive (QR scan)                | FULL_CLIENT |
| Responder | `RecoveryResponder`         | standing — serves others forever                | all         |

1. Newcomer generates keys locally (existing provisioning), displays QR: account/device keys, onion,
   account→device `key_signature`, **and a one-time shared secret**.
2. Sponsor scans, appends `AddAccount` + `AddDevice` back-to-back into the global DAG, broadcasts.
3. Sponsor sends the newcomer an **initiating packet** containing the sponsor's identity, protected
   with AEAD (ChaCha20-Poly1305) under a key derived (HKDF) from the QR shared secret. The secret:
    - never appears in the `AddDevice` event (that event is broadcast to the whole mesh, and mesh
      members learn the newcomer's onion from it during the vulnerable pre-sync window),
    - authenticates the sponsor out-of-band (the signature alone is circular — the sponsor's key
      arrives inside the very packet being authenticated; the secret breaks the circle),
    - is one-time; burn it after initial sync.
      Bidirectional QR was rejected: desktops often lack cameras.
4. Newcomer syncs the global room from the sponsor, folds, and joins the mesh. Impersonation value is
   bounded either way: events are signed and the newcomer finds the genesis through the sponsor's
   signature on its own addition (§3), so an attacker can only serve a stale or censored DAG.

### 8.1 Sponsor-side branch (automated from the invite)

`sponsorNewcomer(invite, admin)` derives everything from the payload — no GUI mode flag (two sources
of truth can disagree):

- `invite.account == null` → **add-device**: append `AddDevice` bound to the *sponsor's own* account
  (by §3 only devices of A may add to A, so the sponsor's local account **is** the target). `admin`
  is rejected here — the account exists and its status doesn't change on device-add.
- `invite.account != null` → **new account**: re-derive `accountId` from the account pub key, append
  `AddAccount` + `AddDevice` back-to-back (§3: same signer); when `admin == true` also append
  `GrantAdmin` — valid only if the *sponsor* holds an admin role at that fold position, so fail
  fast on the local role (the GUI shows the toggle only to admins). `GrantAdmin` is a separate event, never
  a field of `AddAccount` (the role is derived from the log, §1/§5). The sponsor writes no
  provisional row for the newcomer — the synchronous fold commit upserts the chain row
  directly, with the role derived from the fold (the `GrantAdmin` event when present).

### 8.2 Account recovery over the network (recovery key on a fresh device)

The device knows itself from the recovery key but no peers; the user supplies a mesh member's
**bootstrap endpoint** (`peerId` + onion + port — device id required so the standard `WRONG_TARGET`
check applies; a shared-string encoding comes later).

Three phases:

1. **Request** (newcomer → node): a `RECOVERY_REQUEST` payload — account (with pub key) + device +
   deviceType + onion + one-time `sharedSecret` + `accountSignature` (the **account signing key**
   over a canonical device binding, `accountSignedDeviceBindingBytes`). Queued through the outbox
   like every bootstrap packet, with the user-supplied composite endpoint (peerId + onion) as the
   endpoint override — no devices row needed for the target (`outbox`/`dedup` deliberately carry
   no FK to `devices`; the override is preferred over the DB lookup at dispatch). Disposition +
   short lifetime, as usual. The account key is online only on this fresh
   import (recovery-code import puts it in the keystore; wipe-after is future work).
   The secret's value here is not authentication (Tor delivery + the account sig already do that) but
   session binding: the reply is AEAD-bound to this specific request, gating stale/replayed intros —
   and it lets the reply reuse the *existing* `BootstrapIntroProtection`/`openIntro` path unchanged.
2. **Responder** (`RecoveryResponder`, standing on every node): verify the account signature
   (possession proof), check the account exists and is ACTIVE (a banned account must not re-enter),
   then **relay** — append `AddDevice` carrying the same signature as `key_signature` (the §3
   account-key branch, §3), fold, and **then** reply. The ordering is what removes all the "mess":
   the intro's `dagHead` already includes the newcomer's `AddDevice`, so the newcomer syncs and finds
   itself in the chain; the responder's device row for the newcomer is chain-derived (no manual
   provisional inserts, no out-of-projector writes); the newcomer's sync requests verify against that
   row. Any member can respond — the authorization is the account signature, not responder rank.
3. **Newcomer**: standard intro path — seed the responder's provisional rows, sync GLOBAL up to
   `dagHead`, find its own AddDevice, burn the secret, COMPLETE.

Convergence: a request replayed to several nodes yields duplicate `AddDevice`s for one device_id —
§3's duplicate rule converges (first in canonical order valid, rest invalid). Responder DoS (accepts
but refuses to relay) shows up as "no AddDevice for me in the synced DAG" → retry another endpoint.
Refuse-while-own-onboarding-active: a mid-onboarding node is a poor sync seed, so the responder
declines during that transient window (the request retries elsewhere).

### 8.3 Known seams (accepted)

- The intro/request is ACKed on handler `Success` *before* the orchestrator role acts — a failed
  persist or relay is invisible to the ACK. Deliberate, no sink-callback seam: policy refusals are
  answered pre-emit in the handler (own-session decline and non-ACTIVE account → DECLINED NACK,
  unknown account → Deferred so the sender's retry re-runs the check), and the newcomer's persisted
  session deadline (burn + TIMED_OUT) is the backstop for everything after the emit.
- `INVITE` is out-of-band only; `BootstrapEnvelope.init` rejects it on the wire.
- A timed-out newcomer's `AddDevice` outlives it: the sponsor published before sending the
  intro, so the mesh keeps a chain row for a device that never joined (ACTIVE, never seen).
  Cleanup is an admin `removeDevice` — nobody's job today, accepted residue. The newcomer
  itself lands in `ResetRequired(ONBOARDING_EXPIRED)` (live and, via the boot diagnoser,
  after restart) and retries with fresh keys — same-key retry would be an invalid duplicate
  `AddDevice` under §3.

## 9. Build order & test matrix

Order: **step 0 — GLOBAL room presence & membership** → typed codec → projector fold + commit →
`devices.status` migration → genesis wiring → onboarding handshake (last). The
`DefaultDagEngine` append-guard fix (refuse when the chainable frontier is empty but the room
holds messages) lands with the projector fold — a ban's vouching set is the frontier it
references (§3), so the newest-message fallback would silently narrow it.

**Step 0 — the GLOBAL room must exist as a real room.** Nothing today seeds the `rooms` row for
`RoomId.GLOBAL` (only a JVM test fixture inserts rooms). Consequences: because `messages.room_id`
keeps an FK to `rooms` and FKs are ON, real-DB global-event inserts would fail; `getLocalSeq(GLOBAL)`
would be null so `requestRangeSync` would early-return; `membersOfRoom(GLOBAL)` would be empty so gap
syncs would get zero candidates; and `selectLocalSeqNForRoomsOfPeer` would hide the global room from
pings. The projector's broadcast path also needs "all accounts" as the recipient list.

Decision (agreed): **the projector maintains `room_members` rows for the GLOBAL room** — on every
`AccountAdded` insert `(GLOBAL, account, MEMBER)`, on `AccountRemoved` delete. This keeps every
existing join/query (sync candidates, ping frontiers, broadcast) working unchanged — global-room
membership *is* chain-derived (every account is a member), so writing it in the commit is redundant
by choice but preserves the rest of the machinery with zero special-casing. A `rooms` row for
`RoomId.GLOBAL` (`type = GLOBAL_CONTROL`, `local_seq_n = -1`) must also be seeded once, idempotently
(DB init or boot), which alone fixes the `messages.room_id` FK and `local_seq_n` tracking.

The fold source is `findAllInRoom(GLOBAL)` — *all* messages, no `is_orphaned` /
`verification_state` filtering (§2: the fold is a pure function of the stored set) — topologically
sorted over `prevIds` edges in memory (fine at 20–40 users).

Negative tests (done-criteria d3). Verdict expectations follow the authenticity-only
discipline: ignored events are stored VERIFIED (authentic, no effect); only proven forgeries
are REJECTED:

- non-admin `GrantAdmin` ignored (stored VERIFIED, no effect);
- `AddDevice` to another member's existing account → ignored;
- `AddDevice` without prior `AddAccount` (same signer) → ignored;
- removed device's post-removal events ignored (stored VERIFIED, history preserved, no sync
  loop), pre-removal events still valid (branch not cut);
- duplicate device_id re-add after removal → ignored (tombstone stands);
- concurrent `GrantAdmin`/`RemoveAdmin` siblings converge to the same state on all nodes
  (the divergence case — most important);
- causality cycle (A→B→A) is unorderable → members replay last, ancestry stays incomplete;
- backdated `AddDevice` by a banned device (post-ban forgery relayed by a collaborating
  member) → ignored (direct, and via an intermediate device — the cascade case);
- backdated account-key `AddDevice` (branch-3 relay) for a removed account → ignored;
- `AddAccount` for a tombstoned (or already-active) account_id → ignored;
- sponsored members and account-key-added devices survive their sponsor's ban — including an
  owner-device ban via the own-account path (single-account recovery, no network reset);
- **device rotation (the regression test for §3's revision)**: ban the genesis device → its
  pre-ban *synced* adds survive with their device_ids intact — fails under the rejected
  absolute-invalidation drafts (§11);
- add concurrent with the ban (unsynced at ban time, arrives after) → ignored;
- backdated add positioned before D's own **self-removal** → ignored (discarded-phone flow);
- duplicate `RemoveDevice(D)`: each seals, so a self-ban backdated on top of a forgery does not vouch for it
  (`RevocationSealTest`; the same for `RemoveAccount` and `RemoveAdmin`);
- add parked as an orphan on the banner's node at ban time → outside the vouching
  set → ignored;
- cascade-ban: a survivor E dies to `RemoveDevice(E)`, never to a second `RemoveDevice(D)`;
- backdated counter-ban → **both devices banned** (mutual destruction); honest sequential
  duel → first mover wins; non-admin forged counter-ban → ignored, banner untouched;
  counter-ban of the banner's sibling device → killed by the seal, banner untouched;
  counter-ban against the owner's devices → ignored (owner exempt), attacker's ban stands alone;
- backdated counter-demotion → **both accounts demoted** (mutual destruction); demote then
  re-grant → admin restored, post-re-grant acts valid; backdated `GrantAdmin` by a demoted
  admin → ignored; `RemoveAdmin` / admin-gated `RemoveAccount` / `RemoveDevice` targeting the
  owner or the owner's devices → ignored (stored VERIFIED, no effect);
- owner handover → successor admin + owner atomically, leaver tombstoned with its devices,
  `OwnerTransferred` emitted; handover without a valid successor (missing, unknown, tombstoned,
  self, or device-less) → ignored whole, owner stays; non-owner `RemoveAccount` carrying a
  successor → ignored whole; competing handovers → first in canonical order wins; backdated
  handover by a banned owner device → void by the ban seal (the no-op ban still seals, rule 1);
- owner removing their own last device without the recovery key → refused at the service layer (`RecoveryKeyRequired`;
  the fold would honor it — self-harm prevention, not authorization);
- 6.2 granter cycle (ban the banner's authority source via a stale-frontier fork, all
  grant-derived accounts) → the honest fixpoint on every node (attacker banned, granter banned
  as seal collateral, banner's adminship intact);
- crypto-forgery poisons descendants: child of a REJECTED node stays PENDING (never folds),
  no tombstone;
- forged genesis root → generic PENDING (loser), its private branch unreachable → PENDING,
  never admin; honest post-forgery events chaining off both roots fold normally;
- PENDING verdict under incomplete ancestry flips VERIFIED on gap closure; REJECTED never
  flips.

## 10. Implemented substrate & open items

- **Implemented** (assumed by this doc): `reverifyPendingFor` / `reverifyAllPending`,
  `DagEngine.verificationStateChanges`, GUI rejection handling (skip REJECTED at ingest; drop
  already-displayed items on PENDING/VERIFIED → REJECTED via `VerificationStateChange`).
  Global-room PENDING events are not touched by reverify (the projector folds them).
- **Wired since**: the `DeviceAdded` → `reverifyPendingFor` hook and the boot sweep (`reverifyAllPending`), both in
  `GlobalEventProjector`.
- Relay eviction policy for banned devices' queued packets (§5 — decide when implementing 4d).
- Push notifications: built ([`mobile/push-notifications.md`](mobile/push-notifications.md)).

## 11. Alternatives considered (sprint 4 — fold & revocation semantics)

- **Fold-everything** (fold all stored messages regardless of ancestry): rejected — the fold was
  the odd one out evaluating a graph the append path refuses to build on (`selectRoomFrontier` never chains off
  unverifiable ancestry). Superseded by the
  chainable-graph unification (§2): one notion of the verified DAG, evaluated by the fold. The
  old freeze objection (a permanently lost event freezes the control plane) was weaker than
  written — with the multi-parent DAG a lost event parks only its own branch.
- **Prefix/reachability fold as originally rejected** (fold only what chains back to genesis,
  rejected for the freeze reason above): reinstated in the chainable-graph form — the freeze
  case is branch-local, convergence is preserved, and the phantom-parent backdating variant (forge an add referencing a
  parent id that never exists anywhere) is closed by it.
- **Matrix-style forking** (append forks at the *complete* frontier): deferred. It gives every new
  event a complete, verifiable ancestry — sound verdicts even after permanent loss — but done
  properly it requires `prevIds[]` parent sets with merge events (a single-`prevId` tree fragments
  authority: a ban could never cross branches), a wire protocol change, frontier computation in
  append, and branch-aware sync (the scalar `local_seq_n` ping comparison cannot see divergent
  branches at equal lamport). The pure-function fold captures its survival property at fold-logic
  cost only; revisit `prevIds[]` if the mesh outgrows the linear model (the fold rule generalizes:
  "fold iff parent folded, else provisional").
- **Eliminating the relay path** (relays may only add devices to their own account): rejected —
  breaks branch-2/3 onboarding and recovery, and does not stop the actual attack: the relay's
  authorship is transport, not authorization (the account key is), and the ban evasion is a
  backdated *branch-1* add, which stays legal under that rule.
- **Absolute (position-independent) invalidation of the banned device's adds** — two drafts:
  unscoped (a ban kills *all* AddDevices authored by the banned device; resets the whole
  network when a prolific sponsor is banned) and branch-1-scoped (only own-account adds; still
  kills the rotation scenario): rejected. Rotation counterexample: the genesis phone
  branch-1-adds the PC and sponsors the new phone; banning the old phone kills both → zero
  active devices → recovery-key re-onboard of every survivor with fresh device_ids and cache
  loss. Routine device rotation must not require the recovery key. Superseded by the
  ancestry-scoped seal (§3): the ban voids exactly the authorizations the banner never vouched
  for, and the banner explicitly curates (cascade-ban) what it did vouch for.
- **First-in-canonical-order for opposing revocations** (a backdated counter-ban/counter-demotion
  sorts first and wins): rejected — it lets the attacker survive by construction; the whole
  point of the forgery is to sort first. Superseded by mutual destruction (§3): concurrent
  opposing pairs both stand. Cost accepted: any revoked admin/sibling can drag its revoker's
  device down (griefing over spying), recoverable by third admins — except against the owner,
  which is exempt (counter-revocations targeting the owner fail authorization and form no
  pair): keeping a repair path under forgery duels outweighs symmetric griefing there.
- **Both-void for opposing revocations** (concurrent pair cancels out): rejected — same outcome
  as first-wins for the attacker (it survives). Only mutual destruction preserves the invariant
  that a landed revocation always removes its target.
- **Expiry-based admin leases** (grants expire unless re-asserted; revocation by timeout instead
  of events): rejected — expiry needs a trusted clock and wall-clock is node-local, so lease
  verdicts would diverge across nodes. Revocation stays event-sourced.
- **Fixpoint enumeration with maximal-revocation tie-break** (compute all self-consistent
  fold outcomes, pick the one with most revocations in effect): adopted in loop form, not by
  enumeration — the restart loop detects a repeated revocation-state (oscillation, §6.2) and
  keeps the visited fixpoint with the most revocations in effect (ties: canonical node
  order). No enumeration is needed because the loop only ever visits states reachable by
  carrying discoveries forward. The contested-principal-loses doctrine (§1) is the intent;
  the pair rules are its depth-1 instance, the oscillation tie-break its general form.
- **Witness co-signatures / freshness proofs on AddDevice** (valid only if countersigned by k
  members within a window): rejected — requires members online (offline-first design), and
  witness timestamps are self-declared → convergence risk.
- **Total order / consensus for the global room**: rejected — heavy, conflicts with offline
  store-and-forward. Note: the deferred `prevIds[]` merge-event model (above) is unrelated to
  the cut — the cut needs ancestry only, which the current multi-parent append already
  provides; the rule generalizes unchanged if that model is ever adopted.
- **2-of-n account-device authorization for adds** (a device-add needs two account devices):
  rejected — fails exactly at single-device accounts, which is where rotation starts.
- **Enforcement-layer-only** (accept the smuggled device in the fold; let the sprint-5b key
  rotation exclude it): rejected — divergent recipient sets per node; the firewall,
  banned-source check, and relay selection all read the projection; the fold is the single
  source of truth.
- **Irrevocable genesis admin** (the pre-OWNER design: genesis `is_admin` irrevocable,
  genesis devices admin-bannable): rejected for longevity — the creator could never leave,
  and an admin cohort could ban every genesis device, leaving a permanently device-less,
  unable-to-act genesis admin behind a hollow "no zero-admin network" guarantee. Superseded
  by the OWNER slot (§3): genesis is owner by definition, the owner hands over atomically to
  a successor, and owner devices are unbannable by admins — the repair path is real, not nominal.
- **Admin-removable owner devices**: rejected — a compromised admin cohort could permanently
  lock out an owner who hasn't kept the recovery key (device bans are terminal), and mutual
  destruction would let any revoked admin drag the repair path down with them. The residual (a compromised *owner*
  device is unbannable by admins) is bounded by self-service: the owner
  removes their own devices, or recovers via the account key on a fresh device (branch 3 works
  while old devices are still ACTIVE) and self-removes the stolen one.
- **Owner-absence dead-man's switch** (admins may remove a device-less owner after N days, as
  a lockout escape): rejected — needs a trusted clock; same verdict as expiry-based admin
  leases above (node-local wall-clock diverges verdicts). The self-inflicted lockout (owner
  removes all own devices + loses the recovery key → the slot points at an inert, irrevocable
  account forever) is the accepted residual; admins keep functioning, so the network survives
  with a vestigial owner. Mitigation is the service-layer recovery-key gate, not the fold.
- **Chain-level recovery-key proof on last-device removal** (a signature field on `RemoveDevice`
  verified by the fold): rejected as over-engineering — the threat is self-harm, not attack, so
  the proof lives at the service layer (`verifyRecoveryKey` + `RecoveryKeyRequired`), where a
  bypass bricks only the caller's own account. The event stays unchanged.
- **Handover to a device-less successor**: rejected (fail-closed) — an ACTIVE account with no
  devices is inert and can only return via its own recovery key (branch 3; branch 1 needs an
  existing device), so handing the slot to it risks a soft-lock behind an account that may never
  come back. The fold requires ≥1 ACTIVE device at position; the service mirrors it fail-fast (`InvalidSuccessor`).
- **Shared `RoomMemberRole` for the account role** (rename + reuse): rejected — sibling enum (`AccountRole`) instead,
  per the sibling-folds doctrine (`room events.md` §4): roles are
  tier policy vocabulary that may diverge, a shared enum would type-allow cross-tier mixups,
  and SQLDelight maps per column anyway, so sharing buys nothing. (`IdentityStatus` stays
  shared — removal semantics genuinely coincide there.)
- **Genesis-only rule-2 exemption** (exempt just the genesis self-introduction from the
  carried-tombstone kill): superseded — the successor-owner attack (forged backdated handover
  by the banned successor device vs the honest self-ban) oscillates through the identical
  mechanism, and the successor's sponsored intro has no structural pin. The uniform rule (carried-banned devices' intros
  are history, not re-entry) covers genesis and every
  successor; the genesisKey pin stays as the complementary link for cascade-banned (never explicitly banned) genesis
  devices, which keep the honest handover's sponsorship
  chain resolvable.
