## Events

The event-chain model: global (identity/RBAC) and room folds, verification verdicts, revocation, membership projection.
This file derives from docs/modules/global events.md and docs/modules/room events.md (the design documents for the event chains, quoted
normatively below) plus docs/history/early-planning/db schema.mmd. Ownership of the projected tables is covered in
architecture/data-ownership.md; the sync lifecycle op placement also appears here because it is decided in room
events.md.

### GLOBAL room is the single source of truth for identity/RBAC

The global control room (`RoomId.GLOBAL`) is the single source of truth for identity and RBAC. The accounts/devices
tables are a materialized view (projection) of the global event log; the projector (`RbacProjector`) is the sole writer
of their chain-derived columns. Events contain as little information as possible — only keys and bindings that cannot be
derived; everything else (role, membership, removal state) is derived from the log. The projector runs on all nodes
including headless relays (relays need the projection for the 4d firewall).

Source: global events.md §1, §7.

### Always fold in canonical order, never arrival order

Event folds run in canonical order (topological over `prevIds` edges, `(created_at ASC, message_id ASC)` tiebreak),
never in arrival order — canonical order makes the fold deterministic and convergent for any node holding the same
message set. The fold is a pure function of the stored message set and the pinned genesis — it folds the chainable graph
(reachable from that genesis, every ancestor VERIFIED) — and maintains its own shadow state; it cannot consult the live
tables mid-rebuild. A full re-fold per trigger is correct and cheap at this network scale; optimize with watermarks only if
ever needed.

Source: global events.md §2.

### Authenticity-only verification verdicts

`verification_state` is authenticity-only: well-formed + signature valid + author ever existed. REJECTED is reserved for
proven forgery only (bad signature, undecodable, wrong payload type, id-derivation mismatch) — permanent, poisoning
structural descendants to PENDING. Authorization-invalid, cut, sealed or duplicate events are ignored — stored VERIFIED,
given no shadow effect — so bans and policy failures never fork the chainable graph. Unresolvable author means PENDING,
never REJECTED. Verdicts are per-chain, never whole-room. PENDING may flip to VERIFIED as the stored set grows; REJECTED
never flips.

Source: global events.md §2.

### Two verification tiers via verificationPolicy, not an if-GLOBAL

Chat rooms are externally verified at ingest against the live (chain-backed) tables by the engine. The global room is
self-verifying: ingest stores global events PENDING and the projector owns verification during the fold. The tier
difference must be expressed as an explicit `verificationPolicy: (RoomId) -> VerificationMode`, not an
`if (roomId == GLOBAL)` in the engine.

Source: global events.md §4.

### Engine is the sole verdict writer for room messages; projector writes zero

For every chat-room message (`Text` and `RoomEvent` alike), the engine classifies and writes the verdict at ingest; the
room projector writes zero verdicts and zero flags — not just for simplicity: fold-written PENDING would oscillate
against engine reverify flips forever (single writer kills the class). Structural rule: only `RoomCreated` may have
`prevIds == []` in a chat room; a non-RoomCreated empty-prevIds payload is a forged genesis attempt — fail closed at the
engine (REJECTED), never the gap machinery. `ensureRoomExists` (idempotent `INSERT OR IGNORE`) runs on ingest to unblock
the `messages.room_id` FK for pre-genesis orphans.

Source: room events.md §3.

### Revocation seals the frontier it was appended at

Because positions are self-declared and backdatable, every revocation additionally seals the frontier it was appended at
(its vouching set = transitive closure of its `prevIds`, fixed and signed at append time). Every revocation of a
principal seals, not only the first, and an account removal seals all the account's devices. Device bans seal everything
(full scope, terminal) — every event authored by the banned device that is not an ancestor of the ban is ignored.
Account-key-authorized AddDevices die with the account (absolute). Admin demotions seal admin authority
(interval-scoped, reversible — re-grants open a new interval). An invalidated AddDevice projects as an implied
`RemoveDevice` at the revocation's position — never a retraction to "never existed", which would make the device's
pre-ban messages unverifiable.

Source: global events.md §3.

### Validity-paradox doctrine: the contested principal loses

The uniform doctrine for authorization paradoxes: in a validity paradox, the contested principal loses (fail-closed on
authorization, fail-closed on revocation-evasion). Depth-1 instances resolve as mutual destruction — concurrent opposing
revocations (each authorization-plausible) both stand; the plausibility gate is load-bearing (a non-admin's forged
counter-revocation forms no pair and cannot drag its revoker down). The owner is exempt: counter-revocations targeting
the owner's account or devices fail authorization outright, keeping the network's repair path alive. Deeper cycles are
decided by the deterministic restart loop keeping the visited fixpoint with the most revocations in effect.

Source: global events.md §1, §3.

### Duplicate adds are invalid; ids are self-certifying

Duplicate `AddDevice` for an existing (or tombstoned) device_id is invalid; re-adding after removal requires a fresh key
set, hence a new device_id — this is what makes removal a ban. Duplicate `AddAccount` for an existing (active or
tombstoned) account_id is invalid. Device and account ids are self-certifying (`peerIdFromPublicKey`) and the fold
asserts the derivation, so a forged add carrying attacker keys for a victim id cannot match. Room ids are likewise
self-certifying: `roomId = uuidFromHash(SHA-256("YapYapRoomIdV1" || genesisMessageId))` — a forged genesis derives a
different room id, so hijacking an existing room is structurally impossible; only RoomCreated may have empty prevIds.

Source: global events.md §3.

### Removal is a status flip, never a deletion

Removal events project to status fields — one shared ACTIVE/BANNED enum for both accounts and devices — never row
deletion. Tombstones keep historical message authorship verifiable, let the firewall distinguish banned from never-seen,
and let the fold deterministically reject reuse of a removed id. Room membership likewise: `room_members` keeps rows on
removal with a status column (ACTIVE/REMOVED) plus the defining `removal_node_id`; removal is a status, not a role (the
role column gains OWNER instead). Re-add after removal starts as MEMBER — admin never resurrects on MemberAdd.

Source: global events.md §5.

### Store-don't-drop; sync serves stored bytes regardless of verdicts

Store everything, flag state, never permanently drop — nothing is ever missing from the DB, so the sync machinery never
chases a message it will re-drop (the neverending sync loop is structurally impossible). Structural queries (gap
closure, counts, orphan checks) see everything; only behavioral queries (tail computation, display) filter. Sync serves
stored messages regardless of verification state — they are signed, tamper-evident bytes; each node verifies
independently. Never chain off a REJECTED message. Hard blocks on unsolicited traffic are forbidden — relay deposits are
unsolicited by definition; provenance may only be policy metadata, never a drop condition.

Source: global events.md §6.

### No positional checks — causal order comes from prevIds at read time

There is no scalar clock to forge: causal order is derived from `prevIds` edges at read time (sync streaming, fold), so
a forged position is meaningless by construction. The one unorderable shape — a causality cycle — is detected
structurally: its members never become ready in a topological sort and replay last, keeping their ancestry incomplete.
Append refuses when the chainable frontier is empty but the room holds messages (`DagException.FrontierUnavailable`) —
the empty-frontier fallback would silently narrow a revocation's vouching set.

Source: global events.md §2, §3, §6.

### Fold commit is a merge, never a blind swap

Projection commits preserve local-only fields (`is_local_account` / `is_local_device`, `reliability_score`,
`last_seen_timestamp`, and the local `signed_prekeys` rows: the device's own unpublished or retired
prekeys, as `LocalIdentityStore` writes them); chain-derived fields are
overwritten (a device's services and push target are chain-derived, from `SetDeviceServices` / `SetPushTarget`). A live-updated onion endpoint on a confirmed row is preserved (Tor rotation has no chain event; the fold
must not clobber it). The `rooms` row is merged; `room_members` is fully recomputed per commit — via targeted update,
never `INSERT OR REPLACE`, which would clobber local-only columns. Absence from the fold output is ambiguous
(unverifiable vs. invalidated) and the fold disambiguates — a gap must never be projected as a removal.

Source: global events.md §7.

### GLOBAL room must be seeded and its membership maintained by the projector

A `rooms` row for `RoomId.GLOBAL` (type GLOBAL_CONTROL, `local_seq_n = -1`) must be seeded once, idempotently (DB init
or boot). The projector maintains `room_members` rows for the GLOBAL room — on every `AccountAdded` insert (GLOBAL,
account, MEMBER); on `AccountRemoved` delete — so every existing join/query (sync candidates, ping frontiers, broadcast)
works unchanged. The fold source is `findAllInRoom(GLOBAL)`: all messages, no `is_orphaned` / `verification_state`
filtering (the fold is a pure function of the stored set).

Source: global events.md §9.

### Room membership lives in the room DAG; principals are accounts only

Room membership is a room-DAG concern: `room_members` is a materialized projection of the room event log and the room
fold is the sole writer of chain-derived membership. Membership, roles and authorization targets are account-level
(humans join rooms, not devices); authorship verification stays device-level. The room fold is a pure function of the
stored room set alone; authorization is purely intra-room — admin status comes from the room fold's own shadow state,
never from GLOBAL positions (the two DAGs share no ordering). `RoomId.GLOBAL` is exempt from the room fold (owned by the
global projector). The room fold ignores global bans entirely (room sovereignty: practical exile is the firewall plus a
manual MemberRemove).

Source: room events.md §2, §4.

### Membership visibility is render-time policy over the projection, in SQL

What we serve a removed member is what we show of them: the boundary is the removal node's ancestor closure (the member
era). ACTIVE row renders; REMOVED row renders only inside the closure of its `removal_node_id`; no row hides. The rule
is enforced in SQL (`selectRenderablePageDesc` / `selectRenderableAmong` in `Message.sq` — one recursive CTE over
`message_parents` joined against `room_members`, shared by window pages, roomPreview, and the live-ingest check), so
hidden rows never leave the DB: no per-message ancestry computation in Kotlin, no stored flags, no pagination holes,
nothing for the GUI to re-derive. The serve gate is the matching trichotomy: ACTIVE → full serve; REMOVED → the ancestor
closure of the requester's removal node (member-era history plus the removal event itself); no row → generic NACK. Every
access reader (roomsOfPeer, fan-out) filters ACTIVE.

Source: room events.md §3, §6.

### Read direction: the engine writes, repositories read

The DAG engine is the sole writer of message rows and exposes no reads — all lookups (GUI pages, sync, fold,
diagnostics) go through the persistence repositories, each owning its table: `MessageRepository` for messages (including
the render-policy queries), `CausalHoldRepository` for gaps, `RoomRepository` for membership. Routing reads the
repositories, never the orchestrator (this also avoids a projector-router construction cycle).

Source: room events.md §5, §6.

### Device-granular sync lifecycle ops live in routing; no device id crosses into the orchestrator

Every device-granular pending-sync lifecycle operation lives at the point where the authenticated device id arrives, all
in the routing layer: mark-attempted on NACK, accelerate-on-online, re-open-on-ping. The orchestrator is account-level
end-to-end — no device id crosses into it. Identity resolution (`getAccountIdForDevice`) happens in the handlers.

Source: room events.md §6.

### Pending-sync candidates are append-only; backoff, never age-prune; truncate, never refuse

A pending sync row's candidates = members-at-mint ∪ accumulated evidence ∪ refreshed members; all accumulation is
append-only (`INSERT OR IGNORE`), never replace — one trigger's candidates never evict another's. An all-NACK row wakes
on exponential backoff (1h cap) and is pruned only structurally (stale target) — never age-pruned (silent chase-loss).
Sync batches are truncated to the limit, never refused — a refusal NACK would wrongly mark a peer attempted that may
hold the messages; the bound is a DoS guard, not a paging mechanism.

Source: room events.md §6.

### Sibling folds, not a shared kernel; seal fixes land in both with both fuzzers re-run

The global and room folds are siblings kept honest by paired dynamics fuzzers, not a shared SealEngine kernel: the seal
algebra is written fresh per tier (same doctrine, simpler in rooms), and a seal fix lands in both folds and both fuzzers
re-run. Shared pieces are the pure graph helpers (canonicalOrder, childAdjacency, ancestorClosures, reachableFrom) and
the genericized fixpoint driver. When the room fold reaches for a global-fold part, extract it on demand as its own
mechanical commit with the equivalence proof (global dynamics fuzzer 20k seeds + projector tests run unchanged) — never
copy instead of extracting. `foldInputSet` diverges by tier and is never shared. Rule of three for further abstraction.

Source: room events.md §4, §8.

### Genesis via a dedicated engine method; the caller never supplies a roomId

Room genesis uses a dedicated engine method, `DagEngine.createRoom(RoomCreatedDraft)` — `append(roomId, draft)` takes a
roomId that is meaningless for a genesis, and the createGenesis invariant is that the caller never supplies a roomId.
The engine mints the id, derives it, runs `ensureRoomExists` for the FK, stores VERIFIED + ancestry-complete, and
refuses a derived room that already holds messages (RoomAlreadyExists). A smuggled RoomCreated via `append` is rejected
as a programming error.

Source: room events.md §6, §9.

### INVITE is out-of-band only; the QR shared secret is one-time and never broadcast

Bootstrap payload kinds: INTRO (sponsor to newcomer, AEAD), INVITE (newcomer to sponsor, out-of-band QR/CLI only — never
on the wire; a wire-borne INVITE is rejected), RECOVERY_REQUEST. The one-time shared secret from the QR never appears in
the `AddDevice` event (that event is broadcast to the whole mesh), authenticates the sponsor out-of-band, and is burned
after initial sync. The `BootstrapEnvelope` header carries the protection scheme in plaintext (AAD-bound) — how to open
it — while the payload kind lives inside the payload.

Source: global events.md §8.
