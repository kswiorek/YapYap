# Plan C — spaces

Design: [`spaces.md`](../../modules/spaces/spaces.md) Module C (R1–R21, the surviving S decisions) and the I decisions not marked superseded
(I12–I17, I21, I22, I25, I26, I28–I30). Conventions: [`plan.md`](plan.md).
Prerequisites: F (forward compatibility), A (metadata entries, `media_refs`, `MediaPush`) and B
(`messages.authorization`, `REACTION`/`PIN`,
pin validation in the room fold, `recomputeMarksOf`, `RoomStateChange.AuthorizationChanged`) have landed.

C1 lands with **only the default role**. C2 adds custom roles and C3 the rest of the GUI.

Shape of C1: everything that judges anything is the room fold, extended for every room (C1.1–C1.7). The space is a
control room plus a pure desired-state function (C1.9) and a reconciler that writes room events (C1.10). Nothing
crosses DAGs at judgment time.

---

# C1 — room-tier extensions, control room, reconciler, offers

## C1.1 — Protocol: room events, bits, ids

**`protocol/ProtocolTypes.kt` / `ChainStateTypes.kt`:**
- `RoomType.SPACE_CONTROL(4)`. `UNKNOWN` keeps 3; GUI lists filter `SPACE_CONTROL` like `GLOBAL_CONTROL`.
- `RoomMemberStatus` gains `INVITED` and `BANNED` (I14). Fix every exhaustive `when`; readers that filter on `ACTIVE`
  stay as they are, and the `REMOVED` legs take `BANNED` alike (C1.6, C1.7).
- `@JvmInline public value class SpaceId(public val roomId: RoomId)` (I16).
- `public class AccessBits` (R15): bit indices `READ = 0`, `WRITE = 1`, `REACT = 2`, `PIN = 3` (masks 1, 2, 4, 8),
  with `has`, `or`, `minus`, `known` (the known bits as an `Int` mask) and `ALL_KNOWN`.
    - Wire: a count byte, then that many bytes (bit *i* = bit *i* mod 8 of byte *i* / 8). Decode accepts any count up to
      `MAX_ACCESS_BIT_BYTES = 32` (a protocol constant next to the other decode bounds) and keeps unknown bits; encode
      writes the shortest form that holds every set bit. Equality over the normalized bytes.
    - The fold reads `known` only; unknown bits have no effect.
- `public enum class JoinPolicy { OPEN, CLOSED }`.

**`protocol/envelopes/RoomEventPayload.kt`** — new kinds (wire values fixed now; C2 appends 17–21):

| #  | Kind                   | Body                                                      |
|----|------------------------|-----------------------------------------------------------|
| 6  | `MemberInvite`         | target, cause?                                            |
| 7  | `MemberJoin`           | empty                                                     |
| 8  | `MemberBan`            | target, cause?                                            |
| 9  | `MemberUnban`          | target, cause?                                            |
| 10 | `SetAccess`            | target, extraBits, cause?                                 |
| 11 | `SettingSet`           | key, value?, cause?                                       |
| 12 | `SpaceMetadataSet`     | metadata entries, media entries (diff)                    |
| 13 | `SpaceRoomLink`        | roomId, room type (`TEXT_CHANNEL` / `VOICE_CHANNEL` only) |
| 14 | `SpaceRoomAccessSet`   | roomId, roleId, bits                                      |
| 15 | `SpaceRoomSettingSet`  | roomId, key, value?                                       |
| 16 | `SpaceRoomMetadataSet` | roomId, metadata entries, media entries (diff)            |

- **Changed kinds** — new fields are tags in the body's `WireExtensions` block (F1, R18), so stored nodes still decode
  and later fields stay additive:
    - `MemberAdd`, `MemberRemove`, `AddAdmin`, `RemoveAdmin` gain `cause: MessageId?`.
    - `RoomCreated` gains `owner: AccountId?` (null = the author), `settings: List<SettingEntry>`,
      `bans: List<AccountId>` (decode bound `MAX_WIRE_ID_LIST`). `spaceId` stays (typed as `SpaceId?`). `init` requires
      a
      non-null owner to be in `initialMemberIds`.
- `data class SettingEntry(val key: String, val value: String?)`. Registered keys are string constants in the same
  file: `defaultBits` (the `AccessBits` bytes in lowercase hex), `joinPolicy` (`"open"` / `"closed"`), `archived`
  (`"true"` / null). The codec
  carries any key; the fold ignores unregistered ones.
- `@JvmInline value class RoleId(val value: Uuid)` and, in a new `orchestrator/dag/SpaceIds.kt`,
  `defaultRoleId(spaceId) = RoleId(uuidFromHash("YapYapDefaultRoleV1" || spaceId bytes))` (I28).
- Decode enforces framing only; semantic checks are the fold's.

**Tests:**

- `RoomEventPayloadCodecTest`: a round trip per new kind; canonical bytes; stored-shape fixtures of the old
  `RoomCreated` / `MemberAdd` / `MemberRemove` / `AddAdmin` / `RemoveAdmin` still decode, with the defaults.
- `DecodeBoundsTest`: the bans list over bound; an access-bit string over `MAX_ACCESS_BIT_BYTES`.
- `AccessBitsTest`: a 32-byte bit string with unknown bits decodes, the fold-visible `known` mask is right, and it
  re-encodes to the same bytes; a short form and a zero-padded long form compare equal.
- `SpaceIdsTest`: the default role id is deterministic per space.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomEvent*' --tests '*DecodeBounds*' --tests '*SpaceIds*'`

---

## C1.2 — Schema `4.sqm` and repositories

Mirror every change in the `.sq` files.

- **`rooms`:** add `default_bits INTEGER NOT NULL DEFAULT 6` (`WRITE | REACT`), `join_policy TEXT AS JoinPolicy NOT NULL
  DEFAULT 'CLOSED'`, `archived INTEGER NOT NULL DEFAULT 0`, `settings_cause_node_id TEXT AS MessageId`. Drop the
  foreign key from `space_id` and the legacy `spaces` table in `Schema.sq` (R14): `space_id` is the genesis claim,
  checked at read by the link rule. SQLite needs a table rebuild for the FK drop; follow backend/persistence.md.
- **`room_members`:** add `access_bits INTEGER NOT NULL DEFAULT 0` (effective bits, `READ` included while `ACTIVE`) and
  `cause_node_id TEXT AS MessageId`.
- **`room_access_boundaries`** (new): `room_id`, `account_id`, `bit INTEGER` (a bit index: 1 `WRITE`, 2 `REACT`, 3
  `PIN`; new bits need no schema change),
  `boundary_node_id TEXT AS MessageId NOT NULL`, PK `(room_id, account_id, bit)`. `READ` boundaries stay in
  `room_members.removal_node_id`.
- **`space_rooms`** (new): `space_id`, `room_id`, `room_type`, `archived_intent INTEGER NOT NULL DEFAULT 0`, PK
  `(space_id, room_id)`.
- **`space_room_access`** (new): `space_id`, `room_id`, `role_id`, `bits INTEGER NOT NULL`, PK
  `(space_id, room_id, role_id)`.
- **`space_offers`** (new, device-local): `space_id`, `inviter_account_id`, `control_parents` (blob of ids),
  `room_parents` (blob of `(roomId, ids)`), `candidates` (blob), `name_hint`, `received_at`, PK
  `(space_id, inviter_account_id)`. Use the existing id-list blob codec style; never JSON.
- Space metadata goes to `metadata_entries` / `media_refs` with subject `SPACE` (add `MetadataSubject.Space` now, per
  A3's note); room metadata from the catalog with subject `ROOM`; scope = the control room (I2).
- **Repositories:**
    - `RoomRepository`: write and read the new `rooms` and `room_members` columns and the boundaries (set-based replace
      per
      room inside the commit transaction).
    - New `SpaceRepository` (`orchestrator/store/`): the catalog tables (replace per space on commit), reads for the
      desired state, and the offer inbox rows.

**Tests:** migration test (an old DB migrates, `foreign_key_check` clean); repository round trips.

**Verify:** `./gradlew :core:jvmTest --tests '*Migration*' --tests '*RoomRepository*' --tests '*SpaceRepository*'`

---

## C1.3 — Room fold: statuses, invites, joins, bans, bits, settings (lead)

Files: `fold/room/RoomFold.kt` (pure). Spec: spaces.md §C.2.

- `FoldRoomMember` gains `extraBits` and `cause`; statuses `INVITED` / `BANNED`. `RoomFoldOutput` gains
  `settings: RoomSettings(defaultBits, joinPolicy, archived, cause)` and `boundaries: Map<Pair<AccountId, Int>,
  MessageId>` (non-`READ` bits).
- Genesis: owner from the field (default the author); settings and bans seed the state; in a `SPACE_CONTROL` genesis the
  member list other than the author is ignored.
- Handlers, all admin-gated by the existing `effectiveAdmin` / `sealed` gate except the joiner's own `MemberJoin`:
    - `MemberInvite` → `INVITED` (target neither `ACTIVE` nor `BANNED`);
    - `MemberJoin` (the author's own) → `ACTIVE` `MEMBER` iff the author is `INVITED` at position, or `joinPolicy` is
      open
      at position; never while `BANNED`;
    - `MemberBan` → `BANNED`, boundary = the ban node, role reset, seal minted like `MemberRemove`; owner unbannable;
    - `MemberUnban` → `REMOVED`, the boundary kept;
    - `MemberRemove` on an `INVITED` target withdraws the invite: the entry is dropped (no row — the account never held
      `READ`, so there is no boundary to keep);
    - `MemberAdd` is ignored in `SPACE_CONTROL` rooms;
    - `SetAccess` (target `ACTIVE`) sets `extraBits`;
    - `SettingSet` for the registered keys; in `SPACE_CONTROL` rooms `archived` is owner-only and masks nothing. An
      unknown value of a registered key takes the narrowest meaning (R19): `joinPolicy` → closed, `archived` → archived,
      an unparseable `defaultBits` → no bits.
    - a room whose genesis type is `UNSUPPORTED` (F1) folds normally.
- **Effective bits and boundaries:** after each applied event, recompute the effective bits of the members it can
  touch (one member, or everyone for a setting change); a transition from holding a bit to not holding it records the
  event as that bit's boundary; a transition back clears it. `READ`'s boundary stays `removalNodeId`. Admins and the
  owner hold `ALL`; `archived` masks `WRITE | REACT | PIN` for everyone in ordinary rooms.
- **Pins (R12):** B's pin check becomes "the author holds `PIN` at position, not sealed".

**Tests (`RoomFoldTest`):** a case per handler and per refusal; boundaries on revoke; a re-grant clearing them; the
archive as a boundary for everyone; admins unaffected by `defaultBits`; standalone defaults reproducing today's
behavior.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomFold*'`

---

## C1.4 — Room fold: concurrent narrowing beats widening (lead)

Spec: spaces.md §C.2 (R3).

- Classify each applied event per access key: (target, bit) — `READ` for membership — and each setting key
  (`defaultBits` per bit, `joinPolicy`, `archived`); in control rooms also each (room, role, bit) of the access map and
  each room's archive intent (C1.5). Narrowing = removes access on that key relative to the state at its position.
- A widening is void if an applied narrowing on the same key is concurrent with it. A `MemberJoin` is void if concurrent
  with an applied removal or ban of the joiner, a withdrawal of the invite it used, or a close of the join policy it
  relied on.
- Carry the applied narrowings through `roomFoldToFixpoint` like the seals (extend `RoomRevocationState`), so a
  narrowing later in canonical order still voids an earlier concurrent widening on the restart. A narrowing that is
  itself sealed voids nothing.
- **Fuzzer:** extend `RoomFoldDynamicsFuzzTest`'s generator with every new kind. Oracle additions: a narrowing is never
  undone by a concurrent widening; a `BANNED` account never ends `ACTIVE` without a later unban it descends from; the
  owner is never `BANNED`; the output is identical over every insertion order.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomFold*'`

---

## C1.5 — Room fold: control-room vocabulary

Spec: spaces.md §C.3.

- `RoomFoldOutput` gains `space: SpaceState?`, non-null only for `SPACE_CONTROL` rooms: the metadata node pointers (as
  A's account metadata), `links: Map<RoomId, RoomType>`, `access: Map<Pair<RoomId, RoleId>, AccessBits>`,
  `roomArchived: Set<RoomId>`.
- Handlers: admin-gated, per-key last-writer-wins in canonical order, null deletes; `SpaceRoomLink` is permanent (a
  second link of the same room is a duplicate); only the default role is accepted in C1 (I28). The concurrency rule
  (C1.4) covers the access map and the archive intent.
- Space-only kinds in any other room type: stored, ignored.

**Tests:** handler cases; the fuzzer generates control-room events too.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomFold*'`

---

## C1.6 — Room projector: commit, publish helpers, change signals

Files: `fold/room/RoomEventProjector.kt`.

- **Commit** writes, in its existing transaction: `room_members` with `access_bits` / `cause_node_id` and the new
  statuses; `room_access_boundaries`; the `rooms` settings columns; for `SPACE_CONTROL` rooms the catalog tables and the
  metadata entries / media refs (then `MediaPush` for changed hot media, as A's global projector does). B's pin
  `authorization` write stays.
- `space_id` comes from the genesis as today; `SPACE_CONTROL` is merged like the other types.
- **Publish helpers** for the new kinds, each `append → foldAndCommit → broadcast`, every admin one taking a `cause`:
  `publishMemberInvite`, `publishMemberBan` (courtesy push of the node to the target, like `publishMemberRemove`),
  `publishMemberUnban`, `publishSetAccess`, `publishSetting`, and the control helpers. `publishMemberJoin` is C1.8's.
- **Signals:** `RoomStateChange` gains `AccessChanged(roomId)` (bits, boundaries or settings changed) and
  `SpaceChanged(spaceId)` (control-room state changed). Fix every exhaustive `when`, GUI included. `AccessChanged` also
  drives B's window refresh (I29).

**Tests:** projector tests for each written column and table, the media push on space metadata, the signals.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomEventProjector*'`

---

## C1.7 — Render, serve and ping: per-bit predicate (lead review)

Spec: spaces.md §C.2 (R4). Files: `Message.sq` and the serve / ping readers.

- In all eight `KEEP IN SYNC` queries (listed in plan-B B3) and B's marks reads, replace the membership predicate with:
    - the required bit per row: `CASE m.payload_type WHEN 'TEXT' THEN 2 WHEN 'CALL' THEN 1 WHEN 'REACTION' THEN 4 END`
      (pins keep B's `authorization = 'VALID'` rule; `REACTION` / `PIN` rows still never render as messages);
    - visible iff the author's `ACTIVE` row has that bit in `access_bits`, **or** the row is in the ancestor closure of
      the author's boundary for that bit — `READ`: `removal_node_id` of a `REMOVED` / `BANNED` row; the others:
      `room_access_boundaries`;
    - never held → no boundary → hidden.

  One recursive CTE as today, seeded from both boundary sources keyed by (account, bit). `access_bits` is tested by
  mask; `room_access_boundaries` is matched by bit index.
- **Serve gate and ping contradiction:** `BANNED` rows behave like `REMOVED` (bounded by `removal_node_id`); `INVITED`
  is never-member.
- **Negative tests, one per path** (governance standard): a never-granted write, a post-revocation write, a backdated
  write, an archived-room write and a reaction without `REACT` are each hidden from every page, preview, thread, search,
  call list, `selectIsRenderable` and the notification path — and each is shown again after a re-grant.

**Verify:**
`./gradlew :core:jvmTest --tests '*Message*Query*' --tests '*RoomFoldQueries*' --tests '*SyncPayloadProvider*' --tests '*Ping*'`

---

## C1.8 — Engine: genesis with the new fields, space creation, orphan joins

Files: `DefaultDagEngine.kt`, `RoomIds.kt`, the room projector.

- `createRoom` takes the new genesis fields (owner, `spaceId`, settings, bans). `createSpace(...)` is `createRoom` with
  type `SPACE_CONTROL` and the author as the only member, returning a `SpaceId`.
- **`appendJoin(roomId, parents: List<MessageId>)`:** a dedicated append that accepts parents it does not hold (the
  joiner holds nothing of the room). It ensures the provisional `rooms` row (`ensureRoomExists`), stores the node as an
  orphan and returns it. Structural rules are unchanged: the node has non-empty parents.
- `RoomEventProjector.publishMemberJoin(roomId, parents, candidates)`: `appendJoin`, push the node to every device of
  the
  candidates (the joiner has no member list yet), and file the gap rows through `requestFrontierSync` with the
  candidates (I26).

**Tests:** engine tests for the orphan join and its gap rows; `createSpace` derives the id like any room.

**Verify:** `./gradlew :core:jvmTest --tests '*DagEngine*' --tests '*RoomEventProjector*'`

---

## C1.9 — Desired state and links (pure; lead)

New `orchestrator/space/SpaceDesiredState.kt`. Spec: spaces.md §C.1 (the link rule) and §C.4.

- `linkedRooms(control, rooms)`: a room is linked iff its genesis `spaceId` is the space, the catalog lists it with the
  same type, and its owner is the space owner — or the predecessor who handed the space over (pending handover).
- `desiredRoom(space, roomId)`: per account the status, admin flag and `extraBits` (none in C1), and the room settings
  (`defaultBits`, `joinPolicy`, `archived`), exactly by the rules of §C.4.
- `corrections(desired, actual, local: AccountId, localIsRoomAdmin: Boolean)`: the room events to write — narrowings
  before widenings within a room — filtered by authority: a member gets only its own joins and leaves; an admin gets
  everything. Each correction carries the `cause` to cite (the control node that last changed the key).

**Tests:** table-driven cases for every rule; the authority filter; the pending-handover link.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceDesiredState*'`

---

## C1.10 — Reconciler (lead)

New `orchestrator/space/SpaceReconciler.kt` (interface + `Default*`). Spec: spaces.md §C.5.

- Runs at boot and on `SpaceChanged` / `AccessChanged` for linked rooms (a constructor-injected flow; no collector in
  wiring). One pass per space at a time (a per-space actor or a mutex; backend/concurrency.md).
- For each correction from C1.9:
    - **Stale-view check:** if the room's latest applied change on that key cites a `cause` the device does not hold,
      skip
      it and file a sync row for that control node (`requestFrontierSync`, the room event's author as candidate).
    - **Grace:** corrections whose triggering control node another account authored wait
      `OrchestratorConfig.reconcileGrace` (30 s default, a plain local field, not a network setting) and are re-planned
      after the wait.
    - **Member joins:** use the parents from `space_offers`; skip a room where one of the local account's `MemberJoin`s
      newer than its last removal already exists (no retry loop). Delete the offer once every join is written.
    - **Leaving rooms after leaving the space:** a self-leave per room; as the room's owner, a handover naming the space
      owner.
    - Execute through the projector's publish helpers.
- **Convergence test (lead):** a deterministic simulation over the pure fold and `SpaceDesiredState` — several devices,
  each with its own copies of the control and room DAGs, random admin and member actions, random delivery orders and
  crashes between the control write and the room writes. Oracle: after full delivery and quiescence every room matches
  the desired state of the shared control state; no removed or banned account is `ACTIVE`; the number of writes is
  bounded (no correction loop).

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceReconciler*' --tests '*SpaceConvergence*'`

---

## C1.11 — Space offers (I12, I13, R11)

- **Protocol:** `MessagePayloadFamily.SPACE_OFFER(3)`, `SpaceOfferPayloadType.OFFER(1)`; new
  `protocol/envelopes/SpaceOfferPayload.kt` (`sealed interface SpaceOfferPayload : MessagePayload`) with
  `Offer(spaceId, controlParents: List<MessageId>, roomParents: List<RoomParents>, candidates: List<AccountId>,
  nameHint: String?)` and `RoomParents(roomId, parents)`. Bounds: every list ≤ `MAX_WIRE_ID_LIST`; the hint follows the
  name bounds. The body ends in a `WireExtensions` block (R18). `contentId` = a fresh uuid per offer. Add it to
  `MessagePayload.decode`; an unknown `SpaceOfferPayloadType` is acknowledged and dropped (R19).
- **Routing:** `MessageInboundHandler.handle` gains
  `is SpaceOfferPayload -> inbound.onSpaceOffer(content, header.origin)`;
  a new `MessageInbound.onSpaceOffer`; the orchestrator side resolves the origin device to its account.
  `MessageCarrier.sendSpaceOffer(target: AccountId, offer)` pushes to every device of the target through the same
  outbox path as `sendMessage` (relay backup included).
- **Orchestrator:** `orchestrator/space/SpaceOfferInbox.kt` stores offers from known, non-banned accounts in
  `space_offers` (upsert by (space, inviter)), drops them on dismissal, when the reconciler has written every join, or
  after `OrchestratorConfig.spaceOfferLifetime` (2 days, `FieldSource.NETWORK`), and exposes
  `offers: StateFlow<List<…>>`.

**Tests:** codec round trip and bounds; the inbound handler dispatches; the inbox upserts, expires and ignores banned
senders; `ArchitectureTest` passes (routing sees only `SpaceOfferPayload`).

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceOffer*' --tests '*MessageInbound*' --tests '*ArchitectureTest'`

---

## C1.12 — `SpaceService` and gating in the existing services

- **`SpaceService`** (runtime package `orchestrator/runtime/space/`; public, types in `SpaceServiceTypes.kt`). Mutators
  return `SpaceEventOutcome` with typed refusals (`NotAdmin`, `NotOwner`, `NotMember`, `HistoryIncomplete`,
  `InvalidName`, …). Every action writes the control room first, then the rooms (R5), citing the control node as
  `cause`; the reconciler finishes anything a crash leaves.
    - `spaces: StateFlow<List<SpaceSummary>>`; `space(spaceId): SpaceDetails?` (members, the default role, the linked
      rooms the local account is `ACTIVE` in with their effective bits, metadata, archived, join policy).
    - `createSpace(name, invites)`; `createRoom(spaceId, name, type, defaultBits)` (the room genesis with members,
      owner,
      settings and the space ban list → `SpaceRoomLink` → `AddAdmin`s → invites for the `INVITED`);
      `setRoomAccess(...)`, `setRoomArchived(...)`, `setJoinPolicy(...)`, `setSpaceMetadata(...)`,
      `setRoomMetadata(...)`, `archiveSpace` / `unarchiveSpace` (owner).
    - `invite(spaceId, target)`: the control `MemberInvite`, the room invites, then the offer (control parents including
      the invite, each room's parents including its room invite, candidates = the inviter plus `ACTIVE` admins, hint =
      the space name). For an open space, `shareOffer(spaceId, target)` sends an offer with the current frontiers.
    - `offers`; `acceptOffer(spaceId, inviter)` (the control join via `publishMemberJoin`; the room joins are the
      reconciler's); `dismissOffer`.
    - `leave` (control first; the owner must name a successor), `kick`, `ban`, `unban`, `withdrawInvite`, `grantAdmin`,
      `revokeAdmin`.
- **`RoomService.rooms`** keeps standalone rooms only (`space_id IS NULL` and not `SPACE_CONTROL`). `RoomDetails` gains
  the effective bits (a public wrapper or a set of a public `RoomAccess` enum, whichever the GUI boundary standard
  prefers; record the choice). `RoomService.leave` refuses for a linked room (R9).
- **`MessagingService`:** send, react and pin refuse with `NotPermitted` without the bit (from `access_bits`), in every
  room; `setTyping` is a no-op without `WRITE`; typing from accounts without `WRITE` is dropped (I15).
- **`DefaultCallService`:** space `TEXT_CHANNEL` rooms refuse call initiation; voice rooms allow joining with `READ`;
  without `WRITE` (SPEAK) the local client stays muted; `CallMediaRouter` drops incoming audio tracks from accounts
  without `WRITE` in that room (I15).
- `PublicApiSurfaceTest` / `GuiApiBoundaryTest` updated.

**Tests:** service tests per refusal and per action order (the control event is written before any room event); the
offer accept flow with fakes; the call refusals; the typing drop.

**Verify:**
`./gradlew :core:jvmTest --tests '*SpaceService*' --tests '*RoomService*' --tests '*MessagingService*' --tests '*CallService*' --tests '*PublicApiSurfaceTest'`

---

## C1.13 — Wiring

- **`NodeGraph`:** construct `SpaceRepository`, `SpaceOfferInbox`, `SpaceReconciler` and `SpaceService`, and pass flows
  as constructor inputs (no launch/collect in wiring): the reconciler's triggers come from the room projector's
  `stateChanges`; `mediaChanges` gains the control rooms' metadata changes.
- **`OrchestratorRuntime`** gains `spaces: SpaceService`.
- **Boot order:** the global projector, then the room projector sweeps (control rooms first), then the reconciler's boot
  pass.

**Verify:** `./gradlew :core:jvmTest`, and `./gradlew :core:jvmTest -PintegrationTests=true --tests '*Integration*'` if
a
space integration test is added (optional; WebRTC natives may be flaky).

---

## C1.14 — GUI (C1 scope)

GUI docs as in A8, plus `docs/modules/gui/04-screens.md`.

- Spaces live in the existing icon rail, Discord-style, under Home, Friends and Inbox: one icon per space (initials
  until C3 brings avatars), an unread dot and mention badge summed over its rooms, then the add-space button. The
  order is the user's: icons are dragged to reorder, and dropping one onto another makes a folder (a collapsed
  folder shows a grid of its spaces, an expanded one lists them in a tinted column). Order and folders are a
  device-local GUI preference, like mute and hide. When the icons outnumber the window, the space part of the rail
  scrolls (wheel and drag, no visible scrollbar) while Home, Friends, Inbox and the add buttons stay put.
- Clicking a space opens its view: the space pane replaces the room list (the space name on top, then the rooms in
  default sections, text rooms then voice rooms, each collapsible; voice rooms show the call affordance and text
  rooms don't; hidden rooms behind a reveal toggle; broken links are not shown). The space remembers its last room
  per window and opens it, else its first text room. Home keeps the standalone rooms and the pending offers.
- In a space room the members button shows the space's members on the right, grouped by role; membership follows
  the space, so there is no add or manage there.
- Clicking the space name opens the space profile, a modal like a user's profile: background (a placeholder until C3),
  icon,
  name, description (the `description` text entry), member and room counts, an invite button, and for admins a manage
  button whose dialog edits the name and description in C1.
- Invite people from the space header or the profile: an admin invites (invite events, then the offer); in an open
  space any member shares an offer. Withdrawing an invite and the offer status stay in C3's member management.
- Pending offers with accept/dismiss (the TTL is enforced by core).
- The composer, reaction and pin affordances follow the effective bits; an archived room or space shows read-only.
- Space rooms offer mute and hide, never leave (R9).
- Create a space; create a room (name, type, default access).
- Keyboard room navigation walks the rooms of the open space, or the standalone rooms at Home.

**Verify:** `./gradlew :composeApp:jvmTest`, then owner checkpoint 4 with three nodes.

---

## C1.15 — Docs

- `docs/modules/room events.md`: the room-tier extensions (statuses, bits, settings, the new kinds, the concurrency rule, the
  per-bit render predicate, room bans) and the control vocabulary; §10's `spaceId` reservation is now in use.
- `docs/guide.md` §4: rows for `room_access_boundaries`, the new `rooms` / `room_members` columns, `space_rooms`,
  `space_room_access`, `space_offers`; `metadata_entries` / `media_refs` gain the room projector as a writer. §8: the
  not-done list.
- `docs/modules/message-storage.md`: the render predicate.
- `docs/modules/gui-api.md`: `SpaceService` and the room/messaging changes.
- `docs/modules/file/`: the media scope rule for the control room.

---

# C2 — custom roles

## C2.1 — Protocol and schema

- `RoomEventKind` 17–21 (control rooms only):
  - `RoleCreated(roleId, metadata entries)`;
  - `RoleMetadataSet(roleId, entries)`;
  - `RoleAssign(account, roleId)`;
  - `RoleUnassign(account, roleId)`;
  - `RoleDeleted(roleId)`.
- `roleId` is random (`Uuid.random()` by the author), never reused.
- `5.sqm`: `space_roles(space_id, role_id)` (live roles only: the fold recomputes deletions from history on every
  run, so no tombstone column) and `role_assignments(space_id, role_id, account_id)`. Role metadata goes to
  `metadata_entries` with a new subject kind `ROLE`.
- Role metadata keys (fold-opaque, GUI-read): `name`, `colour` (`#RRGGBB`), `order` (a fractional key: sorts
  lexicographically, a move writes only the moved role's key between its neighbours, ties by role id; the default
  role always sorts last), `hoist` (`true` groups its holders in the members panel).
- Codec tests.

## C2.2 — Fold and desired state (lead)

- `SpaceState` gains roles and assignments. Handlers follow spaces.md §C.7: structural admin; assign only to an `ACTIVE`
  account with an existing role; `MemberRemove` / `MemberBan` clear assignments; a deleted role is final.
- Each (account, role) is an access key under the concurrency rule (an unassign concurrent with an assign wins).
- `SpaceDesiredState`: `extraBits` = the union of the assigned roles' bits on the room; `READ` through a role makes the
  account a member.
- Extend `RoomFoldTest`, the fuzzer and the convergence test with roles.

## C2.3 — Service and GUI

- `SpaceService`: `createRole`, `setRoleMetadata`, `assignRole`, `unassignRole`, `deleteRole` (control first, then the
  room `SetAccess` / adds / removes); `setRoomAccess(defaultRoleBits)` becomes `setRoleAccess(roomId, roleId, bits)`
  for every role, the default one included; `SpaceDetails` lists roles (metadata, per-room bits) and each member's
  roles.
- GUI:
    - the role editor in the manage dialog (edits a local draft; one Save writes the diff, see
      `docs/modules/gui/04-screens.md`):
      the default role listed first (name and per-room bits editable, never
      deleted or assigned), then the custom roles in order; name, colour, hoist, reorder, the per-room bits matrix,
      and a Members list to assign and unassign;
    - the member profile shows the member's roles as coloured chips;
    - a member's name takes the colour of their highest-ordered coloured role;
    - the members panel groups by role only: one group per hoisted role in order (a member under their
      highest-ordered hoisted role, owner and admins marked with a badge), then the rest.

**Verify:** `./gradlew :core:jvmTest :composeApp:jvmTest`

---

# C3 — the rest of the GUI

- Member management: kick, ban/unban, admin grant/revoke, offer status of invites, withdraw (**built:** the manage
  dialog's Members section, `SpaceMemberRules`, immediate actions with confirmation for kick and ban; resend is
  `invite`, no delivery status).
- Join policy toggle; room and space archive/unarchive (owner-only for the space); the archived tab (**built:** the
  join policy switch is a draft edit, `SpaceDiff.joinPolicy`; space archive is an immediate owner action on the
  overview page).
- The room tree from metadata (category, ordering keys) replaces C1's default text/voice sections in the space pane
  (**built:** `SpaceRoomTree`, drag, "Move to category…", "Rename category", room archive and the Archived section);
  space and room avatars and backgrounds (hot media, I4) fill the rail icon, the folder grid and the space profile
  (**built:** pictures: `SpaceService.setSpaceMedia`, keyed by media key, sharing `ProfileImageImporter` with the
  account
  profile; icon and banner pickers on the manage dialog's overview, shown on the rail, the folder grid and the space
  profile).
- The manage dialog grows the member management, join policy and archive above; leave the space (with the owner's
  successor) from the space name menu. (**built:** `LeaveSpaceDialog`, from a "..." menu in the
  space pane header.)
- Folder name and colour in the rail (**built:** right-click a folder, `FolderMenuHost`; `SpaceRailEntry.Folder.name` /
  `colour`).

**Decisions (agreed 2026-12-16):**

- **Members** is a section of the manage dialog's nav, below the roles: each member row offers kick, ban and admin
  grant/revoke as the core's authority allows; a Banned list with unban; invited accounts listed as "Invited" with
  Resend offer (`shareOffer`) and Withdraw. No offer delivery status (TODO [Finishing touches]: it would need a
  persisted push ACK, like the pending handover).
- **Room tree:** room metadata `category` (a name; blank = above every category) and `order` (one fractional base-62
  key across the space, as role `order`), both through `setRoomMetadata`. Categories follow the order of their first
  room; there is no category list. Renaming a category rewrites `category` on each of its rooms. Admins drag rooms in
  the space pane (within and between categories) and get "Move to category…" in a room's menu.
- **Pictures:** space media (icon, banner) only, no room avatars. The core's space media API is keyed by media key,
  not one parameter per picture, so further media can be added without an API change. The editor reuses the account
  profile's image pipeline; the rail icon, the folder grid and the space profile show them.
- **Hidden-roles list dropped** (no use once unreadable rooms never reach the GUI).
- **Join policy:** an "Open" toggle on the manage dialog's general page. **Space archive** (owner, with confirmation)
  on the same page; **room archive** in the room's menu for admins; archived rooms in a collapsed "Archived" section at
  the bottom of the space pane. Creating a room stays hidden in an archived space.
- **Leave** from the space name menu; the owner must pick an `ACTIVE` member as successor (the member picker), then
  confirm; the handover banner follows.
- **Folders:** right-click a rail folder → Rename and a colour from the role palette; local preferences.

**Verify:** `./gradlew :composeApp:jvmTest`, then owner checkpoint 5.
