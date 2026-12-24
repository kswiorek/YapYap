# Plan — friends, DMs and room placement

Design: [`friends.md`](../../modules/friends/friends.md) (§ numbers below are its sections). Prerequisite §3.7 (no writes before the local
device is confirmed) has landed.

Phases run in order: each leaves the build green with its tests. F5 and F6 both need only F4's API and can run side by
side. Every phase follows the standards in `.maister/docs/` (layering, data ownership, `Default*` pairs, typed ids,
sealed vocabularies, hand-written test doubles, no extensions on our own types) and updates the docs it changes in the
same change; F7 collects what is left.

Future-work markers: the self room (§10) is not built here. Where it will plug in, leave a
`// TODO: [Self room] …` comment saying what moves there (F1 `directRoomId`, F5 the room list where "close DM" will
go).

After the pragmatic review ([`pragmatic-review.md`](pragmatic-review.md) §10) the fold lost its rejected state and the
cooldown moved to the GUI (friends.md §4.4); the phase notes below describe what was built first.

---

## F1 — Protocol and the pair directory

**`protocol/ProtocolTypes.kt`**

- `RoomType.DIRECT(3)` with a KDoc (pair-derived id, frozen membership). Every exhaustive `when` over `RoomType`
  gains its leg; GUI lists keep treating `DIRECT` as a listable chat.

**`protocol/envelopes/RoomEventPayload.kt`**

- `RoomEventKind.RELATION_SET(22)`; `RoomEventPayload.RelationSet(value: RelationValue, extensions)`.
- `RelationValue` (`NONE(0)`, `FRIEND(1)`, `DECLINED(2)`, `BLOCKED(3)`): an unknown byte decodes to `NONE`.
- Codec beside the other kinds; the `when` in `decode` and the fold's `when` get the new leg (the fold ignores it until
  F3).
- `RoomCreated.init`: a `DIRECT` genesis is not refused by the codec (its shape is the engine's check, F2).

**`orchestrator/dag/RoomIds.kt`**

- `directRoomId(crypto, a, b)`: SHA-256 of `"YapYapDirectRoomV1" || lower || higher` through `hashedUuid`; `require`
  two distinct accounts. `// TODO: [Self room]` at the refusal.

**`orchestrator/dag/DirectRooms.kt`** (interface + `DefaultDirectRooms`)

- `pairOf(roomId): DirectPair?` (`DirectPair` in `DagTypes.kt`). The local account's DM id needs no directory:
  callers use `RoomIds.directRoomId` directly.
- Each lookup reads the account ids (`IdentityReader.getAllAccountIds`, one small query) and hashes the pairs of any
  new account, so a freshly folded account counts at once and no change flow is needed (the global projector is built
  after the engine). Removed accounts keep their rows, so their pairs stay; a deleted stand-in's pairs go. Wired in
  `NodeGraph` in F2, with its first user.

**Tests**

- Codec round trips: `DIRECT` in `RoomCreated`, `RelationSet` for every value, an unknown value, extensions.
- `directRoomId`: symmetric, distinct from a genesis-derived id for the same accounts, refuses one account.
- `DefaultDirectRooms`: every pair present, rebuilt on a new account, removed accounts kept.

---

## F2 — Engine

**`orchestrator/dag/DefaultDagEngine.kt`**

- `structuralCheck` after decoding:
    - the room id is in `DirectRooms` and the author is not one of the pair → `REJECTED` (any node kind, before or
      after a genesis);
    - a `RoomCreated` naming `DIRECT`: exactly two distinct members, the author among them, no space id, owner,
      settings or bans, and `roomId == directRoomId(pair)`, else `REJECTED`; it skips the genesis-hash derivation;
    - every other `RoomCreated` keeps the genesis-hash derivation.
- `ensureDirectGenesis(other: AccountId): DagPayload.RoomEvent?` on `DagEngine`: under the mutex,
  `requireLocalDeviceConfirmed()`, then mint and store a `DIRECT` genesis only when the room has no `VERIFIED`
  `DIRECT` genesis (a repository query: a parentless `VERIFIED` `ROOM_EVENT` in the room). Returns the minted node, or
  null. The room row is ensured as `DIRECT`.
- `createRoom` refuses `RoomType.DIRECT` (`require`): DMs come only through `ensureDirectGenesis`.
- `append` in a DM whose only stored nodes are orphans: the frontier is the minted genesis, so the existing
  "frontier empty but room has messages" refusal must not fire after a mint (verify; adjust the check to chainable
  nodes if it does).

**`orchestrator/store/MessageRepository`** (+ `Message.sq`): `hasVerifiedGenesis(roomId)`.

**Tests** (`DefaultDagEngineTest`, new `DefaultDagEngineDirectTest`)

- Each malformed `DIRECT` genesis `REJECTED`; a valid genesis by either side `VERIFIED`.
- Outsider nodes (text, room event, genesis) `REJECTED` with and without a stored genesis.
- Two geneses in one room; nodes on both roots; a later node merging both tips.
- `ensureDirectGenesis`: mints once, not when a `VERIFIED` genesis is stored, mints when only orphans are stored,
  refused while provisional.

---

## F3 — Fold, projection, data

**`orchestrator/fold/room/RoomFoldTypes.kt`**

- `AccessKey.Relation` (the pair) and `AccessKey.Block(account)`.
- `RoomFoldOutput.relation: PairRelation?`: base state (`NONE`, `REQUESTED`, `FRIENDS`, `REJECTED`), the acting
  account, the rejection's `createdAt`, the block's author and node, the cause node. `RoomFoldNode` carries the
  node's `createdAt` if it does not already.

**`orchestrator/fold/room/RoomFold.kt`**

- `run()`: in a `DIRECT` room only `RoomCreated`, `RelationSet` and pins are applied; every other event is skipped.
- `onGenesis` for `DIRECT`: both accounts `MEMBER`, `ACTIVE`, no owner seat granting anything, bits
  `READ | WRITE | REACT | PIN`.
- `onRelationSet`: the §4.2 table. `FRIEND` checks `voidedWidening(Relation)`; none / `DECLINED` / `BLOCKED` call
  `recordNarrowing(Relation)`. `BLOCKED` also narrows `Block(author)` and `put`s the other account `REMOVED` with the
  block as removal node; an unblock checks `voidedWidening(Block(author))` and restores through `restoreFormer` with
  a `MemberAdmission(unblock, {author})`. A relation event by an account blocked at its position is a no-op.
- `RoomRevocationState` carries the new keys like every other key (no new machinery).

**`orchestrator/fold/room/RoomEventProjector.kt`**

- `commit` passes `output.relation` into `RoomFoldCommit`; a change emits `RoomStateChange.RelationChanged(roomId)`.
- `publishRelation(roomId, value)`: through `publishEvent`; the broadcast already reads `ACTIVE` members, so a block
  reaches only the own account (assert in a test).

**Schema** — `Room.sq` + `7.sqm`

- `room_relations(room_id PK FK rooms, state, requester_account_id, requested_at, rejected_at, cause_node_id)`,
  written by `RoomFoldStore.commit` in the same transaction (replaced per DM, deleted for any other room). `state` is
  stored as the `RelationState` name: the generated code is public, the type internal.
- Done differently: blocks have no column, a block is the other account's `REMOVED` row; none, `DECLINED` and a
  repeated block narrow even where they change nothing, and an unblock is judged by the block key's history in the
  node's own ancestry (the DM fuzzer found both). Like the room fold, the DM fold is a function of the canonical order,
  not of every topological order: the fuzzer asserts the invariants and planted concurrency outcomes on every seed (a
  narrowing voids a concurrent `FRIEND`, a block beats a concurrent unblock, concurrent first requests make friends).
- `docs/guide.md` §4: add the table to the rooms row (owner orchestrator, writer the room fold).

**Tests**

- `RoomFoldTest` / new `DirectRoomFoldTest`: the freeze (every ignored kind, a hacked `MemberAdd`), `RelationSet`
  ignored outside `DIRECT`, each row of the §4.2 table, the concurrency cases of §4.2 in both canonical orders, block →
  `REMOVED` with its node, unblock → `ACTIVE` with an admission, events by the blocked account ignored.
- Two geneses in either order: same members, both `MEMBER`, same relation.
- `DirectRoomFoldFuzzTest` beside `RoomFoldDynamicsFuzzTest` (random relation events from both accounts and two
  devices each, order-independence and fixpoint convergence).
- Migration test for `7.sqm`.

---

## F4 — Sync, services, API

**Sync** (`orchestrator/sync/`)

- `VisibilityScope.Except(node)`: everything but `node` and its descendants. `DefaultRoomVisibility.scope` returns it
  for a `REMOVED` row in a `DIRECT` room; `isVisible` answers it with a descendant check; `DefaultSyncPayloadProvider`
  walks it (seeds as for `All`, filtered).
- `DefaultFrontierSnapshotProvider`: for a `DIRECT` room where the peer is `REMOVED`, advertise
  `findRoomFrontier(roomId, excluding = blockNode)` instead of dropping the room.
- `DefaultSyncCoordinator.rePushRemoval`: returns early for `DIRECT`.
- `Message.sq`: the descendant CTE (down `message_parents_parent_idx`) and the excluding frontier query.

**`RoomService`**

- `directRoom(account): RoomId`; `room(roomId)` builds details for a DM with no row from `DirectRooms`.
- `RoomDetails`: drop `isGroup`; add `directAccount: AccountId?`, `ownContent`, `othersContent`, `ownStart`. The flags
  come from one statement over the room list (rendered `TEXT`/`CALL` nodes by account), not one per room.
- `groupRoomsWithMembers(members: Set<AccountId>): List<RoomId>` (exact `ACTIVE` set, newest activity first).
- `RoomEventRefusal.DirectRoom` for add, remove, leave, admin, invite, ban on a DM.

**`MessagingService`, `CallService`, reactions, pins**

- Before the access check, a DM room id (`DirectRooms.pairOf`) calls `ensureDirectGenesis`; a minted genesis is
  pushed with the write (the existing fan-out reads members after the fold commits it).

**`FriendService`** (`runtime/friend/`, interface + `DefaultFriendService`, `runtime.friends`)

- `relations: StateFlow<Relations>` (friends, incoming with the cooldown applied, outgoing, rejected with
  `requestAgainAt`, blocked), refreshed on `RoomStateChange.RelationChanged` and account changes.
- `request`, `withdraw`, `decline`, `removeFriend`, `block`, `unblock` → `Outcome<FriendRefusal>` (unknown account,
  removed account, local account, not ready, not applicable in the current state, cooldown).
- Each action: `ensureDirectGenesis`, then `publishRelation`.
- `OrchestratorConfig.friendRequestCooldown = 30.days` with a `require(> 0)`.

**API**

- `PublicApiSurfaceTest`: `FriendService`, `Relations`, `FriendRefusal`, the new `RoomDetails` members and refusal.
- `docs/modules/gui-api.md`: the friends section.

**Tests**

- Silent block end to end on two fake nodes: no push after the block, block node and descendants never served,
  frontier of the visible set advertised, no re-push; unblock → history push, messages written during the block
  render on the blocker's side.
- F-R5 races: two first messages from both sides; a stale device writing into a DM it has not synced.
- Placement flags from `Text` and `Call` only; reactions and pins do not count; one query.
- `DefaultFriendServiceTest`: every action and refusal, Pending from a content-less DM, the cooldown both ways,
  rejected requests.
- `DefaultRoomServiceTest`: details for a DM with no row, the refusals, the exact-set lookup.


**Done differently.** No core `groupRoomsWithMembers`: the GUI matches exact member sets over the room list it already
holds (members, previews). The genesis is minted through one projector step, `RoomEventProjector.ensureDirectRoom`,
which messaging, reactions, pins, calls and `publishRelation` call before their checks, instead of each service
calling the engine. Relations are read in one statement (`RoomRepository.directStandings`: the other account's row
and the relation of every DM). `JoinRefusal.NOT_READY` added for a call that would mint a DM on a provisional device;
`DIRECT` rooms hold calls and ring like text channels. The F-R5 races and the silent block are tested per layer (engine:
two geneses and writes on orphans; fold: either canonical order; sync: serve scope, frontier, no re-push), not on two
fake nodes: no such harness exists.
---

## F5 — GUI: placement and filters

- `state/RoomPlacement.kt`: a pure `placementOf(details, relations, local)` → `MAIN`, `OTHERS`, `BLOCKED`, `HIDDEN`
  per §5.2, with a decision-table test and the transition cases.
- `RoomsController`: lists per placement; counts for Others and Blocked.
- `RoomList.kt`, `RightPanel.kt`: `isGroup` → `type == DIRECT`; unnamed group rooms titled by member names with a
  group icon; DM rows show the other account; entries for Message requests and Blocked.
  `// TODO: [Self room]` where "close DM" will go.
- `MessageNotifier`, `TaskbarBadgeController`: Main only; Others counts only.
- `CallNotifier`: ring in Main only.
- Typing: send and show only in Main.
- Attachments and embeds: click to load in Others and Blocked.
- Space offer inbox: hide offers from inviters I blocked.
- A blocked DM's composer replaced by "Unblock to message".

---

## F6 — GUI: friends

- `state/FriendsController` over `runtime.friends`.
- Friends home (`screens/friends/`): tabs Online / All / Pending / Blocked, Add friend search over `ACTIVE` accounts
  with Message and Add friend; Pending with incoming (Accept, Decline, Block), outgoing (Withdraw) and rejected
  (Dismiss). Dismissals and the Pending seen-state in `UiPreferences` beside the read state,
  `// TODO: [Self room]` at the dismissal store.
- Account actions (right-click as `ContextMenuItem` lists, the profile card): Profile, Message, the relation action,
  Block / Unblock; Message opens `directRoom`.
- Account pickers (create room, add members, invite to a space): friends plus Main-list members, narrowing by typed
  text, exact-name escape hatch, `ACTIVE` only, never the local account.
- Create room: the duplicate-conversation prompt (Show / Cancel / Yes).
- Block confirmation with the §7.6 text; Add friend disabled during the cooldown with its date.
- Strings as single-line Compose resources; touch variants through `YapActionList` sheets.

---

## F7 — Docs and close-out

- `docs/guide.md`: §4 row (if not done in F3), §8 friends moves to Working.
- `docs/modules/room events.md` §2–§3 (and §5, §6 for the DM serve scope and the skipped re-push): the `DIRECT` exceptions.
- `docs/modules/gui-api.md` (if not done in F4); `docs/modules/friends/friends.md` status → implemented.
- `.maister/docs/project/roadmap.md` and `vision.md` summaries; `INDEX.md` last-updated line.
- Two-node manual check on the desktop: request, accept, message, reject with cooldown, block and unblock.
