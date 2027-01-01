# Room Events & Membership Fold — design decisions

This doc compiles the agreed design for chat-room membership as a room-DAG concern: the event
codec, the room fold, message validity semantics, the membership projection, and the
ping-threading fix for unknown-room sync. It extends the machinery of
[`global events.md`](global%20events.md) (canonical order, shadow state, seals, mutual
destruction, authenticity-only verdicts) to a second tier, and records why several simpler
designs were rejected. Written so implementation can resume without re-deriving the reasoning.

Status: implemented. The design below was written before most of it; the "As built" sections and §12–§13 record where the
code differs and win over the earlier text.

Related: [`guide.md`](../guide.md), [`e2ee.md`](e2ee.md), [`db schema.mmd`](../history/early-planning/db%20schema.mmd),
[`Synchronization diagram.mmd`](../history/early-planning/Synchronization%20diagram.mmd).

---

## 1. Problem & threat model

Three distinct "source" identities ride every message, and only one is authoritative:

| Layer    | Field                                                    | Meaning                                                          | Verified by                                                  |
|----------|----------------------------------------------------------|------------------------------------------------------------------|--------------------------------------------------------------|
| Packet   | `BinaryEnvelope.source`                                  | Immediate hop (relay re-wraps)                                   | Ban/unknown gate, dedup — sees the **relay**, not the author |
| Envelope | `MessageEnvelope.source`                                 | Transport sender (author on direct path, responder on sync path) | Envelope signature — proves the forwarder only               |
| Payload  | `senderAccountId` + `authorDeviceId` + `authorSignature` | DAG author                                                       | `classifyMessageAuthorship` — the only author proof          |

Payload level carries two author fields because they are claim + proof, not two authors:
`authorDeviceId` is the crypto principal (signature verifies against its key; device ids
rotate on re-add), `senderAccountId` is the stable principal (membership, display, typing
keys). The binding check (`getAccountIdForDevice(authorDeviceId) == accountId`, else
`INVALID`) prevents sibling-account spoofing.

The attacks that motivated this design:

- **Banned author via collaborator**: a banned device authors a payload; a collaborator (even
  a non-member) wraps it in a clean packet — the packet-level ban gate (`InboundEnvelopeProcessor`) sees only the
  collaborator and passes.
- **Stranger injection**: a never-member authors into a room id (unguessable UUIDs make this
  hard, but relaying launders transport).
- **Non-member sync target**: a peer requests sync for a room it has no right to see — closed
  by the landed responder gate.

Transport-layer forwarder checks cannot close the first two: store-and-forward relays are
legitimately non-members (picked by reliability score, no room filter), and sync responders
legitimately forward other authors' messages. The fix is payload-level: room membership
authorization on the *author*, derived from the room DAG itself — surfaced as render-time
flags over the fold projection (§3): content smuggles nothing (E2EE), so the flags carry
the information a verdict would.

## 2. Core model

> **`DIRECT` rooms** (DMs, [`friends/friends.md`](friends/friends.md)): the room id is derived from the account pair, not from the genesis, and the membership is frozen at the pair. See §13. An account's room with itself is in §14.

- **Room membership lives in the room DAG**, not in live tables. `room_members` becomes a
  materialized projection of the room event log (exactly as `accounts`/`devices` are
  projections of GLOBAL). A room fold is the sole writer of chain-derived membership.
- **Principals are accounts only.** Membership, roles, and authorization targets are
  account-level. Authorship verification stays device-level (payload signature + account
  binding via `classifyMessageAuthorship`); device misbehavior (bans, rotation) is the global
  tier's job and is invisible to the room fold.
- **The room owner slot: creator at genesis, transferable by a deterministic handover.** The
  fold's shadow state carries one owner account (the `RoomCreated` author initially). The
  owner is an irrevocable admin — `RemoveAdmin` and admin-gated `MemberRemove` targeting the
  owner are ignored — so mutual-destruction collateral (§4) can never strip the room of its
  repair path. Non-owner admins may always self-leave: the owner invariant guarantees a
  remaining admin, so no gate is needed. The owner's own exit is the handover: a
  `MemberRemove(self)` carrying `successorAccountId`, honored only in that shape, valid iff
  the successor is not the leaver and not `BANNED` at position (in a space's control room the successor must be
  `ACTIVE`;
  in any other room it need not be a member at all: the handover creates or reactivates its row, admitted at the
  handover node by the old owner); the activation is a widening of the successor's membership, so a concurrent
  removal or ban attempt on the successor (even one ignored for targeting the owner) voids the whole handover; on
  success the successor becomes admin + owner atomically and the self-leave seals the leaver's backdated
  admin-gated acts like any `MemberRemove`. Fail closed on every bad shape: owner self-leave
  without a valid successor → ignored (owner stays); any other `MemberRemove` carrying a
  successor (non-owner, or targeting another member) → ignored whole (the field is
  owner-only — no smuggling). One event, not a separate handover kind: a single atomic
  transition, no zero- or two-owner window; if two handovers ever compete, first in canonical
  order wins (the second's author is no longer a member at position). The projection maps the
  owner slot to a new `RoomMemberRole.OWNER` (single instance; enum + adapter addition over
  the TEXT column, no table migration) — a genuine role, unlike the rejected `REMOVED`-as-role (§11); the owner implies
  admin authority in the fold, so the projection never shows `OWNER`
  on a removed row.
- **`roomId` is self-certifying**: derived from the genesis node
  (`roomId = uuidFromHash(SHA-256("YapYapRoomIdV1" || genesisMessageId))`, mirroring
  `peerIdFromPublicKey`). A forged genesis derives a *different* room id — hijacking an
  existing room is structurally impossible, and genesis competition (the global tier's
  most-descendants root selection) cannot occur. The fold asserts the derivation (`derivationOk`-style), like the global
  fold does for self-certifying ids.
- **Room fold = pure function of the stored room set alone.** Authenticity is precomputed
  into the stored `verification_state` column by the engine (§3): a `VERIFIED` row's
  `senderAccountId` is binding-checked (`classifyMessageAuthorship` verifies
  device↔account before `VALID`), `REJECTED` is sticky, `PENDING`→`VERIFIED` is monotone
  with the reverify hooks — so the fold consults no oracle and no live table; the GLOBAL
  dependence is absorbed into the column. **Authorization is purely
  intra-room** — admin status comes from the room fold's own shadow
  state, never from GLOBAL positions. The two DAGs share no ordering, so positional validity
  cannot cross them (this is why the creator-ACTIVE check was rejected, §11).
- **No account-status gate on `roomCreated`.** A genuine pre-ban room creation synced after a
  ban must verify (late-sync rule); a live-table check would kill it permanently; a positional
  check is impossible cross-DAG. Residual, accepted: a banned account can mint *new* rooms via
  a collaborator relay — ghost rooms. Bounded: self-certifying ids (no hijack), no access to
  existing rooms, E2EE keeps content opaque, firewall blocks direct traffic. Same doctrine as
  "mesh re-entry as a fresh account is open by design and grants no access to existing rooms."
- **`RoomId.GLOBAL` is exempt** from everything here (owned by the global projector, as today).

### Event types (`RoomEventPayload`, mirroring `GlobalEventPayload`)

| Event                                        | Carries                                                                         | Authorization (fold state at position)                                                                                                                                                                                               |
|----------------------------------------------|---------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `RoomCreated`                                | member account list, room name, type, optional space id, owner?, settings, bans | Genesis (`prevIds == []`); valid signature + the author's device resolves (authenticity — member-level, §2 no-status-gate); member-list targets, bans and the space id are ungated in the fold, deferred only at the projection (§5) |
| `MemberAdd`                                  | target account id, cause?                                                       | Author's account `is_admin` at position (seal-subject); ignored in a control room                                                                                                                                                    |
| `MemberRemove`                               | target account id, optional successor (owner handover), cause?                  | Admin-gated for others (owner irrevocable); own-account leave always allowed; owner's own leave requires a valid successor                                                                                                           |
| `AddAdmin`                                   | target account id, cause?                                                       | Admin-gated (seal-subject)                                                                                                                                                                                                           |
| `RemoveAdmin`                                | target account id, cause?                                                       | Admin-gated (seal-subject); owner irrevocable                                                                                                                                                                                        |
| `MemberInvite` (6)                           | target, cause?                                                                  | Admin-gated; target neither `ACTIVE` nor `BANNED` (§12)                                                                                                                                                                              |
| `MemberJoin` (7)                             | empty — the author joins                                                        | The author `INVITED` at position, or the join policy open at position; never while `BANNED`                                                                                                                                          |
| `MemberBan` (8)                              | target, cause?                                                                  | Admin-gated (seal-subject); the owner is unbannable                                                                                                                                                                                  |
| `MemberUnban` (9)                            | target, cause?                                                                  | Admin-gated; target `BANNED`                                                                                                                                                                                                         |
| `SetAccess` (10)                             | target, extra bits, cause?                                                      | Admin-gated; target `ACTIVE`                                                                                                                                                                                                         |
| `SettingSet` (11)                            | key, value?, cause?                                                             | Admin-gated; in a control room `archived` is owner-only                                                                                                                                                                              |
| `SpaceMetadataSet` (12) … `RoleDeleted` (21) | the control-room vocabulary (§12)                                               | Admin-gated; control rooms only (stored and ignored elsewhere)                                                                                                                                                                       |

Every room event body ends in an optional `WireExtensions` block (an empty block is not written; a body ending where
it would start reads as empty; a present block holds at least one entry). Each kind keeps unknown tags
(`unknownExtensions`) and re-encodes them. An unknown room type value decodes to the local-only
`RoomType.UNSUPPORTED`: the room folds normally, the GUI hides it behind an "update to open" entry, and this device
never builds one. `RoomType.UNKNOWN` (the provisional pre-genesis marker) is local-only too; local-only values are
never written and never matched on decode.

Codec style mirrors `SystemPayload`/`GlobalEventPayload`: sealed interface, kind byte,
encode/decode per type, carried inside a new `DagPayload.RoomEvent` variant (`DagPayloadType.ROOM_EVENT(3)`).
Protocol note: old nodes fail decode on the new payload
type and NACK `DECODE_FAILED` without storing — acceptable pre-fleet; bump nothing, document it.

## 3. Message validity — authenticity-only verdicts, membership as flags

> **`DIRECT` rooms** (DMs, [`friends/friends.md`](friends/friends.md)): a node by an account outside the pair is `REJECTED` from its bytes alone; a DM may hold several geneses. See §13.

Verdicts copy the global tier's discipline exactly: **authorization never touches the
verdict** — the global fold stores ignored authorization failures as `VERIFIED` and
reserves `REJECTED` for proven forgery, and proven forgeries are permanent crypto facts (which is why `VERIFIED` never
flips there). Rooms get the same discipline with a simpler
justification: **no self-reference**. GLOBAL must defer verdicts to its projector because
global authorship is defined by the global fold itself (the live tables are its own
committed output, stale at ingest — the engine literally cannot answer); room messages
verify against *foreign* state — the GLOBAL projection, already committed, unaffected by
the room's ingest. So the engine is the **sole verdict writer for every room message**
(`Text` and `RoomEvent` alike), at ingest:

| Crypto + structure (engine, at ingest)                                              | Verdict                                 |
|-------------------------------------------------------------------------------------|-----------------------------------------|
| undecodable `RoomEvent` bytes of a known kind and body version / wrong payload type | `REJECTED` (never flips)                |
| non-`RoomCreated` with `prevIds == []` (forged genesis structure)                   | `REJECTED` (never flips)                |
| `roomId` derivation mismatch on the `RoomCreated` node                              | `REJECTED` (never flips)                |
| bad signature / binding mismatch (`classifyMessageAuthorship` INVALID)              | `REJECTED` (never flips)                |
| author device unknown globally (`UNKNOWN_AUTHOR`)                                   | `PENDING` (reverify on `DeviceAdded`)   |
| author device is a headless relay (`DeviceType.HEADLESS`, docs/modules/headless/plan.md §5) | `REJECTED` (a type never changes)       |
| authentic, but an unknown event kind or body version, or unknown node type byte     | `UNSUPPORTED` (re-judged after upgrade) |
| authentic                                                                           | `VERIFIED`                              |

`UNSUPPORTED` comes from the engine's `structuralCheck` before the genesis rule, but authorship still decides: a node
this device cannot fully read where the fold might read it (spaces.md §C.10) is judged on its readable header and
signature, so a forgery is `REJECTED` and an unknown author `PENDING`, and only an authentic node is `UNSUPPORTED`.
Relevance is per DAG: a room reads only `ROOM_EVENT` nodes, so an unreadable `GLOBAL_EVENT` in a room is judged by
authorship alone. An `UNSUPPORTED` node is stored, advertised and served, never folded, never chainable and never
rendered; its descendants are born incomplete like the children of a `PENDING` node, with no gap rows. `REJECTED`
covers only kinds and body versions this device knows, plus forgeries. A boot sweep
(`DagEngine.reverifyAllUnsupported()`, run by the room projector's boot before its full re-fold of every room)
re-classifies every `UNSUPPORTED` row with the current decoders; a row that becomes `VERIFIED` releases its descendants
through the ancestry cascade and the room projector re-folds on the verdict change. Content the fold never reads
(`Text`, `Call`, `Reaction`) with an unknown body version is
`UNREADABLE`, `VERIFIED` and chainable (message-storage.md §2). A `Pin` with an unknown body version is `UNSUPPORTED`
like any node the fold reads: the fold judges pins (§4).

The `RoomEvent` additions to the engine's existing `Text` classification are all
message-local: decode the event bytes (the engine already reads the kind byte for the
structural rule); the genesis derivation check (`roomId == roomIdFromGenesis(messageId)`
on the `RoomCreated` node itself — self-certifying, so a property of that node alone;
non-genesis messages need no check: a wrong id is just a different room). Ignored,
sealed, unreachable and poisoned events all store `VERIFIED` — authorization is the
fold's business and never touches the verdict.

Membership is **render-time policy over the projection** (generalized per access bit in §12: the paragraph below is
the `READ` case) — and the boundary is the
removal node's ancestor closure (the member era: the same boundary as the bounded
sync serve, §6): what we serve a removed member is what we show of them.
`ACTIVE` row → renders; `REMOVED` row → renders only inside the closure of the
row's `removal_node_id`; no row → hidden (the stranger-injection case — no
provenance at all; content is E2EE-opaque anyway, so the hide is defense-in-depth,
not a confidentiality boundary); room not folded yet → no rows → hidden until the
fold's `stateChanges` re-render. The rule is enforced in SQL
(`selectRenderablePageDesc` / `selectRenderableAmong` in `Message.sq` — one recursive
CTE over `message_parents` joined against `room_members`, shared by the window
pages, `roomPreview`, and the single-message live-ingest check), so hidden rows
never leave the DB: no per-message ancestry computation in Kotlin, no stored flags,
no pagination holes, nothing for the GUI to re-derive. (The earlier badge-only
design and its `messageDisplayPolicy` function are superseded — §11.)

- The closure closes the backdated window for display: a backdated forgery chains
  onto pre-removal tips but is not itself an ancestor of the removal node, so it
  hides — alongside the provably-post-removal subset (descendants of the removal
  node). What stays visible of a removed author is exactly the history the room
  absorbed: anything anyone replied to pre-removal is transitively inside the
  closure, so there are no dangling replies. The accepted collateral is the
  concurrent legit window (in-flight or relay-held messages at removal time hide
  too) — reversible on re-add (the row flips `ACTIVE` and everything renders
  again), verdict-neutral throughout (stored `VERIFIED`, chainable, served).
- Orphans from removed authors hide unconditionally: the closure is rooted at a
  chainable removal node, whose ancestry is complete by construction — only
  ancestry-complete history is reachable from it, so no explicit orphan predicate
  is needed, and no orphan can chain *into* the closure (it is frozen at the
  removal node). ACTIVE-author orphans still render with gap warnings (sprint-2 UX).
- Sealed-out adds never count → no row ever → hidden (the §4 collateral case intact).
- Re-add after removal → row back to `ACTIVE` (full recompute per fold commit); the
  projection and the flags can never disagree (same source).
- Negative test (done-criteria d3): out-of-closure content is never returned by any
  render path — page, preview, live window insert, notification event — each path
  its own test (the CTE text is duplicated across the named queries; SQLDelight has
  no fragments).
- Chainability: frontier = own-`VERIFIED` ∧ flag everywhere (`Message.sq`
  `selectRoomFrontier`). The flag is verdict-aware: ancestors present AND `VERIFIED`
  (same-room). An authentic message with a `PENDING`/`REJECTED` ancestor is `VERIFIED`
  on its own merits but never chainable — poisoned tips quarantine (never referenced,
  dead branches) instead of poisoning the fold. Harmless: stored regardless
  (store-don't-drop), being a parent launders nothing, and the covering antichain
  self-collapses over the chainable tips. Keeping forger tips out of the frontier is
  what the flag buys, without any verdict-flip machinery (§11).
- Advertisement vs serving: advertisement is policy (ping frontiers never promote
  poisoned tips), serving is convergence (the responder serves stored garbage so the
  requester can close holds — `SyncPayloadProvider` stays verdict-blind deliberately).
- Pre-genesis events need no special casing: missing genesis → missing ancestors →
  orphan → `ancestry_complete = 0` → not chainable — the same path `Text` orphans take
  today.
- The projector writes **zero** verdicts — not just simplicity, an oscillation trap:
  fold-written `PENDING` (e.g. for unreachable nodes) would be flipped back to `VERIFIED`
  by the reverify hooks (engine authenticity) and re-`PENDING`ed by the next fold,
  forever. Single writer kills the class.

Structural rules:

- **Only `RoomCreated` may have `prevIds == []` in a chat room.** A non-`RoomCreated`
  empty-`prevIds` payload is a forged genesis attempt → fail closed at the engine (`REJECTED`), never the gap machinery
  (it would otherwise not be an orphan).
- **`ensureRoomExists` on ingest** (idempotent `INSERT OR IGNORE`) — unblocks the
  `messages.room_id` FK for pre-genesis orphans. Today only GLOBAL is seeded.
- Poisoning is completeness-internal, superseding the earlier fold-internal draft: in
  rooms the engine enforces it via the verdict-aware flag (child of a `REJECTED` node is
  born incomplete and never promotes — the freeze-DoS closure); in GLOBAL the fold
  enforces it walk-internally (inline eligibility: reachable ∧ all ancestors `VERIFIED`).
  The *stored* verdict is untouched (authenticity-only: own bytes only, never flips down;
  `REJECTED` sticky, `PENDING`→`VERIFIED`/`REJECTED` monotone), so each descendant is
  judged on its own merits — a member's reply to garbage is a `VERIFIED` message with
  flag false (never chainable); the garbage hides by flag. Covering-antichain pressure
  is why distrust cannot be transitive content-distrust (it would brick rooms — honest
  appends are forced onto frontier tips): distrust lives in authority (the fold set),
  content judged on its own merits.
- Backdating tolerance stays the doctrine: a removed member's backdated message is
  cryptographically indistinguishable from a legitimate pre-removal message that syncs
  late, and the latter *must* verify. Content exercises no authority, so there is nothing
  to seal (seals exist in the global tier because revoked principals smuggle *authority*;
  here they can only smuggle content, which the badge/hide flags surface).

## 4. The fold — a sibling of the global fold, minus the device tier

The global fold's complexity is concentrated in revocation-of- *authority* vs backdating:
`foldToFixpoint`, `mutuallyRevoked`, `sealed`, `effectiveAdmin`, oscillation ranking. Rooms
need that machinery's doctrine (admins are grant-derived) with a smaller principal model —
written fresh, not copied (below):

| Global tier                                                                          | Room tier                                                                                                                                       |
|--------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| Device bans (full-scope terminal seals) + demotions (interval-scoped)                | **Demotion seals only** — one seal kind, the interval-scoped reversible one                                                                     |
| Branch 1/2/3 `AddDevice`, `key_signature` binding, cascade-ban source sets           | Gone — `MemberAdd` has one admin-gated path                                                                                                     |
| Genesis competition (most-descendants root selection)                                | Structurally dead — self-certifying `roomId` admits exactly one genesis per room                                                                |
| `mutuallyRevoked` / `sealed` / `effectiveAdmin` / fixpoint loop / revocation ranking | **Rewritten fresh, same doctrine** — simpler: accounts-only, `revokesPrincipal` is a plain target match; kept honest by the paired fuzzers (§4) |
| `RemoveDevice(own)` / `RemoveAccount(own)`                                           | `MemberRemove(self)` — own-account op, untouched by seals; the owner's variant is the handover (§2)                                             |
| `GrantAdmin` / `RemoveAdmin` / `RemoveDevice(other)` / `RemoveAccount(other)`        | `AddAdmin` / `RemoveAdmin` / `MemberAdd` / `MemberRemove(other)` — admin-gated, seal-subject                                                    |

Shadow-effect discipline copies verbatim, one level down (verdicts are engine-assigned,
§3): authorization-invalid / sealed / duplicate events **ignored** (stored `VERIFIED`, no
shadow effect — policy failures never fork the chainable graph); unresolvable-author (`PENDING` rows),
incomplete-ancestry and poisoned rows are excluded from the fold set —
no shadow effect, stored verdict untouched.

**Sealed `MemberAdd` collateral (accepted, tested):** an innocent account added by a
backdating demoted admin — the add is sealed out, the account was never validly a member,
so it never gets a `room_members` row and its messages render "from non-member" (hidden by
default, §3). Same accepted collateral as the global
tier's "concurrent-but-unsynced admin events die — rare, re-doable by a surviving admin."

### Pins are judged at their position (validPins)

A `Pin` node (reactions and pins, [`spaces/spaces.md`](spaces/spaces.md) Module B) is walked in canonical order like an
`AddAdmin`, and is valid iff its author holds the `PIN` bit at that position (§12; admins and the owner hold every bit)
and no
demotion seal reaches it. Pins are
never mutually revoked, and a valid pin changes nothing else in the fold; `Text` and `Reaction` nodes ride the walk as
no-ops. The walk's output `validPins` holds the pins valid at their position; the committed set is the fixpoint's.
A pin outside the fold set (unknown author, incomplete ancestry, poisoned) is not judged at all.

The room fold's commit writes `messages.authorization` on pin rows only, and only where the verdict differs from the
stored one: `VALID` for a pin in `validPins`, `INVALID` otherwise, through `MessageRepository.updateAuthorization`,
which
also recomputes the affected mark groups in the same transaction. When any row changed, the commit emits
`RoomStateChange.AuthorizationChanged(roomId)`; the messaging service re-reads the marks of the open windows of that
room, so chips and the pinned list follow the verdict (spaces.md I29). Verdicts stay the engine's; the fold never
changes
a pin's `verification_state`.

`RoomEventProjector.publishPin` (the local admin's act, behind `MessagingService.pin`) appends the `Pin` node through
the
DAG engine, runs the same fold-and-commit path, and then broadcasts the node to every ACTIVE member. The pin is
therefore
judged in the local fold before it leaves the device; the honest client's `NotPermitted` pre-check is in the messaging
service, and the fold judges regardless.

### Sibling folds, not a shared kernel (decided)

The authenticity-only verdict decision (§3) removed most of what a shared kernel would
have shared: the room fold needs no `FoldCrypto` (the stored verdict column is the
authenticity digest, §2), writes no verdicts, has no device dimension, no bans, no author
cuts, no genesis competition. A `SealEngine<P>` with tier callbacks would be abstraction
outweighing the shared core — and its main cost, refactoring landed, fuzz-tested
`GlobalFold` mid-sprint, now buys nothing. What is shared:

- **Graph helpers** — `canonicalOrder`, `childAdjacency`, `ancestorClosures`
  (+ `reachableFrom`): pure functions over stored rows with zero tier logic; both projectors
  call them (mechanical extraction, no tier logic moves). Equivalence is still proven by
  the global dynamics fuzzer + projector tests run unchanged. `foldInputSet` diverges by
  tier and is NOT shared: room = stored-flag filter (the adapter feeds the filtered
  order — `VERIFIED` ∧ stored flag, all payload types; the filter is ancestor-closed
  because the flag requires every ancestor `VERIFIED`, so the order doubles as the
  fold set and no separate set exists; `Text` rows ride it as no-ops, no poison
  recompute); global = inline
  eligibility (`reachable` descent only, core checks `ancestors.all VERIFIED` in one
  topological pass).
- **The fixpoint driver** — `foldToFixpoint`, `RevocationState`, the revocation ranking,
  oscillation detection, genericized over the principal type: small, no callbacks, the
  one piece where an oscillation-handling fix lands once.
- **Doctrine + paired fuzzers** — the seal algebra (`mutuallyRevoked` / `sealed` /
  `effectiveAdmin`) is written fresh in the room fold, per the same doctrine but simpler:
  accounts-only; `revokesPrincipal` is a plain target match (no `RemoveAccount`
  device-cascade disjunction); no exemption-vs-cut split. The two implementations are
  kept honest by the paired dynamics fuzzers, not by shared code: **a seal fix lands in
  both folds and both fuzzers re-run.** The room fuzzer needs no crypto stub (the fold
  reads the verdict column — synthetic rows suffice).
- **Rule of three for the seal algebra**: a servers/room-grouping tier (§10) would be
  room-shaped; abstracting the room-tier seal algebra from two real instances then beats
  abstracting now from one real instance and one hypothetical.

Room fold shape: the input adapter maps stored rows to `(id, prevIds, author account =
senderAccountId` — trusted via §2 — `, decoded event, position)` over the filtered
order only (`VERIFIED` `RoomEvent`-and-`Text` rows with the stored flag set —
verdict-aware `ancestry_complete`: ancestors present AND `VERIFIED`, same-room —
engine-written at ingest, up-cascaded on reverify; poisoned descendants never promote).
The filter is ancestor-closed, so the order doubles as the fold set: no separate set,
no reachability pass (every filtered row descends from the `VERIFIED` genesis by
construction), no poison recompute. `Text` rows ride the order as no-ops (needed for
closures and canonical positions, never authority); the output =
shadow-state sets only (members with role/status, the owner slot,
the ever-validly-member set) — no verdict map is written (§3). GLOBAL mirrors this with
the writer flipped: the fold owns both columns (verdict = own bytes, flag = reachable ∧
ancestors `VERIFIED`, monotone false→true at commit); the engine never writes flags there.

### Confirmed: mutual destruction closes the removal-forgery attack

A removed member forging a backdated `RemoveAdmin`/`MemberRemove` against the admin who
removed them is closed by `mutuallyRevoked` exactly as in the global tier: the forged event
and the honest removal concurrently revoke each other's principals, so neither seals the
other — both land — the forger stays removed and the honest admin loses admin/membership
too. Rooms need only the demotion-seal half of the machinery (no ban path, no
liveness-outranks-authority split), and the collateral profile is strictly better: room
mutual destruction is *repairable* (re-grant/re-add by a surviving admin) where global bans
are terminal, and the owner slot (§2) guarantees such an admin always exists — the room can
never be left adminless by forgery. Room fuzzer oracle: the forger never ends a member in
the picked fixpoint; worst case both principals lose; the owner is never removed or demoted
by others; the owner slot is never empty.

Supporting decisions:

- **`MemberRemove` mints a seal and strips admin** — one seal kind, minted by both
  `MemberRemove` and `RemoveAdmin`; a removed admin's backdated `MemberAdd`/`AddAdmin` sorts
  before the removal, outside its ancestry → sealed out (the collateral case above depends
  on this). Every one of them seals, also one that finds its target out already: otherwise an admin
  vouches for a backdated act by leaving on top of it, dated before the honest removal. Only the
  removal of a former owner who is already out adds nothing to the handover's own seal.
- **Re-add starts as `MEMBER`** — admin never resurrects on `MemberAdd` (the room-tier
  analogue of the global tier's fresh-key-set re-entry).
- **Never-admin removed members cannot run the attack** — their forged admin-gated events
  are authorization-invalid at position → ignored; the mutual machinery only ever fires
  between (ex-)admins.

**Global-ban interaction (decided — room sovereignty, §10):** the room fold ignores global
bans entirely; practical exile is the firewall plus a manual `MemberRemove` by surviving
room admins.

## 5. Projection & storage

> **`DIRECT` rooms** (DMs, [`friends/friends.md`](friends/friends.md)): the pair's relation is projected into `room_relations`; a block is the other account's `REMOVED` row. See §13.

- `room_members` = projection of the fold output, **with rows retained on removal**: a
  `status` column (`ACTIVE`/`REMOVED`, and `INVITED`/`BANNED` since §12) alongside the role (`OWNER`/`ADMIN`/`MEMBER`) —
  removal is a status, not a role (§11) — plus a `removal_node_id` column (nullable
  UUID): the defining (last honored) `MemberRemove` node per REMOVED member, the removal
  boundary for the bounded sync serve and the ping-contradiction re-push (§6 as built).
  Null on ACTIVE rows and on GLOBAL rows (no room-DAG removal exists there).
  Schema change, freely doable (no live DBs). Every *access* reader filters
  `ACTIVE` — the sprint-4 sync gate (`roomsOfPeer`), ping frontier
  snapshots, `DefaultMessagingService` fan-out, sync candidate resolution — so
  `MemberRemove` cuts sync access at the removal boundary: full serve for ACTIVE
  members, member-era history plus the removal event itself for REMOVED members (the bounded serve, §6 as built),
  generic NACK for never-members. The GUI member/flag queries read all
  rows (status is the badge/hide distinction, §3). The room fold is the sole writer of
  chat rows (including the boundary column); GLOBAL rows follow the same status semantics (`REMOVED` retained, never
  deleted) with the global projector as their sole writer. Every access reader (`roomsOfPeer` first among them) filters
  `ACTIVE`, so removal cuts sync access from
  the first `REMOVED` row — including the GLOBAL projector's own tombstone path, whose
  callers' devices may still be ACTIVE.
- Commit is a merge for the `rooms` row (name/type from genesis; preserve local-only fields if
  any appear) and a recompute for `room_members` (full recompute per commit — role +
  status + removal node from the fold's shadow state; `joined_timestamp` is recomputable or dropped from
  semantics; the commit asserts the boundary invariant: `removal_node_id` is non-null on every `REMOVED` row and null on
  every `ACTIVE` one, and optional on `BANNED` / `INVITED` rows, §12). The same transaction writes the effective and
  extra
  bits, the `cause_node_id`, the non-`READ` boundaries (`room_access_boundaries`, replaced per room) and the room's
  settings columns. One fold's whole output (the room row, members, boundaries, a control room's catalog, the
  per-subject metadata and the pin verdicts) is committed in one database transaction through `RoomFoldStore`, so a
  reader never sees new members with an old catalog; each table is still written by its owning store
  (`DefaultRoomFoldStore` calls the repositories' non-suspend `*Now` writers). The provisional row
  minted by
   ingest-time `ensureRoomExists` (type `RoomType.UNKNOWN`, empty name — a local-only
   provisional marker, never on the wire: the `RoomCreated` codec rejects the type, and
   `RoomService` filters `UNKNOWN` rooms from the GUI-facing room list until the
   genesis commit overwrites it) is merged via a targeted
  update — not `INSERT OR REPLACE`, which would clobber local-only columns. `space_id` is
  genesis-declared: the fold commit writes `RoomCreated.spaceId` verbatim (null for a standalone room), no local writer
  sets it. It is a
  claim, not a reference (no foreign key, no `spaces` table): whether the room belongs to the space is the link rule,
  checked at read ([`spaces/spaces.md`](spaces/spaces.md) §C.1).
- **Projection deferral for unknown accounts** (the `room_members.account_id` FK stays):
  the fold counts unknown members normally (sovereignty + purity — account existence is
  GLOBAL sync state and must not gate fold authorization; a tombstoned account keeps its
  row, so its membership still counts and Option B's collateral cannot arrive through this
  door). Only the **commit** defers rows for accounts not yet in `accounts`; every
  GLOBAL-commit re-fold re-attempts them, so rows land as soon as identity does. Deferred
  rows are unobservable in the interim: every device-joined path (`roomsOfPeer`, fan-out
  via device resolution) needs devices, and devices imply the account row (`AddAccount` +
  `AddDevice` travel together in GLOBAL). The projection converges; no fork.
- Re-fold triggers: room insert (orphan creation included), gap closed, any
  `verificationStateChanges` in the room (reverify flips `PENDING` first — a fold
  reading a stale `PENDING` just gives no shadow effect until the next trigger
  recomputes), GLOBAL commit (lands deferred member rows), once at boot. Per-room mutex
  with `allChatRoomIds()` sweep (one room's fold never blocks another's); no genesis in
  store → skip commit (pre-genesis orphans fold only once the genesis lands). Full re-fold
  per trigger — correct and cheap at 20–40 users, same argument as `global events.md §2`.
- Verdict wiring (§3 — much smaller than the earlier re-classify plan):
    - The engine classifies every room message at ingest (`Text` exactly as today;
      `RoomEvent` = `classifyMessageAuthorship` + decode + structural + derivation
      checks). No defer branch; no new repository queries. The engine is the sole verdict
      writer for every room message, and writes both columns there: verdict = own bytes,
      flag = verdict-aware ancestry (present + same-room + complete + `VERIFIED` parents;
      cross-room prevId = missing parent → orphan+hold, and holds close same-room only —
      the hold survives the referenced id arriving in its own room). `refreshAncestryDown`
      up-cascades on gap closure; reverify up-cascades on `PENDING`→`VERIFIED` (engine mutex,
      before emit). Monotone up-only; no down-cascade needed (`PENDING` already blocks at birth).
    - The existing reverify hooks (`reverifyPendingFor` on `DeviceAdded`, boot
      `reverifyAllPending`) are unchanged and complete — they cover `RoomEvent` uniformly
      with `Text`.
    - The room projector writes zero verdicts and zero flags (flags are engine-owned in
      rooms); flags re-query the projection on fold `stateChanges`. GLOBAL is the mirror:
      the global projector writes verdicts + flags (monotone false→true), the engine never
      writes flags there (ingest inserts provisional false; `refreshAncestryDown` clears
       `is_orphaned` only). The earlier re-classify machinery (pending-by-room query,
       `refreshAncestryDown` re-classify, fold-commit re-classify) is deleted from the
       plan: membership never touches verdicts, so nothing re-classifies.
- **Read direction (binding).** The engine is the sole writer of message rows and
  exposes no reads — all lookups (GUI pages, sync, fold, diagnostics) go through
  the persistence repositories, each owning its table: `MessageRepository` for
  messages (including the render-policy queries), `CausalHoldRepository` for
  gaps, `RoomRepository` for membership.

## 6. Sync & discovery — ping threading

> **`DIRECT` rooms** (DMs, [`friends/friends.md`](friends/friends.md)): a blocked account is served everything but the block and its descendants, is advertised the frontier of that set, and gets no removal re-push. See §13.

Problem today: `frontiers` carries `(roomId, tips)` with the sender discarded (`PingProvider.handlePing` →
`DefaultOrchestrator` collector → `requestFrontierSync`). A ping
advertising room `R` is the pinger's assertion that *we* are in `R` (frontiers are
`roomsOfPeer(recipient)`-filtered), so from the responder's perspective the requester is a
member and the responder gate passes — but on our side an unknown room yields
`candidateAccountsFor(R) = membersOfRoom(unknown) = ∅`, so the pending sync row exists and
retries forever without ever being sent (`pickNextDevice == null` → backoff loop).

Fix:

1. **Resolve the sender to an account in the router.** `PingProvider.handlePing` holds the
   authenticated `peerId` (post ban/unknown gate); resolve via
   `ctx.identityResolver.getAccountIdForDevice(peerId)` and emit
   `(senderAccount, roomId, tips)` on `frontiers` (peerId keeps flowing to
   `peerAvailabilityRegistry` separately, as today). Account granularity is correct:
   `PendingSyncRow.candidateAccounts` and the message pull processor's
   `getAllPeerDevicesForAccounts` are already account-keyed.
2. **Unknown room → candidates = [senderAccount].** In `requestFrontierSync`: room known →
   existing members-minus-local path; room unknown (no `rooms` row / no members) → the ping
   sender is the candidate. Skip (and log) when the account is unresolvable — the row is not
   created; a later ping re-triggers once identity lands.
3. **Accumulate candidates across pings (extension).** Multiple devices/accounts may ping
   about the same unknown room before we hold its genesis. When a pending sync row already
   exists for `(room, target)`, append the newly seen account to its candidates (insert-if-absent; needs
   `PendingSyncRepository.addCandidateAccounts`). Redundancy speeds
   up the genesis fetch and survives one candidate being offline. Multi-device senders of one
   account dedup naturally. Known-room pings keep current behavior (sender is a member per
   our own projection, already a candidate).
4. **No responder-side exemption.** The gate reads the projection: a responder that has
   folded our `MemberAdd` serves us; fold-lag → generic NACK → convergence via
   the as-built mechanisms (§6 "As built"): the NACKed row keeps the responder
   as a candidate (append-only), the responder's next ping about the room
   re-opens it (inert-gated re-open), and an offline responder was never
   attempt-marked so its return accelerates the row straight into a re-ask (same convergence as the onboarding fold-lag
   case). Relay deposits and direct pushes are
   unaffected — discovery is push (creator sends `RoomCreated` + `MemberAdd` to the invitee),
   then normal frontier sync takes over.
5. Unrelated but adjacent TODO while touching this area: prune unsolvable pending-sync rows (the message pull processor
   `TODO`), which candidate accumulation makes more attractive to keep
   bounded.

### As built (sprint 4) — deltas from the plan above

The plan's core landed, plus four extensions and two decided TODOs. The unifying
rule that replaced items 2–3 above:

> **A pending sync row's candidates = members-at-mint ∪ accumulated evidence ∪
> refreshed members**, where evidence is any authenticated account that handed
> us room content or asserted room membership. All accumulation is append-only
> (`INSERT OR IGNORE`), never replace — one trigger's candidates never evict
> another's.

- **Universal ping-sender accumulation (replaces item 3's known/unknown
  split).** The ping sender is *always* a candidate for the rows its signal
  re-triggers — known rooms included. Item 3's "already a candidate" assumption
  is false exactly when it matters: at the start of an existing-room invite
  chase, our fold knows only the genesis member list, while the sender's
  membership event is part of the very history we're chasing. The ping is the
  certificate "my projection has you in this room" (the frontier filter), so
  the sender is always safe to ask; in the common case the append is a no-op.
- **Message-author candidates.** `processBecameOrphan` appends the orphan's
  `senderAccountId` to the minted rows (and to the room's existing rows, same
  universal rule). The author appended on their chainable frontier, so they
  hold the full ancestry — the one identity guaranteed to hold what the rows
  chase. Verdict-blind, like the rest of serving: a forger as candidate costs
  one NACK and nothing more. This and the ping accumulation jointly dissolve
  the invite-chase deadlock (existing room, later-added admin as adder, all
  genesis-list members lagging): the adder is both author and ping sender of
  everything the invitee first sees, so the rows are askable from the start.
- **Forwarder-as-candidate — deferred.** The `MessageEnvelope` sender (author on direct path, responder on sync path —
  never a relay) was analyzed
  and dropped: on direct/relay paths it *is* the author; in steady-state
  known-room sync the responder is already a member-candidate; in chase cases
  ping accumulation re-lands it within one ping interval, with author
  candidates content-perfect in the interim. Its unique coverage is a
  ≤ one-interval window — observe first. Revisit trigger: continuation rows
  idling on author NACK rounds during unknown-room history chases — plus the
  removed-member gap case below (a stale removed side's orphan-minted rows carry
  only the removal author as candidate; a long-unreachable author stalls its
  convergence, and the re-push's forwarder is exactly the missing third evidence
  source). If it lands,
  the shape is known and additive (resolve at the handler, `InboundMessage`
  through the pipeline, `forwarderAccountId` on the result — a third evidence
  source, nothing else moves).
- **Ping-contradiction re-open (the fold-lag recovery).** A ping about room R
  from device D is D's assertion that its projection has us in R —
  contradicting D's own gate-NACK — so the NACK is treated as stale: D is
  removed from R's *inert* rows' attempted sets (rows with no eligible device
  left). Gated on inertness deliberately: routine pings (every ~5 min, all
  shared rooms, probes and replies alike) would otherwise clear attempted
  mid-round and collapse rotation, letting the tier-preferred device hog every
  request while other candidates are never asked. The re-open is the
  evidence-gated version of the deferred blind re-ask: the ping is the proof a
  NACK is stale, and the backoff cap bounds the proof-triggered rate. No
  acceleration on re-open (the backoff schedule stays the rate governor; the
  existing accelerate-on-online composes with it naturally).
- **Membership refresh + boot sweep.** `SyncCoordinator.refreshCandidatesFor`
  re-appends the room's current ACTIVE members (minus local) to all its live
  rows — wired to the room projector's `stateChanges` (any change type; the
  boot `RoomCommitted` self-heals restarts) and to the global projector's
  `IdentityStateChange` for `RoomId.GLOBAL` only, plus an explicit boot sweep
  over `allChatRoomIds() + GLOBAL` (the global boot baseline is silent, so the
  sweep is the only cover for accounts that arrived while offline). Deferred
  member rows landing on GLOBAL-commit surface as `MemberAdded` through the
  room projector, so they ride the same path. Removals never prune candidates:
  the responder gate checks the *requester's* membership, not its own, so a
  removed member still serves.
- **When a missing message is asked for.** A new row waits `syncGracePeriod` (60 s), since a push may still bring its
  message. What an answer reveals doesn't wait: responders serve `syncMaxMessages` (50) at a time, newest first, so the
  parents a page leaves missing are the next page, which nobody pushes. Once the message that was asked for is here (it
  ends its page), the room's rows still in their grace are asked for at once (`MessageCarrier.hurrySyncs`). A newcomer's
  first sync after the sponsor's intro skips the grace too. Before 2026-12-28 every page, then of 20, waited it out, and joining a
  network with some 120 global events took over five minutes on a fast direct link.
- **Layering principle (binding).** Every device-granular pending-sync
  lifecycle op lives at the point where the authenticated device id arrives,
  all in the routing layer: mark-attempted on NACK, accelerate-on-online,
  re-open-on-ping. The orchestrator is account-level end-to-end — no device id
  crosses into it. Identity resolution (`getAccountIdForDevice`) happens in the
  handlers, following the `TypingIndicator` precedent.
- **Prune TODO — decided: backoff, never age-prune.** An all-NACK row wakes on
  `RouterConfig.candidateRetryDelay` (exponential, 1h cap — one cheap query per interval) and is
  pruned only structurally (stale target). Age-based pruning would not cause a
  rediscovery loop (there is no timer-based rediscovery — only new traffic
  referencing the id re-mints rows) but silent chase-loss: the orphan and its
  holds stay, nothing ever asks for them again. The blind re-ask is subsumed
  by the re-open hook above.
- **Sync-limits TODO — decided: truncate, never refuse.** The target is always
  collected first (BFS root), partial batches converge via the hold-minted
  rows (each delivered message reveals its own gaps), and re-sent known
  messages dedup on ingest — so truncation is merely wasteful, never
  incorrect. Refuse was rejected: the requester cannot know which frontier
  subset lies on the target's descent path (that is exactly the unknown), and a
  refusal NACK would wrongly mark a peer attempted that may hold the messages.
  The bound is a DoS guard (appends reference the whole frontier, so the
  covering antichain stays tiny), not a paging mechanism.

Residuals (accepted): the boot-sweep race (the sweep may read the member set
before a still-running boot fold commits offline-arrived rows — self-heals on
the next change; an airtight version would need a boot-completion signal, not
worth the surface); fold-lag NACKs from members whose fold lags ours (narrow
post-add window, self-heals via the mechanisms above — §6.4's "retry covers
it" now names them: universal accumulation, accelerate-on-return for
never-marked devices, re-open-on-ping for NACKed ones).

### As built (8.7 + removal convergence) — deltas from §8 item 7

Item 7 landed with one shape change and one scope addition (the removed-member
dead zone, found while designing the courtesy push).

- **Append path as built.** The prescribed `MessageDraft.RoomCreated` became a
  dedicated engine method instead — `DagEngine.createRoom(RoomCreatedDraft)`:
  `append(roomId, draft)` takes a roomId that is meaningless for a genesis, and
  the `createGenesis` invariant ("the caller never supplies a roomId") argues
  for the separate method. The engine mints the id, derives, `ensureRoomExists`
  for the messages FK, stores VERIFIED + ancestry-complete, and refuses a
  derived room that already holds messages (`RoomAlreadyExists` — defensive
  second-genesis guard). `MessageDraft.RoomEvent` covers the four admin ops; a
  smuggled `RoomCreated` is rejected as a programming error. The projector
  publish mirrors `DefaultGlobalEventProjector.publish` exactly — append →
  synchronous `foldAndCommit` → broadcast to the folded ACTIVE set (local
  appends bypass `pipeline.ingestResults`, so the inline fold is load-bearing,
  same reason as global). The fold's synchronous output is what makes the
  single-path fan-out work: a just-added member is already ACTIVE in the
  projection, a just-removed one already excluded. `DefaultRoomService`
  implements the ops over it (`addMember`/`removeMember`/`grantAdmin`/
  `revokeAdmin`/`leaveRoom(roomId, successor?)`) with the refusal taxonomy in
  `RoomServiceTypes.kt`; unknown-member pre-checks double as the projection-
  deferral guard for fan-out (a deferred row would miss the push). GUI exposure
  stays last, as planned.
- **Courtesy pushes (removal notice) and the history push.** `MemberRemove` and `MemberBan` push the removal node to
  the target, unconditionally and dedup-safe (the fold just excluded them from the ACTIVE fan-out, so without this they
  would never hear at all); a `MemberJoin` also goes to its candidates, and the joiner files gap rows for its parents
  through `requestFrontierSync` (the join bypasses the inbound pipeline, so the projector announces it on
  `publishedJoins` and the sync coordinator files the rows; they keep the normal grace). `createRoom`
  needs no courtesy leg — the common
  broadcast to the genesis member list covers it. A member that joins or is added holds nothing of the room (or only
  what it held before a removal), and its membership node is an orphan that folds nothing until every ancestor has
  arrived, so pulling alone would make a (re-)grant wait out `syncGracePeriod`. Pushes are primary and the gap pull is
  the backup, on one path for every room and every trigger: when the fold makes an account `ACTIVE` in any room but the
  global one, the devices of the account that authorised the membership (`RoomHistoryPush`) push it the room's
  history. The fold records, on the member that becomes `ACTIVE`, the node that admitted it and the accounts that
  authorised that: the author of the `MemberAdd` (of the genesis, for the initial members), the author (s) of the valid
  `MemberInvite`s a `MemberJoin` answered, or the room owner for a join under an open policy. The record is replaced
  when the member re-enters `ACTIVE` and cleared when it leaves; `RoomStateChange.MemberAdded` carries it with the
  member's previous removal node (the row's boundary before the commit), so a device decides from the change alone
  whether it pushes, before it loads anything. What is pushed is every stored DAG node, of any payload kind, in the
  ancestor closure of the admitting node (inclusive) minus the closure of that previous removal or ban (its device
  already holds that part), one SQL query (`MessageRepository.findAncestorClosure`), the newest
  `OrchestratorConfig.historyPushMax` of them, oldest first in canonical order so each chains on arrival. Every device
  of an authorising account may push (a node already held is a no-op); anything beyond the cap is left to the ordinary
  gap pull.
- **The removed-member dead zone (found, then closed).** A removed member's
  device gets no push (out of the fan-out), no ping (members filter it out of
  advertised frontiers), and no pull (gate NACK) — a stale device diverges
  silently, including our own devices after a self-leave. The ping frontier
  filter is recipient-based (`roomsOfPeer(recipient)`), so the stale device
  keeps *sending* pings about the room to current members even though it never *receives* any — that outbound
  advertisement is the beacon. Two changes use it:
- **Shared-room ping filter.** `latestRoomFrontiers` advertises a room iff *both* sides are ACTIVE members
  (`roomsOfPeer(recipient)` ∩ own rooms).
  Independently the right semantics for a frontier advertisement; and it makes
  the re-push below self-extinguishing — a converged device stops advertising
  the room. GLOBAL unaffected (the local account is ACTIVE there).
- **Ping-contradiction re-push (the mirror of the re-open hook).** A ping
  advertising R from a device whose account is REMOVED in R per our fold is
  D's assertion that its projection still tracks R as a live shared room —
  contradicting our fold — so the removal node is re-delivered to that device (`RemovalRePusher`, routing layer per the
  layering principle, device-
  granular via `OutboundMessenger.sendMessageToPeer`, per- (device, room) 1h
  backoff, dedup-safe, store-and-forward). The loop converges: re-push →
  the node orphans at a behind target → sync rows mint with the removal author (an ACTIVE member) as candidate → the
  bounded serve below fills the gap →
  the node chains → the target's fold flips its own row → it drops the room
  from its advertisements → re-pushes stop. Self-leave is symmetric with zero
  extra machinery (our stale device pings our converged device; the gate
  serves our own account the closure of our own self-removal). Re-add needs no
  special case either: status flips ACTIVE, the contradiction stops firing,
  and the device converges as an ordinary lagging member.
- **Bounded serve (removal cuts at the boundary, not at the door).** The gate
  is now a trichotomy: ACTIVE → full serve as today; REMOVED row → the
  ancestor closure of the requester's latest removal node (member-era history
  plus the removal event itself — everything they legitimately held, nothing
  after); no row → generic NACK, unchanged. This is *required*, not optional:
  the courtesy node orphans at a behind target, and the gap between its
  frontier and the removal node's parents must be servable or the node sits
  orphaned forever. No leak (never-member stays NACK; the removal target
  learning of its own removal reveals nothing to strangers), and §5's "cuts
  sync access" narrows accordingly. The REMOVED branch walks from the removal
  node itself with `knownIds` pruning — the bound is structural (the walk cannot
  leave the member-era closure), so no bound set is materialized at all; the
  ACTIVE branch keeps the missing-targets walk. Shared facts stay in the shared
  layer: the engine exposes no reads, so routing reads the repositories, never
  the orchestrator (same reason the boundary id lives in the projection column
  rather than behind a provider interface, which would also have created a
  projector↔router construction cycle).

Residuals (accepted): gap-row candidates are author-only — the re-pushing
member cannot mint the stale side's rows, so a long-unreachable removal author
stalls convergence (the forwarder-as-candidate revisit trigger above, now
concrete); true partitions (a device that never again exchanges a ping with
any room member) stay stale — same class as any partition residual, self-heals
on first contact; multiple folded members may re-push simultaneously (dedup
absorbs it, backoff bounds the drip).

### As built (sync split) — deltas from the above

The sync pieces above moved along the layer line (see [`guide.md`](../guide.md) §4 and §6); the behavior is unchanged
unless noted.

- The serve gate (`DefaultSyncPayloadProvider`) and the frontier provider moved to `orchestrator/sync` and work per
  requesting **account**; the router declares them as `SyncPayloadProvider` / `FrontierSnapshotProvider`.
- Attempt state (`attempts`, `next_attempt_at`, attempted devices) moved from `pending_syncs` to the router's
  `sync_attempts` / `sync_declined_devices`. A sync request now goes through the outbox and asks for a disposition;
  a decline is a `DECLINED` NACK (the legacy `SyncNack` envelope is gone). Only
  devices with an open link are asked (the "online but unlinked" tier is gone); an unanswered attempt
  (`syncAttemptTimeout`) is not a decline, it just lets the next candidate go first.
- The re-open hook (`reopenAttemptedPeerForRoom`) became `Router.reopenSync(syncId, account)`, called by the sync
  coordinator for the pinged room's syncs; the inertness gate is unchanged but clears the whole account's devices.
- The ping-contradiction re-push (`RemovalRePusher`) moved into the sync coordinator. It re-delivers to the **account**
  via `Router.sendMessage` (its converged devices dedup it), with the backoff per (account, room).

## 7. The unsolicited-messages check — dropped

Recap (so it is not re-derived): the forwarder/solicitation check proposed accepting
non-author-forwarded payloads only when they matched an outstanding request (pending sync
row / causal hold / ping-learned tip), with direct-author traffic exempt. It was a
transport-level *proxy* for the missing payload-level authorization. With membership in the
fold projection, the verdict is a function of the payload and the GLOBAL projection, and the
membership flags of the fold's output — the forwarder is irrelevant,
and every threat it targeted is closed (§1 table → §3). A hard block is also
forbidden: store-don't-drop (§6 of `global events.md`) means unsolicited messages must be
stored and judged, never refused, and relay deposits are unsolicited by definition.

**Survivor (post-PoC):** a provenance bit (solicited vs. unsolicited) plumbed from the
inbound handler, as policy metadata for rate limiting, GUI "unexpected message" surfacing,
and incident forensics. Never a drop condition.

## 8. Build order & work items

Order is just-in-time: codec and ingest land first (no fold dependencies); the
global-fold parts are extracted when the fold work reaches for them — never copied —
each extraction its own commit with the equivalence proof attached. Prep (landed before
8.4): engine verdict-aware flag in rooms + provisional-false GLOBAL ingest, GLOBAL fold
reachable + inline eligibility with projector-owned flag promotion, sync trichotomy
comment. No extraction in prep — global first, `fold/graph/` stays deferred:

1. **Codec**: `RoomEventPayload` (5 kinds; `MemberRemove` carries the optional successor),
   `DagPayload.RoomEvent` variant, `DagPayloadType.ROOM_EVENT(3)`,
   `roomIdFromGenesis` derivation + engine-side genesis assertion (§3).
2. **Ingest substrate**: `ensureRoomExists` on ingest; engine-side classification of
   `RoomEvent` payloads (decode / structural genesis rule / derivation + the existing
   `classifyMessageAuthorship` path, §3); `RoomMemberRole.OWNER` + the
   `room_members.status` schema change (§5). Provisional rows use `RoomType.UNKNOWN`
   (§5); `removeMember` stays as the GLOBAL-tier op (the global projector owns GLOBAL
   rows — chat rows flip status via the room projector in step 4, never DELETE).
3. **Room fold core (fresh)**: accounts-only shadow state (role/status + owner slot +
   ever-member set), seal functions per the global doctrine (simpler — §4), the fixpoint
   loop, fold-set via the stored verdict-aware flag (no poison recompute — §3/§4), no
   crypto oracles (the verdict column is the input). Dynamics fuzzer: room world generator
   + oracle, no crypto stub (§4). **Extract-on-demand (deferred past prep)**:
   when the fold or projector reaches for a global-fold part —
   the graph helpers (`canonicalOrder`, `childAdjacency`, `ancestorClosures`,
   `reachableFrom`), the fixpoint driver if the room restart loop matches the global
   shape — extract it at that moment, as its own mechanical commit, proven by the global
   dynamics fuzzer (20k seeds) + projector tests run **unchanged**. Never copy instead
   of extracting: the drift risk the sibling-folds decision accepted (§4) is bounded by
   exactly this discipline. Shared boundary (decided in prep): `foldInputSet` diverges —
   room = stored-flag filter, global = inline eligibility — and is never shared; only the
   pure graph helpers move.
4. **Room projector**: fold source `findAllInRoom(roomId)` per room (pure function of the
   stored set; adapter feeds the filtered order — `VERIFIED` ∧ flag, all payload
   types, §4); commit the
   `rooms` merge + the `room_members` recompute (status + roles; deferral for unknown
   accounts, §5); `stateChanges` flow; per-room mutex over `allChatRoomIds()` with re-fold
   triggers (§5); no genesis → skip commit; zero verdict/flag writes; global-ban interaction
   per the §10 decision.
5. **Flags & GUI wiring**: the display policy lives in the render queries
    (`selectRenderablePageDesc` / `selectRenderableAmong` in `Message.sq`) — the
    earlier `messageDisplayPolicy` function is deleted; the window pages,
    `roomPreview`, and the live ingest check all read renderable rows only, and
    `RoomService`'s status read serves the member list + removal banner (never
    message visibility). `MessagingService.sendTextMessage` refuses with
    `NOT_A_MEMBER` when the local row is `REMOVED` (no row keeps the previous
    behavior); typing indicators from non-`ACTIVE` senders are ignored inbound
    (outbound already fans out `ACTIVE`-only); membership-reader queries filter
    `ACTIVE`; negative tests for the hide-policy (done-criteria d3); reverify-hook
    regression (unchanged behavior).
6. **Ping threading** (§6 as built): flow type change `(senderAccount, roomFrontiers)` through
   `MessageCarrier.frontiers` / `PingProvider` / `DefaultOrchestrator` collector /
   `SyncCoordinator.requestFrontierSync` (nullable sender; onboarding passes
   none); unknown-room candidates + skip-and-log for unresolvable senders;
   universal ping-sender accumulation; message-author candidates;
   `addCandidateAccounts` / `appendCandidateAccountsForRoom` /
   `reopenAttemptedPeerForRoom` on `PendingSyncRepository` (the last with the
   inertness gate); `refreshCandidatesFor` + projector collectors + boot sweep;
   exponential backoff on the null-device path (the prune TODO, decided).
7. **Append path** — landed; see §6 as built (8.7 + removal convergence). Deltas from
   the plan as written here: the prescribed `MessageDraft.RoomCreated` became
   `DagEngine.createRoom(RoomCreatedDraft)` (dedicated engine method — the roomId
   parameter of `append` is meaningless for a genesis); plus the courtesy pushes,
   the bounded serve, the re-push hook and the shared-room ping filter, which
   were found while designing the removal notice. `MemberAdd`/`MemberRemove`/
   `AddAdmin`/`RemoveAdmin` appends via the
   room-event projector's publish path (mirroring `DefaultGlobalEventProjector.publish`);
   `RoomService` membership ops (`addMember`/`removeMember`/`grantAdmin`/`revokeAdmin`/
   `leaveRoom`), refusals in `RoomServiceTypes.kt`, outcomes as the shared `Outcome`.
   GUI exposure last (fold supports admins from day one; the GUI toggles come after
   membership + messaging work end-to-end).
8. **Tests** (§9) — including the sprint-4 negative-test discipline (done-criteria d3).

## 9. Test matrix

Ported from `global events.md §9` (verdict expectations follow the authenticity-only
discipline) plus room-specific cases:

- non-admin `MemberAdd` → ignored (stored `VERIFIED`, no effect, no projection row);
- backdated `MemberAdd` by demoted admin → sealed out; the added account never gets a
  `room_members` row; its messages render "from non-member" (the collateral case,
  explicitly tested);
- mutual destruction: removed member's backdated counter-`RemoveAdmin`/counter-
  `MemberRemove` against the removing admin → forger stays removed, the honest admin
  also loses admin/membership (repairable via the owner); forged removal/demotion
  targeting the owner → ignored, no collateral;
- owner handover: owner self-leave with a member successor → atomic transfer (successor
  admin + irrevocable; leaver removed + sealed); owner self-leave without a successor →
  ignored (owner stays); successor banned, or is the leaver → ignored; successor not a member → becomes the `ACTIVE`
  owner (an ordinary room; ignored in a control room); successor concurrently removed or banned → ignored; non-owner
  `MemberRemove` carrying a successor → ignored whole; two competing handovers → first in
  canonical order wins; re-added member starts `MEMBER` (no admin resurrection);
- concurrent `AddAdmin`/`RemoveAdmin` siblings converge identically on all nodes;
- backdated counter-demotion → both demoted (mutual destruction); demote → re-grant →
  post-grant acts valid;
- engine classification at ingest: undecodable `RoomEvent` bytes → `REJECTED`;
  non-`RoomCreated` with `prevIds == []` → `REJECTED`, no gap machinery; `roomId`
  derivation mismatch on `RoomCreated` → `REJECTED`; unknown author → `PENDING` →
  `DeviceAdded` reverify flips (regression: `RoomEvent` covered uniformly with `Text`);
  `REJECTED` never flips;
- unknown-room message → verdict immediate (authenticity); the orphan machinery gates
  chainability; genesis arrives → fold runs → flags resolve member / non-member — both
  branches; the projector never writes a verdict (regression: no reverify ping-pong);
- verdict-aware flag: child of a `REJECTED` node is born incomplete and never promotes
  (freeze-DoS: next admin event still lands on the remaining frontier); child of a
  `PENDING` (unknown-author) node is born incomplete, promotes on `DeviceAdded` reverify
  up-cascade; cross-room prevId → orphan+hold, surviving the referenced id arriving in
  its own room; `refreshAncestryDown` clears orphan flags but never flags in GLOBAL;
  GLOBAL remote ingest lands flag false → fold promotes monotone false→true; reachable
  graft on a `PENDING` root stays `PENDING`, never frontier;
- removed member: in-closure messages → `VERIFIED` + renders (member-era history);
  out-of-closure messages (post-removal, backdated, concurrent, orphan) → `VERIFIED` +
  stored + chainable + served, but never returned by any render path (page, preview,
  live window insert, notification event — each path its own negative test);
  removed-author orphan stays hidden after chaining (the closure is frozen at the
  removal node) and renders on re-add (row `ACTIVE` again — nothing lost); member
  replies descending from hidden messages render normally (no collateral);
  never-member author → `VERIFIED` + no row → hidden by default (negative test:
  never rendered as normal);
- local send refusal + typing: REMOVED local row → `sendMessage` refuses
  `NOT_A_MEMBER` before any write (nothing appended, no fan-out); no row keeps
  the previous behavior; typing indicators from removed or never-member senders
  are ignored inbound (outbound already fans out `ACTIVE`-only);
- projection: removed members keep `REMOVED` rows (badge source) carrying the defining
  removal node (the removal boundary — re-add clears it, a second removal overwrites it);
  access readers (`roomsOfPeer`, fan-out) filter
  `ACTIVE` — `MemberRemove` cuts sync at the boundary, not at the door: removed account's
  sync request → member-era history plus the removal event itself, nothing after (no oracle for never-members — still
  generic NACK); re-add → `ACTIVE` again;
- deferred rows: room folded with an unknown-account member → no `room_members` row;
  `AccountAdded` → re-fold → row lands; `roomsOfPeer` never matches an account before its
  devices exist;
- ghost room from a globally banned account: stored, folds, no crash, no effect on existing
  rooms;
- global ban of a room admin: sovereignty (§10) — room fold unaffected, the admin keeps
  room authority (banned-device resolution intact — `resolvePeerIdentityRecord` has no
  status check; the "from removed device" flag reads global `devices` status);
- ping with unknown room → sync row created with the pinger's account as candidate; second
  ping from a different account about the same room → candidate appended, deduped;
  unresolvable account → no row, retried on next ping;
  known-room ping sender appended to re-triggered rows (universal accumulation);
  orphan's author appended to minted rows; refresh appends later-added members
  while preserving ping-sender/author candidates (append-only negative test:
  unknown-room row keeps ping-sender candidates after the genesis lands);
  restart case → boot sweep refreshes without any `MemberAdded` event; GLOBAL
  row + `AccountAdded` → refreshed; ping from a NACKed device re-opens it on
  inert rows only (mid-round ping re-opens nothing — rotation preserved;
  re-open is room- and device-scoped); all-NACK row backs off exponentially (30s, 60s, …, 1h cap);
  ping advertising a room the sender's account was removed from → removal node
  re-pushed to that device (backoff-bounded, dedup-safe; silent once converged);
  shared-room ping filter: a converged removed member advertises nothing about the
  room (no rows minted from its frontiers, no re-push triggered); stale devices
  converge independently — each device's own pings trigger its own re-push,
  including our own devices after a self-leave;
- append path: `createRoom` publishes the genesis (derived id, creator OWNER,
  broadcast to the genesis list); `MemberAdd` broadcasts (the history reaches the
  target through `RoomHistoryPush`); `MemberRemove` broadcasts plus
  the removal courtesy to the target; non-admin op → local refusal, and
  published-and-ignored (stored `VERIFIED`, no shadow effect, no row — negative
  test); owner handover via `leaveRoom(successor)` end-to-end (atomic OWNER
  transfer; bad shapes refused); engine: genesis into a room that holds messages
  refused, `RoomCreated` via `append` rejected as a programming error;
- onboarding unaffected: GLOBAL exempt from the room fold; sponsor fold-lag → NACK → retry
  converges (regression from the sprint-4 analysis).

## 10. Open items

- **Residual (accepted): `PENDING`-author window.** Garbage authored by an unknown device is
  provably garbage only after identity lands (reverify flips it `REJECTED`, children stay
  incomplete). Bounded and pre-existing in GLOBAL; rooms inherit the same window via the
  engine flag (child born incomplete, never promotes off a `REJECTED` parent).
- **Global-ban interaction with room authority — decided: Option A, room sovereignty.** The
  room fold ignores global bans entirely; practical exile is the firewall plus a manual
  `MemberRemove` by surviving room admins. No collateral ("don't cut off the branch" holds; a
  banned owner's room keeps functioning). Option B (cross-DAG cut) rejected: voiding a
  tombstoned author's room events voids their *pre-ban* events too (no positional cross-DAG
  check exists), retroactively stripping a banned room admin's grants and potentially leaving
  the room adminless — structural collateral for a manual-cleanup cost. If that cost ever
  bites, the future is joining the DAGs — an anchoring semantics (room events carrying global
  tips or vice versa) creating the shared partial order positional checks need — never a
  live-table check; deliberately undesigned (it couples room verification to global ancestry
  completeness, re-opening the late-sync wounds §2's rules exist to avoid).
- `RoomMemberRole.ADMIN`/`OWNER` exposure in the GUI (fold supports both from the
  start; UI last).
- Servers / room-grouping tier — built as spaces (§12; the design is [`spaces/spaces.md`](spaces/spaces.md) Module C).
  The reservation of §2 is in use: `RoomCreated` carries an optional `spaceId` (a `SpaceId`, creator-declared at
  genesis, immutable — a room never moves between spaces). The room fold still never validates or consumes it; it
  feeds the `rooms.space_id` merge (§5), and the space's link rule (spaces.md §C.1) is the only judge of it. Null for a
  standalone room.
- E2EE is per-device-pair fan-out over the fold-derived member list (no sender keys were built,
  so membership changes need no key rotation — [`e2ee.md`](e2ee.md#bans-and-keys)).
- Provenance bit (§7) and unsolicited-traffic rate limiting — post-PoC.
- Prune unsolvable pending-sync rows (the message pull processor TODO) — **decided in
  sprint 4, see §6 "As built"**: backoff, never age-prune; the blind re-ask is
  subsumed by the ping-contradiction re-open. Candidate accumulation (now
  universal) and the membership refresh keep rows live instead.
- Old-node decode behavior for `ROOM_EVENT` (NACK `DECODE_FAILED`, not stored) — fine
  pre-fleet; revisit if any deployment exists before the codec ships.

## 11. Alternatives considered (and rejected)

- **Creator-only RBAC** (no admin grants): rejected — the server/multi-admin UX goal needs
  grant-derived admins, and grant-derived authority is exactly when the seal machinery
  becomes necessary; better to copy the developed, fuzzed logic than to invent a simpler one
  and re-derive seals later. Retained as the *degradation* if the fold copy slips a sprint:
  creator-only is a strict subset.
- **Live-table membership checks** (author ∈ `membersOfRoom` at ingest against a
  hand-maintained table): rejected — membership views diverge by sync timing, so hard
  verdicts fork the mesh permanently; and `REJECTED`-never-flips makes the fork
  unrepairable. Superseded by fold-derived membership where "member at position" is a pure
  function of the stored set.
- **`REMOVED` as a `RoomMemberRole` value**: rejected — removal is a status, not a role (same reason `devices.status` is
  not a `DeviceType`); the role column gains `OWNER`
  instead (§2). The earlier rejection of the `room_members.status` *column* is itself
  superseded: the column is now the chosen projection shape (§5) — the fold remains the
  sole writer, and the column is the render cache of the coarse member-at-some-point
  distinction (§3). What stays rejected is the column as the fold's *source* of
  membership truth (that was the live-table check, above).
- **Forwarder-membership check** (envelope author must be in the room): rejected — relays are
  legitimately non-members and sync forwarders are members only from *their* projection's
  view; breaks offline delivery, adds nothing once the author check is fold-derived.
- **Solicitation hard block** (drop messages we did not ask for): rejected — violates
  store-don't-drop (forks the mesh, re-creates neverending sync loops) and breaks relay
  deposits, which are unsolicited by definition. Superseded by payload-level verdicts; policy
  metadata only (§7).
- **Creator-ACTIVE gate on `RoomCreated`**: rejected — positional validity cannot cross DAGs (no shared ordering), and a
  live check permanently kills genuine pre-ban rooms synced late.
  Residual ghost-room minting accepted and bounded (§2).
- **Out-of-band membership seeding for the PoC GUI** (no protocol change, GUI writes
  `room_members` rows): viable ~20-line stopgap, rejected for the pre-GUI milestone only
  because the user-facing flows (create room, invite, kick) need `MemberAdd`/`MemberRemove`
  to function, and seeding would be thrown away. Keep as the emergency fallback if the fold
  slips past the GUI milestone.
- **Verbatim fold copy** (the original §4 plan): superseded — first by the `SealEngine`
  kernel, then by sibling folds (§4). The copy's real cost — seal-algebra fixes applied
  twice by hand — is answered by the paired fuzzers (both re-run on any seal fix) and
  the shared doctrine; residual drift risk is accepted, with the rule of three as the
  extraction trigger.
- **Shared `SealEngine<P>` kernel** (the second §4 plan): superseded by sibling folds —
  the authenticity-only verdict decision removed the shared components (crypto oracles,
  verdict skeleton/output, device dimension, author cuts), leaving too little common core
  to justify callback-based abstraction plus a mid-sprint refactor of the landed global
  fold. Revisit at the third room-shaped tier (§10).
- **Per-message positional membership in the verdict** (`membersAt` at position):
  superseded — first by the coarse flags + status column, then by the removal-closure
  boundary (§3): the boundary is not a per-message fold replay but one recursive CTE
  over stored edges, evaluated at render time inside the queries. It closes the
  backdated window for display (backdated forgeries sit outside the closure) at the
  accepted cost of the concurrent legit window (reversible on re-add,
  verdict-neutral). What stays rejected is positional precision *in the verdict* —
  verdicts remain authenticity-only, and membership never touches them.
- **Separate `OwnerHandover` event kind**: rejected — two events leave a zero- or two-owner
  window between them and an ordering ambiguity when both land; the successor field on the
  owner's self-leave is one atomic, deterministic transition.
- **Verdict-aware completeness via stored `REJECTED`-only**: superseded by
  all-ancestors-`VERIFIED`. Checking only "no `REJECTED` ancestor" would promote children of
  `PENDING` (unresolvable-author, unreachable, gap-parked) nodes into the frontier —
  re-opening the freeze-DoS and the `PENDING`-window. The flag requires every ancestor
  `VERIFIED`, not merely non-`REJECTED`.

## 12. Access bits, invites, bans and settings; the control room (spaces C1)

The room-tier extensions every room runs, standalone rooms included, and the control room's vocabulary. The design is
[`spaces/spaces.md`](spaces/spaces.md) §C.2–§C.3 (decisions R1–R21); this section states the rules as built, in
`RoomFold.kt`. The defaults of a standalone room reproduce §2–§4: closed, not archived, members hold `WRITE | REACT`,
admins pin.

### Statuses

`RoomMemberStatus` is `ACTIVE`, `REMOVED`, `INVITED`, `BANNED`. Every access reader filters `ACTIVE`. A non-`ACTIVE` row
with a `removal_node_id` is bounded by it everywhere a `REMOVED` row is (the bounded sync serve, the render closure, the
ping-contradiction re-push); a `BANNED` or `INVITED` row without one is never-member, like no row.

### Access bits

| Bit     | Index | Mask | Gates                                      |
|---------|-------|------|--------------------------------------------|
| `READ`  | 0     | 1    | membership itself; `Call` nodes; listening |
| `WRITE` | 1     | 2    | `Text` nodes; speaking in a voice room     |
| `REACT` | 2     | 4    | `Reaction` nodes                           |
| `PIN`   | 3     | 8    | `Pin` nodes (judged by the fold, §4)       |

- `AccessBit` is a public enum, so the GUI reads effective bits as `Set<AccessBit>`. The wire form (`AccessBits`, core
  internal) is a count byte and that many bytes (bit *i* is bit *i* mod 8 of byte *i* / 8), at most
  `MAX_ACCESS_BIT_BYTES = 32`, a protocol constant. A decoder keeps bits it does not know so the event re-encodes
  unchanged; the fold reads the known bits only. Equality ignores zero padding; encoding writes the shortest form.
- **Effective bits** of an `ACTIVE` member are `READ` plus the room's `defaultBits` plus its own `extraBits`; admins and
  the owner hold every bit; an ordinary room's `archived` setting masks `WRITE | REACT | PIN` for everyone, admins and
  the owner included. In a control room everyone, admins and the owner included, holds only `READ` (it carries no
  content; its structure is governed by `effectiveAdmin`), and its archive masks nothing. Every other status holds no
  bits. The projection stores
  them in `room_members.access_bits` and the member's own grant in `extra_bits`, which the reconciler compares;
  `extra_bits` is cleared when the member stops being `ACTIVE`.
- **Boundaries.** The `READ` boundary is the row's `removal_node_id`. For each other bit the event after which an
  account
  went from holding the bit to not holding it is that bit's boundary (`room_access_boundaries`, keyed by account and bit
  index); regaining the bit clears it. The archive, a `defaultBits` narrowing, a `SetAccess` narrowing and a removal
  all produce boundaries this way. Never held, no boundary.

### Settings

`SettingSet` registers three keys: `defaultBits` (the `AccessBits` bytes in lowercase hex; `READ` is never a default
bit), `joinPolicy` (`"open"`, `"closed"`) and `archived` (`"true"`, or null to unarchive). Unregistered keys are stored
and ignored. An unknown value of a registered key takes the narrowest meaning: `joinPolicy` closed, `archived` archived,
an unparseable `defaultBits` no bits. Genesis `settings` seed the same state. The `rooms` row keeps `default_bits`,
`join_policy`, `archived` and `settings_cause_node_id` (the `cause` of the last applied setting change).

### Genesis

`RoomCreated` gains `owner` (null: the author), `settings` and `bans`, all in the body's `WireExtensions` block, so
stored genesis bytes still decode. A foreign owner is honoured only for a space room (a genesis naming a space id)
and only when it is among the initial members; otherwise the fold ignores the claim and the author owns the room, so
nobody has a standalone room, and its handover duty, imposed on them. Decode checks framing only (at most
`MAX_WIRE_ID_LIST` bans). An author who creates a room for another owner (a space admin creating a space room) is
seated as `ADMIN`, the owner as `OWNER`. Genesis bans seat `BANNED`
rows without a boundary (the account never held `READ`); the owner is unbannable. A `SPACE_CONTROL` genesis seats its
author alone as owner, whatever the member list says.

### Membership handlers

- **`MemberInvite`**: target absent or `REMOVED` becomes `INVITED`; a former member keeps its `READ` boundary while
  invited. Ignored for an `ACTIVE`, `INVITED` or `BANNED` target.
- **`MemberJoin`** (the author's own, no target): `ACTIVE` `MEMBER` iff the author is `INVITED` at position, or the join
  policy is open at position; never while `BANNED` or already `ACTIVE`.
- **`MemberRemove`** on an `INVITED` target withdraws (or, by the target itself, declines) the invitation: the row goes
  back to what it was before, `REMOVED` with its old boundary for a former member, no row otherwise.
- **`MemberBan`** (admin; owner unbannable; mints the same interval-scoped seal as a removal): the **ban boundary rule**
  is general. Only banning an `ACTIVE` member makes the ban node its `READ` boundary (role reset, seal minted). A
  `REMOVED` target keeps the boundary it has; a never-member or `INVITED` target becomes `BANNED` with whatever boundary
  it has (none for a never-member). **`MemberUnban`**: `BANNED` goes back to `REMOVED` keeping its boundary, and a row
  without a boundary is dropped.
- **`SetAccess`** (admin; target `ACTIVE`): sets the target's `extraBits` over `WRITE`, `REACT` and `PIN`.
- `MemberAdd` accepts a target with no row, an `INVITED` one or a `REMOVED` one, never an `ACTIVE` or `BANNED` one; a
  control room ignores it, because
  joining a space is voluntary (invite and join, or an open policy).
- `cause` (on `MemberAdd`, `MemberRemove`, `AddAdmin`, `RemoveAdmin` and every new admin kind except the control
  vocabulary) is the control-room node the event executes. The fold stores it (`room_members.cause_node_id`, the setting
  cause) and never reads it for judgment; the space reconciler does (spaces.md §C.5).

### Concurrent narrowing beats widening

An **access key** is one of: (account, `READ`) — membership; (account, bit) — one bit of a member's `SetAccess` grant;
each bit of the room's `defaultBits`; `joinPolicy`; `archived`; and in a control room each (room, role, bit) of the
access map and each room's archive intent. Each event is classified per key, and **a widening is void when an applied
narrowing on the same key is concurrent with it** (neither is an ancestor of the other). Sequential changes apply in
canonical order as before.

- **Membership events have an intrinsic direction.** Removal (self-leave and handover included) and ban narrow; add,
  invite, join and unban widen. A join also depends on what authorized it: it is void when concurrent with a narrowing
  of
  the joiner's membership (a removal, a ban, a withdrawn invite), and, if it relied on the open policy rather than an
  invitation, when concurrent with a close of the policy.
- **Value sets are classified per key as a diff against what the author saw.** `SettingSet(defaultBits)`, `SetAccess`
  and
  `SpaceRoomAccessSet` carry whole values, so the fold splits them: each bit is its own key, the author-seen value is
  the
  last applied write on that key in the event's ancestry (the initial value when there is none), and a key the author
  left as it saw it is untouched. A narrowed bit applies and is recorded; a widened bit applies unless a concurrent
  narrowing voids it, in which case it keeps its previous value while the event's other bits still apply. A stale admin
  restating an old value therefore cannot undo a concurrent change. Leaving `ACTIVE` writes `false` on the member's
  grant
  keys at the removal node, so a later `SetAccess` diffs against the cleared state.
- **Authorized narrowing-intent events are recorded even when they change nothing** (a removal of a non-member, a ban of
  an account without a row), so a concurrent widening of the same key still loses. An event that fails authorization, or
  a narrowing that is itself sealed, is not recorded and voids nothing.
- **Fixpoint.** Applied narrowings travel with the seals through `roomFoldToFixpoint` (`RoomRevocationState`), so a
  narrowing later in canonical order voids an earlier concurrent widening on the restart; oscillation ranks by seals,
  then narrowings. This one rule replaces separate join-close, invite-withdrawal and ban seals.

### Control-room vocabulary

Kinds 12–21 are admin-gated, per-key last-writer-wins in canonical order, null deletes, and take effect in a
`SPACE_CONTROL` room only (stored, ignored elsewhere). The fold's `SpaceState` holds their result.

| Kind                   | Carries                                     | Effect on `SpaceState`                                                                                                                          |
|------------------------|---------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| `SpaceMetadataSet`     | text entries, media entries (diff)          | space metadata and media; fold-opaque; entries with shape problems void the whole event                                                         |
| `SpaceRoomLink`        | room id, room type                          | catalog entry; permanent, a second link of the same room is a duplicate; types `TEXT_CHANNEL`, `VOICE_CHANNEL` and the local-only `UNSUPPORTED` |
| `SpaceRoomAccessSet`   | room id, role id, bits                      | the access map; the default role or a live custom role is accepted; each of the four bits is an access key                                      |
| `SpaceRoomSettingSet`  | room id, key (`archived`), value?           | the room's archive intent (an access key)                                                                                                       |
| `SpaceRoomMetadataSet` | room id, text entries, media entries (diff) | the room's metadata and media; fold-opaque                                                                                                      |
| `RoleCreated` (17)     | role id, text entries                       | a new live custom role (`roles`, creation order) with its metadata; ignored for the default role, a duplicate or a deleted id                   |
| `RoleMetadataSet` (18) | role id, text entries (diff)                | merged into the role's metadata (`roleMetadata`); the role must be live or the default role                                                     |
| `RoleAssign` (19)      | account, role id                            | `assignments`; the role live (never the default role), the account `ACTIVE` here; a widening on the access key (account, role)                  |
| `RoleUnassign` (20)    | account, role id                            | removes the assignment; the narrowing on the same key: it voids every concurrent `RoleAssign`, in either canonical order                        |
| `RoleDeleted` (21)     | role id                                     | final: drops the role, its assignments, access-map entries and metadata; later events naming it are ignored                                     |

Role assignment is the one key with a fixed direction beside membership: an unassign is recorded as a narrowing
whether or not the assign has been applied yet, so the restart loop voids a concurrent assign. An account leaving
`ACTIVE` in the control room (removal, self-leave, handover, ban) loses its assignments and narrows every live role's
key, so a rejoined member starts with none.

The default role's id is derived from the space (`SpaceIds.defaultRoleId`: `"YapYapDefaultRoleV1"` plus the control
room id, hashed). The control room's `archived` is owner-only. Its handover records the leaver in `SpaceState`'s former
owners, which the link rule reads (pending handover, spaces.md §C.6). The control room carries no content and is never
listed.

### Projection of the control room

The room projector's commit writes `space_rooms`, `space_room_access`, `space_former_owners`, `space_roles` and
`role_assignments` (replaced per
space in one pass) and the space, room and role metadata into `metadata_entries` / `media_refs` with the subjects
`SPACE`, `ROOM` and `ROLE` (a deleted role's metadata is replaced with nothing),
both scoped to the control room (the scope room is part of the table's primary key, so another space's control
room cannot overwrite these rows, and the reads name it; [`file/design.md`](file/design.md) §9, the owner-scoped leg).
Changed hot media is
pushed to the control room's `ACTIVE`
members. `RoomStateChange` gains `AccessChanged(roomId)` (bits, boundaries or settings changed; it also refreshes the
open message windows' marks) and `SpaceChanged(spaceId)` (control-room state changed).

### Render and serve

A node of kind k by author a requires one bit: `Text` `WRITE`, `Call` `READ`, `Reaction` `REACT`; a `Pin` is judged by
the fold and needs its author's `READ`. It renders iff a's `ACTIVE` row holds the bit in `access_bits`, or the node is
in
the ancestor closure of a's boundary for that bit; never held means no boundary and hidden ([
`message-storage.md`](message-storage.md) §4, "Render predicate", for the query). The serve gate and the ping
contradiction use the `READ`
boundary alone: `ACTIVE` full, any other row bounded by its `removal_node_id`, no boundary nothing. `rePushRemoval`
re-delivers the boundary node to any non-`ACTIVE` account that still advertises the room.

## 13. `DIRECT` rooms (friends and DMs)

The design is [`friends/friends.md`](friends/friends.md); these are the exceptions it makes to the rules above.

- **Id and genesis.** A DM's id is `directRoomId(a, b)`, a hash of the account pair, so both sides write into one room
  without agreeing first. Its genesis (`RoomCreated` of type `DIRECT`, both accounts, no name or settings) is minted by
  the first write of either side when the device holds none; a DM may therefore hold two geneses, merged by a later
  node, and the fold applies the first in canonical order. `createRoom` never makes one.
- **Verdicts.** The directory of derived rooms (`DerivedRooms`) answers which pair a room id belongs to, so a node by an account
  outside the pair is `REJECTED` from its bytes, before or after a genesis is stored (§3's authenticity-only rule
  holds: the author and the room id are both in the node).
- **Fold.** The room is frozen: only the genesis, `RelationSet` and pins apply; every membership, access and settings
  event is ignored. `RelationSet` (`NONE` / `FRIEND` / `DECLINED` / `BLOCKED`) drives one pair state machine
  (`NONE` / `REQUESTED` / `FRIENDS`; a decline returns to `NONE`) through two access keys of §12's narrowing rule: the relation and each
  account's block. A block makes the other account `REMOVED` with the block as its removal node; an unblock restores
  it. Relation events by a blocked account are ignored. An unknown relation value is `UNSUPPORTED`, never folded.
- **Serve and sync.** The block is silent: the blocked account is served the room except the block and its
  descendants (`VisibilityScope.Except`), its pings are answered with the frontier of that set, and §6's removal
  re-push is skipped. On unblock the history push of §6 delivers what was written meanwhile.

## 14. `SELF` rooms (notes and private settings)

An account's room with itself ([`self-room.md`](self-room.md)). Its id is derived from the account, its genesis is
`SelfRoomCreated` (kind 23), and only that account's nodes are `VERIFIED` in it. The fold applies the genesis, pins and
`AccountSettingsSet` (kind 24); every membership, access and settings event of other rooms is ignored.
