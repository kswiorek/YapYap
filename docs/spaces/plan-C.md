# Plan C — spaces

Design: [`spaces.md`](spaces.md) Module C (S1–S11) and decisions I7–I31. Conventions: [`plan.md`](plan.md).
Prerequisites: A (metadata entries, `media_refs`, `MediaPush`) and B (`messages.authorization`, `REACTION`/`PIN`,
`recomputeMarksOf`, `RoomStateChange.AuthorizationChanged`) have landed.

C1 lands with **only the default role**. C2 adds custom roles and C3 the rest of the GUI.

---

# C1 — substrate, control fold, evaluator, offers and joins

## C1.1 — Protocol: DAG format v2, space claim, ids (lead review)

**`protocol/ProtocolTypes.kt`:**
- `@JvmInline public value class SpaceId(public val value: Uuid)` with `val controlRoomId: RoomId get() = RoomId(value)`
  (I16).
- `RoomType.SPACE_CONTROL(4)`. `UNKNOWN` keeps 3; GUI lists filter `SPACE_CONTROL` like `GLOBAL_CONTROL`.
- `internal data class SpaceClaim(val spaceId: SpaceId, val spacePrevIds: List<MessageId>)`, in
  `protocol/envelopes/DagPayload.kt` next to `MessagePayloadHeader`.

**`DagPayload.kt`:**
- `FORMAT_VERSION = 2`. Header layout v2: after `createdAt`, a presence byte (0/1). When it is 1, `spaceId` (uuid) and
  `spacePrevIds` (id list, decode bound `MAX_WIRE_ID_LIST`) follow.
- `MessagePayloadHeader` gains `spaceClaim: SpaceClaim?`. `DagFrame.read` accepts format 1 (claim = null, the old
  layout) and format 2, and fails on anything else. `encodeNode` always writes v2.
- The `DagPayload` interface gains `val spaceClaim: SpaceClaim?`. Every node class takes it as a constructor param
  (default `null`) and decodes it from the header: `Text`, `Opaque`, `GlobalEvent`, `RoomEvent`, `Call`, `Reaction`,
  `Pin`.
  - The event classes carry it so that a claimed event can be stored and REJECTED (I8), never silently dropped.
  - Keep field equality; include `spaceClaim` in the hand-written `equals`/`hashCode` where those exist.
- `Text.ENCODED_HEADER_RESERVE_BYTES` grows by the claim's fixed part (1 + 16 + 4). Update its KDoc arithmetic.
  - Pre-existing and out of scope: the reserve assumes few `prevIds`. Note it in the step report; don't fix it here.
- **Drop `RoomCreated.spaceId`** from `RoomEventPayload` (codec field), `RoomCreatedDraft.spaceId`,
  `DefaultRoomEventProjector.commit`'s `spaceId` argument, and the now-unused Room.sq query
  (`updateRoomSpaceId` / the `spaceId` param of `mergeRoomFromGenesis`). The catalog writes `rooms.space_id` from C1.9.

**Tests:**
- `DagPayloadFormatTest`:
  - a v1 byte fixture still decodes, with a null claim, and re-encodes to its received bytes (wire truth);
  - a v2 round trip with and without a claim, for every node type;
  - format 3 fails.
- `DecodeBoundsTest`: 257 `spacePrevIds` fails.
- `DagPayloadReceivedBytesTest` covers claimed nodes.

**Docs:** `docs/message-storage.md` §2 (v2 layout, v1 read kept per I7); `docs/room events.md` (`RoomCreated.spaceId`
removed).

**Verify:** `./gradlew :core:jvmTest --tests '*DagPayload*' --tests '*DecodeBounds*' --tests '*RoomEvent*' --tests '*CallNode*'`

---

## C1.2 — Protocol: space events

New `protocol/envelopes/SpaceEventPayload.kt`, mirroring `RoomEventPayload.kt`'s structure (sealed interface, `kind`,
`encode`, per-kind `decode`, exhaustive top-level `decode`).

**Vocabulary (same file, or `SpaceTypes.kt` if it grows):**
- `@JvmInline value class RoleId(val value: Uuid)`.
  - The default role id is `RoleId(uuidFromHash("YapYapDefaultRoleV1" || spaceId bytes))`, a function next to the
    space id derivation (I28).
- `@JvmInline value class AccessBits(val mask: Int)` with `READ = 1`, `WRITE = 2`, `REACT = 4`, `PIN = 8`, `ALL`,
  `has`, `or`, `minus`.
  - Wire: one byte.
  - Unknown high bits are preserved, and the fold ignores them.
- `data class NamedTips(val roomId: RoomId, val tips: List<MessageId>)`.
  - Wire: room uuid + id list (decode bound `MAX_WIRE_ID_LIST`); the list of rooms is bounded by `MAX_WIRE_ID_LIST`.
- `data class RoomAccessEntry(val roleId: RoleId, val bits: AccessBits)`.

**Kinds** (`SpaceEventKind`, wire values fixed now; C2 appends 15–19):

| # | Kind | Body |
|---|---|---|
| 1 | `SpaceCreated` | initial invites (account list, bound `MAX_WIRE_ID_LIST`), metadata entries, media entries |
| 2 | `MemberInvite` | target |
| 3 | `MemberJoin` | empty |
| 4 | `MemberRemove` | target, successor?, named tips |
| 5 | `MemberBan` | target, named tips |
| 6 | `MemberUnban` | target |
| 7 | `AddAdmin` | target |
| 8 | `RemoveAdmin` | target, named tips |
| 9 | `SpaceConfigSet` | key, value?, named tips |
| 10 | `SpaceMetadataSet` | metadata entries, media entries (diff) |
| 11 | `RoomDeclared` | room type (`TEXT_CHANNEL` / `VOICE_CHANNEL` only), access entries, setting entries, metadata entries, media entries |
| 12 | `RoomAccessSet` | roomId, roleId, bits, named tips |
| 13 | `RoomSettingSet` | roomId, key, value?, named tips |
| 14 | `RoomMetadataSet` | roomId, metadata entries, media entries (diff) |

- Registered keys are string constants in the same file.
  - Space config: `joinPolicy` (`"open"` / `"closed"`, default closed) and `archived` (`"true"` / null).
  - Room setting: `archived`.
- Decode enforces framing only. Semantic checks are the fold's, as in A1.

**`DagPayload.SpaceEvent`:**
- Shaped like `RoomEvent`, with `DagPayloadType.SPACE_EVENT(7)` and the event body v1.
- Add it to `DagPayload.decode`.
- **Derivations** in a new `orchestrator/dag/SpaceIds.kt`, mirroring `RoomIds.kt`:
  - `deriveSpaceId(genesis)` = `uuidFromHash("YapYapSpaceIdV1" || genesisMessageId || author || createdAt || eventBytes)`;
  - `deriveSpaceRoomId(declaredMessageId, spaceId)` = `uuidFromHash("YapYapSpaceRoomIdV1" || declaredMessageId || spaceId)`;
  - `createSpaceGenesis(...)`, like `RoomIds.createGenesis`.

**Tests:**
- `SpaceEventPayloadCodecTest`: a round trip per kind, canonical bytes.
- `DecodeBoundsTest`: tip lists and room lists over bound.
- Derivation tests: the genesis id matches, a tampered genesis derives a different id, and the room id is deterministic.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceEvent*' --tests '*DecodeBounds*' --tests '*SpaceIds*'`

---

## C1.3 — One fixpoint driver (lead; mechanical)

I11. New `orchestrator/fold/seal/FoldFixpoint.kt`:

```kotlin
internal inline fun <K, R> foldFixpoint(
    initialKey: K,
    walk: (carried: K) -> R,
    keyOf: (R) -> K,
    rank: Comparator<R>,
    onOscillation: () -> Unit,
    onWalk: (walkIndex: Int, result: R) -> Unit,
): R
```

- Same algorithm as today: carried key, history map, break on a repeat, pick the maximal by `rank` on oscillation.
- `inline`, so the global fold's suspend `replayFold` can be called inside `walk`.
- `roomFoldToFixpoint` and the global `foldToFixpoint` become thin wrappers over it, with signatures unchanged for
  their callers. The existing `RevocationState` / `RoomRevocationState` stay as the keys.
- No behaviour change: the global and room fuzzers and fold tests pass **unchanged**. Do not edit the tests.

**Verify:** `./gradlew :core:jvmTest --tests '*Fold*'` (owner checkpoint 3 covers this and C1.4).

---

## C1.4 — Seal kernel and membership rules (lead; mechanical, then a design change)

**Kernel**, `orchestrator/fold/seal/SealKernel.kt`, extracted from `replayRoomFold`'s local functions:

```kotlin
internal data class SealKey<P>(val kind: SealKind, val principal: P)   // SealKind: DEMOTION, BAN, WITHDRAWAL, JOIN_CLOSE
internal class SealWalk<P>(
    order: List<MessageId>,
    ancestors: Map<MessageId, Set<MessageId>>,
    carried: Map<SealKey<P>, MessageId>,
    revokes: (sealNode: MessageId, principal: P) -> Boolean,   // "does this node revoke that principal"
) {
    val seals: Map<SealKey<P>, MessageId>          // this walk's discoveries
    fun mint(key: SealKey<P>, node: MessageId)       // first in canonical order defines it
    fun sealOf(key: SealKey<P>): MessageId?          // walk shadows carried
    fun mutuallyRevoked(seal: MessageId, id: MessageId, actRevokes: (P) -> Boolean, author: P): Boolean
    fun sealed(key: SealKey<P>, id: MessageId, actRevokes: (P) -> Boolean, author: P): Boolean   // position gate + ancestry, as today
    fun withinVouching(seal: MessageId, id: MessageId): Boolean      // id ∈ ancestors(seal) ∪ {seal}
}
```

`effectiveAdmin` stays in the membership rules because it reads the member map. The room fold's single seal kind
becomes `SealKey(DEMOTION, account)`.

**Membership rules**, `orchestrator/fold/membership/MembershipRules.kt`:
- The `MemberRemove` (with handover), `AddAdmin`, `RemoveAdmin` and `effectiveAdmin` logic moves into functions over
  `MutableMap<AccountId, FoldRoomMember>`, the owner slot and a `SealWalk<AccountId>`.
- `FoldRoomMember` moves to `fold/membership/` as the shared member row, renamed only if the standards demand it.
- The room fold calls these functions. Its forced `MemberAdd` and the genesis stay in `RoomFold.kt`.

**Order of work:**
1. Extract with **zero** behaviour change. `RoomFoldTest` and `RoomFoldDynamicsFuzzTest` pass unchanged; run them,
   commit.
2. Then the C-specific generalizations (statuses `INVITED`/`BANNED` handled by the rules' `isActive` checks, seal kinds
   beyond `DEMOTION`) land in C1.8, with their own tests.

**Verify:** `./gradlew :core:jvmTest --tests '*RoomFold*' --tests '*FoldDynamicsFuzz*'`

---

## C1.5 — Schema `4.sqm` and repositories

**Status enum (I14):** `RoomMemberStatus` gains `INVITED` and `BANNED` (`protocol/ChainStateTypes.kt`). Then:
- Fix every exhaustive `when` over it in `:core` and `:composeApp` with the intended meaning: only `ACTIVE` grants
  anything, and `BANNED` is treated like `REMOVED` (boundary = ban node).
- `DefaultRoomVisibility.scope` maps `BANNED` like `REMOVED`.

**`Message.sq`:**

```sql
CREATE TABLE message_space_parents (
    message_id TEXT AS MessageId NOT NULL,
    space_parent_id TEXT AS MessageId NOT NULL,
    PRIMARY KEY (message_id, space_parent_id),
    FOREIGN KEY (message_id) REFERENCES messages(message_id)
);
CREATE INDEX message_space_parents_parent_idx ON message_space_parents(space_parent_id);
CREATE TABLE message_eras (                     -- reduced era antichain (I18); written once per node
    message_id TEXT AS MessageId NOT NULL,
    space_node_id TEXT AS MessageId NOT NULL,
    PRIMARY KEY (message_id, space_node_id),
    FOREIGN KEY (message_id) REFERENCES messages(message_id)
);
CREATE INDEX messages_room_author_idx ON messages(room_id, sender_account_id);   -- incremental re-judge (I18)
```

**`Space.sq`** (new). It replaces the `spaces` placeholder in `Schema.sq`; delete `Schema.sq` if it is left empty.

```sql
CREATE TABLE spaces (
    space_id TEXT AS SpaceId NOT NULL PRIMARY KEY,        -- = control room id
    owner_account_id TEXT AS AccountId NOT NULL,
    join_policy TEXT AS JoinPolicy NOT NULL,             -- OPEN | CLOSED
    archived INTEGER AS Boolean NOT NULL,
    FOREIGN KEY (space_id) REFERENCES rooms(room_id)
);
CREATE TABLE space_rooms (                               -- the catalog
    room_id TEXT AS RoomId NOT NULL PRIMARY KEY,
    space_id TEXT AS SpaceId NOT NULL,
    declared_node_id TEXT AS MessageId NOT NULL,
    archived INTEGER AS Boolean NOT NULL,
    FOREIGN KEY (room_id) REFERENCES rooms(room_id),
    FOREIGN KEY (space_id) REFERENCES spaces(space_id)
);
CREATE TABLE room_access (
    room_id TEXT AS RoomId NOT NULL,
    role_id TEXT AS RoleId NOT NULL,
    bits INTEGER NOT NULL,
    PRIMARY KEY (room_id, role_id)
);
CREATE TABLE space_offers (                              -- device-local inbox (I12)
    space_id TEXT AS SpaceId NOT NULL,
    inviter_account_id TEXT AS AccountId NOT NULL,
    received_at INTEGER AS Instant NOT NULL,
    offer_payload BLOB NOT NULL,                         -- the encoded SpaceOffer, decoded by the store
    PRIMARY KEY (space_id, inviter_account_id)
);
```

**`Room.sq`:**
- `rooms.space_id` FK now points to `spaces(space_id)` typed `SpaceId`.
- `room_members` gains `access_bits INTEGER` (nullable; non-null on space-room rows only).
- `selectAllChatRoomIds` excludes `SPACE_CONTROL` and rows with a `space_id` (I24).
- Add `selectSpaceRoomIds(spaceId)`.

**`4.sqm`:** all of the above, including the table rebuild for `rooms.space_id`'s FK target and for `room_members`'s
new column. Follow persistence.md: FKs off, rebuild, `foreign_key_check`.

**Repositories:**
- New `orchestrator/store/SpaceRepository.kt` (interface + `Default*`):
  - space row upsert/read;
  - catalog upsert/read;
  - access rows replace-per-space;
  - offers insert/list/delete/expire.
- `MessageRepository` gains:
  - `insertSpaceParent`;
  - `findSpaceChildren(controlNodeId)`;
  - `insertEra(messageId, tips)`;
  - `eraOf(messageId)`;
  - `findEralessChainableInRoom(roomId)` (topological, parents first);
  - `updateAuthorization(ids, value)` (if B named it differently, reuse B's);
  - `findContentByAuthors(roomId, accounts)`;
  - `findByAuthorization(roomId, value)`.
- `RoomRepository.upsertMember` takes `accessBits`; add `upsertSpaceRoom(roomId, spaceId, type)`, which overwrites the
  provisional UNKNOWN row (I24).
- Register adapters for `SpaceId`, `RoleId`, `JoinPolicy` and `MessageAuthorization` in `DatabaseFactory`.

**Tests:** jvmTest repository tests per table; the migration applies on a database created at schema 3. Follow how
`2.sqm`/`3.sqm` were tested in A/B; if they weren't, add one migration smoke test here.

**Verify:** `./gradlew :core:jvmTest --tests '*Repository*' --tests '*Migration*'`

---

## C1.6 — Engine substrate: claims, space parents, holds (lead)

Read `DefaultDagEngine.kt` (`append`, `ingest`, `structuralCheck`, `closeGapsFor` and `refreshAncestryDown`) and
`docs/room events.md` §3–§6 first.

- **`append`:**
  - When the room's `rooms.space_id` is non-null, set `spaceClaim = SpaceClaim(spaceId, controlFrontier.take(MAX_WIRE_ID_LIST))`
    (I23).
  - An empty control frontier → `DagException.FrontierUnavailable(controlRoomId)`.
  - An empty room is fine: `prevIds = []`, which is a root (S6).
  - `ancestryComplete` also requires the claimed space parents to be present, VERIFIED and complete.
  - Insert the `message_space_parents` rows.
- **`structuralCheck`:**
  - A claim on `GlobalEvent` / `RoomEvent` / `SpaceEvent` → REJECTED (I8).
  - Empty `prevIds` is allowed for a claimed content node.
  - For `SpaceEvent`: only `SpaceCreated` may have empty `prevIds`, and it must pass the derivation check; the
    `roomId` must equal its own derived space id.
  - A claimed node whose `roomId` equals the claim's control room id → REJECTED (content never lives in the control
    room).
- **`ingest`:**
  - Compute `missingSpaceParents` = the claim ids not present **in the control room** (presence elsewhere counts as
    missing, like cross-room prevIds).
  - Orphaned when either list is non-empty.
  - Write `causal_hold` rows for both. No new column: the hold's orphan carries the claim, which decides how it
    closes.
  - Insert the `message_space_parents` rows.
  - `ancestry_complete` covers both dimensions.
- **`closeGapsFor(arrivedId)`:** a hold closes when the arrived node is in the orphan's room (today) **or** the orphan
  carries a claim whose control room is the arrived node's room and `arrivedId ∈ spacePrevIds` (the scoped flip; no
  other room sees a difference).
- **`refreshAncestryDown`:** after flipping a control-room node complete, cascade to `findSpaceChildren(nodeId)` as well
  as the same-room children.
- **`IngestResult.BecameOrphan`** gains `missingSpaceParents: List<MessageId>` (I27).

**Tests:** `DefaultDagEngineTest`:
- a claimed root is accepted;
- a claimed event is rejected;
- an unclaimed root in a standalone room is still rejected;
- a missing space parent → orphan + hold;
- the control node's arrival closes the hold and cascades completeness;
- cross-room `prevIds` in a space room are still missing;
- append in a space room writes the claim;
- append with an empty control frontier is refused.

**Verify:** `./gradlew :core:jvmTest --tests '*DagEngine*'`

---

## C1.7 — Engine: `createSpace`, `appendJoin`

- `DagEngine.createSpace(draft: SpaceCreatedDraft): DagPayload.SpaceEvent`:
  - mirrors `createRoom`: it mints the message id and derives the space id;
  - it ensures the `rooms` row (`SPACE_CONTROL`, name `""`) and stores the node VERIFIED + complete;
  - `SpaceCreatedDraft(invites, metadata, media)`.
- `DagEngine.appendJoin(spaceId: SpaceId, parents: List<MessageId>): DagPayload.SpaceEvent`:
  - appends a `MemberJoin` to the control room with the given parents, which it may not hold;
  - it ensures the `SPACE_CONTROL` row and stores the node as an orphan with holds for every absent parent;
  - it returns the node.
  - The caller mints the sync rows (C1.12/C1.14).
- `MessageDraft.SpaceEvent(event)` for ordinary control-room appends, rejecting `SpaceCreated` and `MemberJoin`
  (they have their own paths), like `RoomCreated` today.

**Tests:** `DefaultDagEngineTest`: the genesis derivation; refusal of a second genesis; a join stored as an orphan
with holds; the join chaining once the parents arrive.

**Verify:** `./gradlew :core:jvmTest --tests '*DagEngine*'`

---

## C1.8 — Control fold (pure; lead)

New `orchestrator/fold/space/SpaceFold.kt`. It is pure, like `RoomFold.kt`: kernel + membership rules + space handlers.

**Inputs:**
- order, nodes (`SpaceFoldNode(id, author, event: SpaceEventPayload?)`), ancestors and genesis;
- plus `knownRoomTips: (RoomId) -> …` is **not** an input. Named tips are inert for the fold (S1).

**Split each handler into authorize and apply:**
- `authorize(state, walk, node) -> Boolean` holds the positional checks and seals.
- `apply(state, event)` is a pure state transition with no checks.
- The evaluator re-applies applied events with `apply` alone for state-at-era (§C.4).
- Both live here; `SpaceState.apply` is internal and shared.

**`SpaceState`:**
- members (`FoldRoomMember` with `INVITED`/`ACTIVE`/`REMOVED`/`BANNED`), owner, join policy, archived;
- catalog `rooms: Map<RoomId, CatalogRoom(declaredNode, type, access: Map<RoleId, AccessBits>, settings: Map<String, String>)>`.

**Rules** (spaces.md §C.3, §C.4, §C.7, §C.8):
- `SpaceCreated` (genesis): author OWNER + ACTIVE; invitees INVITED; the default role's access starts empty.
- `MemberInvite`: structural admin; target neither BANNED nor ACTIVE → INVITED.
- `MemberJoin`: author INVITED at position, or `joinPolicy` open at position. Not sealed by
  `SealKey(WITHDRAWAL, author)`, `SealKey(BAN, author)` or `SealKey(JOIN_CLOSE, ·)`; not BANNED → ACTIVE MEMBER.
- `MemberRemove`:
  - membership rules (handover; own leave; admin removes others; owner irrevocable);
  - on an INVITED target it withdraws → status REMOVED, mint `WITHDRAWAL` seal;
  - on an ACTIVE target it mints `DEMOTION`.
- `MemberBan`: structural admin; owner unbannable → BANNED, mint `BAN`. A ban voids every event by the target outside
  its vouching set, admin acts and joins alike.
- `MemberUnban`: structural admin → REMOVED (may be re-invited), opening a new interval (post-unban events
  positional).
- `AddAdmin` / `RemoveAdmin`: membership rules; `RemoveAdmin` mints `DEMOTION`.
- `SpaceConfigSet`:
  - `joinPolicy`: structural admin; closing mints `JOIN_CLOSE`.
  - `archived`: owner only.
  - Unregistered keys: no effect.
- `SpaceMetadataSet`, `RoomMetadataSet`: structural admin; fold-opaque (applied or not; the projector merges the
  applied ones).
- `RoomDeclared`: structural admin; adds the catalog entry (derived id, type, access, settings).
- `RoomAccessSet`, `RoomSettingSet`: structural admin; the room must be declared at position.

**Outputs** (`SpaceReplayResult`):
- final `SpaceState`;
- `applied: List<MessageId>` (canonical order);
- seals;
- **`narrowings: Map<MessageId, Map<RoomId, Map<AccountId, AccessBits>>>`**: per applied event, the bits each
  account lost per room, computed as `effectiveBits(before) - effectiveBits(after)` for the accounts the event can
  affect:
  - the target for member events;
  - every ACTIVE member for default-role access edits and archives.

**`effectiveBits(state, account, room)`:**
- 0 unless ACTIVE;
- `ALL` for OWNER/ADMIN;
- else the default role's bits (C2: ∪ held roles);
- 0 without READ;
- `& READ` when the space or the room is archived.

Put it in `SpaceAccess.kt` beside the fold. The evaluator uses the same function.

**Fixpoint:** `foldFixpoint` (C1.3) keyed by the seal map; rank = most seals, then node order.

**Tests:**
- `SpaceFoldTest`: one test per rule above, including a racing join vs. a withdrawal, a backdated join after a close,
  a ban sealing an admin act, an unban reopening, owner-only archive, and narrowings.
- `SpaceFoldDynamicsFuzzTest`, paired with `RoomFoldDynamicsFuzzTest` (same structure, same permutation oracle).

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceFold*' --tests '*RoomFold*'`

---

## C1.9 — Space projector

New `orchestrator/fold/space/SpaceEventProjector.kt`, following `DefaultRoomEventProjector`'s shape: per-space mutex,
`start` / `stop`, triggers on ingest / reverify / global commit / boot, publish methods, `broadcast`.

- **Adapter:** the control room's `findFoldableInRoom` → canonical order, ancestors and nodes → `foldFixpoint`.
- **Commit:**
  - `spaces` row;
  - the control room's `room_members` (status and structural role; `removal_node_id` = defining remove/ban node);
  - catalog (`upsertSpaceRoom` for each declared room: type + `space_id`, overwriting UNKNOWN; `space_rooms` row);
  - `room_access`;
  - metadata: merge the applied `SpaceMetadataSet` / `RoomMetadataSet` diffs in canonical order (per key last wins,
    null deletes), then `MetadataRepository.replace` for `Space` and each `Room` subject with scope = the control room.
    Name bounds as in A: an ill-formed diff is not applied.
  - Deferred account rows as in the room projector.
- **`SpaceStateChange`** (sealed): `SpaceCommitted`, `MembershipChanged(spaceId, accountId)`,
  `CatalogChanged(spaceId)`, `MetadataChanged(subject)`, plus the fold result handle the evaluator needs (C1.10). The
  projector calls the evaluator directly after its commit, inside the same per-space lock. That is ordering, not a
  collector.
- **Publish:**
  - `publishSpaceCreated(draft)` (engine `createSpace`);
  - `publish(spaceId, event)` for every other kind (engine append).
  - Narrowing kinds get their named tips from a `NamedTipsWriter` (same package): for each room the event names, the
    room's frontier newest-first, filled up to the byte budget `MessageLimits` derives for one message, minus the
    event's other bytes, never refusing (I10).
  - Broadcast to ACTIVE control-room members; plus, on `MemberRemove` / `MemberBan`, the courtesy push of the node to
    the target (like the room tier's removal courtesy).
  - Hot media: `MediaPush.pushHot(controlRoomId, media)` (I4/A5).
- **Room projector dispatch (I24):** `DefaultRoomEventProjector` skips ingest/reverify triggers for rooms whose row is
  `SPACE_CONTROL` or has a `space_id`, and for payloads with a `spaceClaim` or of type `SPACE_EVENT`.
  `allChatRoomIds` already excludes them (C1.5).

**Tests:** `DefaultSpaceEventProjectorTest`: commit tables; the UNKNOWN row is overwritten by the catalog; metadata
diffs merge; named tips are bounded and never refused; the room projector ignores space rooms.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceEventProjector*' --tests '*RoomEventProjector*'`

---

## C1.10 — Eras and the space-room evaluator (lead)

New `orchestrator/fold/space/SpaceRoomEvaluator.kt` (adapter and commit) and `SpaceJudge.kt` (pure).

- **Era writing:**
  - For each space room, `findEralessChainableInRoom` in topological order:
    `era = maximal(claim.spacePrevIds ∪ ⋃ eraOf(parent))` over the control DAG's ancestors.
  - `insertEra`. Write once; never rewritten (I18).
- **State at era:**
  - `closure(era)` = the era tips plus their control-room ancestors (from the fold adapter's ancestor map).
  - Re-apply `applied ∩ closure` with `SpaceState.apply` in canonical order.
  - Memoize per era key (the sorted tips) within one evaluation run.
- **Judge** (pure, spaces.md §C.5): node n by A in R, with required bit b by type: `Text` → WRITE, `Call` → READ
  (I15), `Reaction` → REACT, `Pin` → PIN.
  1. Claim consistency (I19):
     - no claim in a declared space room, a claim to another space, or a room no declaration derives → INVALID;
     - no era yet → UNRESOLVED.
  2. `effectiveBits(stateAt(era(n)), A, R).has(b)` else INVALID.
  3. Seal check:
     - For every applied revocation r with `narrowings[r][R][A].has(b)`, r ∉ closure(era(n)), and R in r's named
       tips: if any of R's named tips are absent locally → UNRESOLVED, and request them (I20) via
       `requestFrontierSync(R, missingTips, candidates = control-room ACTIVE members)`.
     - Else n ∉ ancestorsOrSelf(named tips) → INVALID.
     - A revocation that does not name R never seals there.
     - A ban counts as losing every bit.
  4. Otherwise VALID.
- **Access rows:** from the current `SpaceState`.
  - READ → ACTIVE with `access_bits` and the structural role.
  - Lost READ → REMOVED with `removal_node_id` = the revocation node that removed it (from `narrowings`; the latest
    applied one).
  - Never READ → no row.
  - Never call `removeRoomMembersNotIn` here; delete only rows the evaluator itself decides are gone (none in C1).
- **Triggers and scope (I18):**
  - After each control commit: compute the affected set from the applied-set diff against the last commit (subjects of
    newly applied or dropped events; for default-role access / archive / room settings, the whole room).
  - Re-judge `findContentByAuthors(R, affected)` or whole rooms.
  - On room ingest: write eras for newly chainable nodes, judge them, and re-judge the room's UNRESOLVED rows (named
    tips may have landed).
  - On boot: full run.
- **Write:** `updateAuthorization` for changed rows only; `recomputeMarksOf` for changed REACTION/PIN rows; then emit
  `RoomStateChange.AuthorizationChanged(R)` (B's signal, I29) and an access change for `refreshCandidatesFor`.

**Tests:**
- `SpaceJudgeTest`: every branch above.
- `SpaceRoomEvaluatorTest`: eras written once and reduced; incremental equals full re-judge.
- **Two-DAG fuzzer** `SpaceRoomEvaluatorFuzzTest`: random control + room DAGs with claims and named tips, random
  arrival orders. The oracle checks:
  - every order converges to the same authorization column;
  - staleness collateral stays inside the window the design accepts;
  - the quiet-room sibling forgery is rejected.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceJudge*' --tests '*SpaceRoomEvaluator*'`

---

## C1.11 — Visibility, serve, render (I22, I25)

- **Visibility scope:** `VisibilityScope.BeforeRevocation(revocationNode)` for a REMOVED row in a space room. A node
  is visible iff the revocation is not in `closure(era(node))`. Add a repository query
  `eraIncludes(messageId, controlNodeId)`: a recursive CTE over the era tips' control ancestry.
  `DefaultRoomVisibility.scope` picks it when the room has a `space_id`.
- **Sync serve:** `DefaultSyncPayloadProvider.serveSync` filters the BFS by the new scope (nodes without an era are
  not served to a REMOVED requester). Control-room scopes are unchanged: `UpTo(removal or ban node)`.
- **Render:** in the eight KEEP-IN-SYNC queries, replace B's authorization line with:

  ```sql
  AND CASE WHEN (SELECT space_id FROM rooms WHERE room_id = m.room_id) IS NOT NULL
           THEN m.authorization = 'VALID'
           ELSE (m.authorization IS NULL OR m.authorization = 'VALID') AND <existing membership predicate>
      END
  ```

  Restructure each query so the membership predicate sits in the ELSE branch. Update the KEEP-IN-SYNC comment and
  B's mark reads.

**Tests:**
- Render queries: space-room content renders VALID only, including after the author leaves.
- Visibility: before/after a revocation.
- Serve: a REMOVED reader gets the pre-revocation era only.

**Verify:** `./gradlew :core:jvmTest --tests '*Visibility*' --tests '*SyncPayloadProvider*' --tests '*RoomFoldQueries*'`

---

## C1.12 — Sync wiring

- **`SyncCoordinator.requestFrontierSync`:** `senderAccount: AccountId?` becomes `candidates: Collection<AccountId>`
  (I26). Update the ping path to pass `listOfNotNull(sender)`, keeping its unknown-room semantics.
- **Space-parent orphans:** `processBecameOrphan` mints the `missingSpaceParents` rows in the **control room**, with
  candidates = control ACTIVE members ∪ the node's author.
- **Candidate refresh:** `refreshCandidatesFor` also runs on `SpaceStateChange` for the control room and on evaluator
  access changes for each affected space room (C.9). This is wired in `NodeGraph` as constructor inputs, like
  `roomChanges` today.
- **Discovery (I31):**
  - When the local account's access rows gain a space room it holds no messages of, ask routing to **probe frontiers**:
    `MessageCarrier.probeFrontiers(target: AccountId)` sends an immediate ping probe to the target's linked devices,
    reusing `PingProvider.pingPeer`; sends never open connections.
  - Targets: every account the local evaluator lists ACTIVE in that room — the control-room members holding READ there, derived from the control room, never from GLOBAL (all readers, not only admins), so a single offline admin blocks nothing. Peers not linked now are covered by the ping a link opening already sends.
  - The probe reply carries the responder's room frontiers, which feed the existing frontier sync.
  - Routing work: one method on `MessageCarrier`'s implementation, delegating to `PingProvider`.
- **Joiner parents:** the space offer accept flow (C1.14) calls `requestFrontierSync(controlRoomId, joinParents, offer.candidates)`
  right after `appendJoin`.

**Tests:** `DefaultSyncCoordinatorTest`: space-parent rows filed under the control room; candidate refresh from space
changes; the probe is requested once per newly readable, empty room.

**Verify:** `./gradlew :core:jvmTest --tests '*SyncCoordinator*'`

---

## C1.13 — Space offers (I12, I13)

- **Protocol:**
  - `MessagePayloadFamily.SPACE_OFFER(3)`, `SpaceOfferPayloadType.OFFER(1)`.
  - New `protocol/envelopes/SpaceOfferPayload.kt` (`sealed interface SpaceOfferPayload : MessagePayload`), with
    `Offer(spaceId, joinParents: List<MessageId>, candidates: List<AccountId>, nameHint: String?)`.
  - Bounds: parents and candidates ≤ `MAX_WIRE_ID_LIST`; the hint follows the name bounds.
  - `contentId` = a fresh uuid per offer.
  - Add it to `MessagePayload.decode`.
- **Routing:**
  - `MessageInboundHandler.handle` gains `is SpaceOfferPayload -> inbound.onSpaceOffer(content, header.origin)`.
  - A new `MessageInbound.onSpaceOffer`; the orchestrator side resolves the origin device to its account.
  - `MessageCarrier.sendSpaceOffer(target: AccountId, offer)` pushes to every device of the target through the same
    outbox path as `sendMessage` (relay backup included).
- **Orchestrator:** a new `orchestrator/space/SpaceOfferInbox.kt` stores offers from known, non-banned accounts in
  `space_offers` (upsert by (space, inviter)), drops them on join or dismissal, expires them after
  `OrchestratorConfig.spaceOfferLifetime` (default 2 days, a `FieldSource.NETWORK` setting), and exposes `offers: StateFlow<List<…>>`.

**Tests:**
- Codec round trip and bounds.
- The inbound handler dispatches.
- The inbox upserts, expires and ignores banned senders.
- `ArchitectureTest` passes: routing sees only `SpaceOfferPayload`, never orchestrator types.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceOffer*' --tests '*MessageInbound*' --tests '*ArchitectureTest'`

---

## C1.14 — `SpaceService` and gating in the existing services

- **`SpaceService`** (new; runtime package `orchestrator/runtime/space/`; public, with the types in
  `SpaceServiceTypes.kt`). Mutators return `SpaceEventOutcome` with typed refusals (`NotAdmin`, `NotOwner`,
  `NotMember`, `HistoryIncomplete`, `InvalidName`, …):
  - `spaces: StateFlow<List<SpaceSummary>>`; `space(spaceId): SpaceDetails?` (members, roles = default only in C1,
    rooms the local account can READ with their effective bits, metadata, archived, join policy).
  - `createSpace(name, invites)`, `declareRoom(spaceId, name, type, defaultBits)`, `setRoomAccess(...)`,
    `setRoomSetting(...)`, `setSpaceConfig(...)`, `setSpaceMetadata(...)`, `setRoomMetadata(...)`.
  - `invite(spaceId, target)`: publishes `MemberInvite`, then sends the offer. Parents = the control frontier including
    the invite node; candidates = the inviter plus ACTIVE admins; hint = the space name. For an open space it sends
    the offer alone.
  - `offers: StateFlow<List<SpaceOffer>>`; `acceptOffer(spaceId, inviter)` (`appendJoin` + push the join to the
    candidates via `sendMessage` + `requestFrontierSync`); `dismissOffer`.
  - `leave`, `kick`, `ban`, `unban`, `grantAdmin`, `revokeAdmin`, `archiveSpace` / `unarchiveSpace`.
  - Revocation methods carry
    `// TODO: [Finishing touches] warn about recent open sync rows in the named rooms (I9) — recent only; permanently missing messages leave rows forever.`
- **`RoomService.rooms`** keeps standalone rooms only (filter on `space_id IS NULL` and type). `RoomDetails` gains
  `accessBits: AccessBits?` (public wrapper or a set of a public `RoomAccess` enum, whichever the GUI boundary standard
  prefers; record the choice in the step report).
- **`MessagingService`:**
  - Send, react and pin in a space room refuse with `NotPermitted` without the bit (from `access_bits`).
  - `setTyping` is a no-op without WRITE.
  - Typing received from accounts without WRITE in a space room is dropped (I15).
- **`DefaultCallService`:**
  - Space `TEXT_CHANNEL` rooms refuse call initiation.
  - Voice rooms allow joining with READ.
  - Without WRITE (SPEAK) the local client stays muted.
  - `CallMediaRouter` drops incoming audio tracks from accounts without WRITE in that room (I15).
- `PublicApiSurfaceTest` / `GuiApiBoundaryTest` updated.

**Tests:** service tests per refusal; the offer accept flow with fakes; the call refusals; typing drop.

**Verify:** `./gradlew :core:jvmTest --tests '*SpaceService*' --tests '*MessagingService*' --tests '*CallService*' --tests '*PublicApiSurfaceTest'`

---

## C1.15 — Wiring

- **`NodeGraph`:** construct the space projector, the evaluator, `NamedTipsWriter`, `SpaceOfferInbox` and
  `SpaceService`, and pass flows as constructor inputs (no launch/collect in wiring):
  - `mediaChanges` = the merge of the global and space metadata changes;
  - the sync coordinator's space change inputs.
- **`OrchestratorRuntime`** gains `spaces: SpaceService`.
- **Boot order:** the global projector, then the space projectors, then the evaluator, then the room projector sweeps.
  Report boot progress like the room sweep.

**Verify:** `./gradlew :core:jvmTest` (full core suite) and `./gradlew :core:jvmTest -PintegrationTests=true --tests '*Integration*'`
if a space integration test is added (optional; WebRTC natives may be flaky).

---

## C1.16 — GUI (C1 scope)

GUI docs as in A8, plus `docs/gui/04-screens.md`.

- A space list in the sidebar, with its rooms (READ only) grouped under it; voice rooms show the call affordance and
  text rooms don't.
- Pending offers with accept/dismiss (the TTL is enforced by core).
- The composer, reaction and pin affordances follow the effective bits; an archived room/space shows read-only.
- Create a space; declare a room (name, type, default access).

**Verify:** `./gradlew :composeApp:jvmTest`, then owner checkpoint 4 with three nodes.

---

## C1.17 — Docs

- `docs/guide.md` §4: rows for `spaces`, `space_rooms`, `room_access`, `space_offers`, `message_space_parents`,
  `message_eras`, `room_members.access_bits` (writer: the evaluator for space rooms, the space projector for the
  control room), `messages.authorization` (adds the evaluator) and `metadata_entries`/`media_refs` (adds the space
  projector). §8: the not-done list.
- `docs/room events.md`: the kernel/membership extraction note and the dispatch away from space rooms.
- `docs/message-storage.md`: claims, eras, space parents.
- `docs/gui-api.md`: `SpaceService` and the room/messaging changes.
- `docs/file/`: the media scope rule for the control room.

---

# C2 — custom roles

## C2.1 — Protocol and schema

- `SpaceEventKind` 15–19:
  - `RoleCreated(roleId, metadata entries)`;
  - `RoleMetadataSet(roleId, entries)`;
  - `RoleAssign(account, roleId)`;
  - `RoleUnassign(account, roleId, named tips)`;
  - `RoleDeleted(roleId, named tips)`.
- `roleId` is random (`Uuid.random()` by the author), never reused.
- `5.sqm` + `Space.sq`: `space_roles(space_id, role_id, deleted)` and `role_assignments(space_id, role_id, account_id)`.
  Role metadata goes to `metadata_entries` with a new subject kind `ROLE`.
- Codec tests.

## C2.2 — Fold and evaluator (lead)

- `SpaceState` gains roles and assignments.
- Handlers follow spaces.md §C.6: structural admin; assign only to an ACTIVE account with an existing role;
  `MemberRemove`/`MemberBan` clear assignments; a deleted role is final.
- `effectiveBits` = default ∪ held roles.
- Narrowings for unassign and delete (holders that actually lost bits).
- Affected-set rule for role events: the holders (I18).
- Extend `SpaceFoldTest`, the paired fuzzer and the two-DAG fuzzer generators with roles.

## C2.3 — Service and GUI

- `SpaceService`: `createRole`, `setRoleMetadata`, `assignRole`, `unassignRole`, `deleteRole`; `SpaceDetails` lists
  roles and assignments.
- GUI: the role editor (name, colour, per-room bits matrix), assignment in member management.

**Verify:** `./gradlew :core:jvmTest :composeApp:jvmTest`

---

# C3 — the rest of the GUI

- Member management: kick, ban/unban, admin grant/revoke, invite with offer status.
- Join policy toggle; room and space archive/unarchive (owner-only for the space); the archived tab.
- The room tree from metadata (category, ordering keys); space and room avatars and backgrounds (hot media, I4).
- Hidden-roles list honoured in member display (a GUI politeness, §C.6).

**Verify:** `./gradlew :composeApp:jvmTest`, then owner checkpoint 5.
