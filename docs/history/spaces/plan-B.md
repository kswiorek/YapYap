# Plan B — reactions and pins

Design: [`spaces.md`](../../modules/spaces/spaces.md) Module B (B1–B4), plus decisions I6, I21, I22, I29, R12 and R17.
Prerequisite: F (forward compatibility). B1 applies its rule to the new types: an unknown `REACTION` body version is a
fold-irrelevant `Opaque` (chainable, not rendered), an unknown `PIN` body version is `UNSUPPORTED`; and the `Reaction` /
`Pin` bodies end in a `WireExtensions` block.
Conventions: [`plan.md`](plan.md).

**End state:**

- Reactions and pins are DAG nodes in every room.
- One winner is kept per (author, target, key), and every device converges on the same one.
- Message windows show reaction chips and a pinned flag, and a pinned list exists.
- A pin counts only when the room fold validates it as an admin act. The validity sits in a new
  `messages.authorization` column (pins only, R12); C1 changes the check to the `PIN` bit at position.

B is independent of A, and can land before A, after A, or in parallel.

---

## B1 — Protocol: `Reaction` and `Pin` nodes

**`protocol/ProtocolTypes.kt`:** add `DagPayloadType.REACTION(5)` and `DagPayloadType.PIN(6)`.

**`protocol/envelopes/DagPayload.kt`.** Two new data classes, shaped like `Call`: header fields, the received-bytes
handling, and the `encode` / `signedBytes` / `withSignature` trio.

- `Reaction(header…, val target: MessageId, val key: String, val op: MarkOp)`.
    - Body v1: target (16 bytes), key (u16 string), op (u8).
    - `key` is 1 to `MAX_REACTION_KEY_BYTES = 64` UTF-8 bytes, not blank. Enforce it at decode and in `init`: it is a
      framing bound, like the thread name.
- `Pin(header…, val target: MessageId, val op: MarkOp)`.
    - Body v1: target, op.
- `internal enum class MarkOp(val wireValue: Byte) { ADD(1), REMOVE(2) }`. An unknown value fails decode.
- An unknown body version fails decode, as for `Call` (these are not `Text`, so no `Opaque`).
- Add both types to `DagPayload.decode`'s `when`.
- `target` is a display hint. It is never validated against the room and never creates a hold.

**`orchestrator/dag/DagTypes.kt` and `DefaultDagEngine.append`:**

- Add `MessageDraft.Reaction(target, key, op)` and `MessageDraft.Pin(target, op)`.
- Add the two `when` branches building the payloads.
- `structuralCheck` already treats non-`RoomEvent` nodes like `Text` (empty `prevIds` → REJECTED). Check this and change
  nothing.

**`orchestrator/store/MessageProjection.kt`:**

- `of(payload)` handles both types: no body text, no FTS row, no attachments.
- Bump `CURRENT_PROJECTION_VERSION` to 3, so the reprojector runs B2's rebuild.

**Tests:**

- a new `ReactionPinCodecTest` covering round trips and canonical bytes for both;
- `DecodeBoundsTest` cases for a 65-byte key and an unknown op;
- `MessageProjectionTest` for the new types.

**Verify:**

```bash
./gradlew :core:jvmTest --tests '*ReactionPinCodecTest' --tests '*DecodeBoundsTest' --tests '*MessageProjection*' --tests '*DagPayload*'
```

---

## B2 — `message_reactions` projection with group recompute (lead review)

This step implements I21. **Schema:** in `Message.sq`, plus migration `3.sqm`.

```sql
CREATE TABLE message_reactions (
    room_id TEXT AS RoomId NOT NULL,
    target_id TEXT AS MessageId NOT NULL,
    kind TEXT AS MarkKind NOT NULL,              -- REACTION | PIN
    mark_key TEXT NOT NULL,                      -- the reaction key; '' for PIN
    author_account_id TEXT AS AccountId NOT NULL,
    winner_node_id TEXT AS MessageId NOT NULL,
    op TEXT AS MarkOp NOT NULL,                  -- winner's op
    PRIMARY KEY (target_id, kind, mark_key, author_account_id)
);
CREATE INDEX message_reactions_room_idx ON message_reactions(room_id, kind);
```

`MarkKind` and the storage-side `MarkOp` adapter go with the other column adapters. Keep the wire enum `internal` in
protocol; the storage column reuses it.

**Group recompute** lives in `DefaultMessageRepository`, as a private function in the repository's transaction scope.

- The group is the rows of `messages` with:
    - the same room, author, payload type (REACTION or PIN), target and key;
    - verification ≠ REJECTED;
    - authorization ≠ 'INVALID'.

  `target` and `key` are not SQL columns today. **Mirror them as projected columns** `mark_target TEXT` and
  `mark_key TEXT` on `messages`, written by `MessageProjection`. This follows the existing `reply_to` / `thread_root`
  pattern, and makes the group query plain SQL with an index on `(room_id, mark_target)`.
- The winner is chosen among the *maximal* nodes: nodes that are not a strict ancestor of another group node. Check with
  `isAncestorOrSelf` per pair; groups are a handful of rows. The highest `MessageId` wins.
- Upsert the winner row, or delete the row when the group is empty.
- Recompute triggers. Each is a call inside the existing repository write paths, never a new collector:
    1. insert of a REACTION or PIN row;
    2. `updateAncestryComplete` flipping to true on such a row (the engine's gap closure cascades through it);
    3. `updateVerificationState` on such a row;
  4. a new `recomputeMarksOf(messageIds)`, called by the room fold's commit when it writes `authorization` (B3).
- **Reprojector:** after reprojecting rows below version 3, rebuild `message_reactions` from scratch. Delete everything,
  then recompute every group, in one transaction. This is the convergence backstop.

**Reads (B4 uses them):**

- `selectMarksForTargets(roomId, targetIds)`: rows with `op = 'ADD'` joined to the winner `messages` row. The join
  applies the render predicate (B3) to the winner, plus, for `kind = PIN`, `authorization = 'VALID'`.
- `selectPinned(roomId)`: the same, for kind PIN, ordered by the winner's `created_at`.

**Tests (jvmTest, repository):**

- add/remove/add in sequence converges;
- concurrent ADD and REMOVE are decided by id;
- a late older node never overrides a newer one;
- an orphan judged concurrent is fixed when its ancestry completes;
- a REJECTED node drops out;
- the reprojector rebuild equals the incremental state.
- A small fuzz test: random insertion orders of one DAG all give the same table.

**Verify:** `./gradlew :core:jvmTest --tests '*MessageReactions*' --tests '*MessageReprojector*'`

---

## B3 — `messages.authorization`, render predicate, standalone pin validation (lead review)

### Schema

- `messages.authorization TEXT AS MessageAuthorization` (nullable), in `Message.sq` and `3.sqm`.
- `public enum class MessageAuthorization { VALID, INVALID }` (R12: no `UNRESOLVED`), in `orchestrator/dag/DagTypes.kt`
  next to
  `DecodeState`.
- A NULL value means "not applicable / not judged".

### Render predicate

In all eight `KEEP IN SYNC` queries in `Message.sq`:

- `selectRenderablePageDesc`
- `selectRenderablePageAsc`
- `selectRenderableCallNodes`
- `selectRenderableThreadPageDesc`
- `selectRenderableThreadPageAsc`
- `selectThreadSummaries`
- `searchRenderable`
- `selectIsRenderable`

add:

```sql
AND (m.authorization IS NULL OR m.authorization = 'VALID')
AND m.payload_type NOT IN ('REACTION', 'PIN')
```

- `selectRenderableCallNodes` takes only the first line.
- `selectIsRenderable` decides whether a message is visible for reply / jump-to. A pin or reaction row is never a
  visible message, so it takes both lines.
- Update the KEEP-IN-SYNC comment block to name the new conditions. C1 replaces the membership part with the per-bit
  closure predicate (R4).

### Room fold: pin validation

Files: `fold/room/RoomFold.kt` and `RoomEventProjector.kt`.

- `RoomFoldNode` gains `val pin: Boolean`. The adapter sets it for `DagPayload.Pin` rows.
- In `replayRoomFold`, a pin node is valid iff the author is effective admin at position and not sealed.
    - The checks currently take a `RoomEventPayload` for the mutual-revocation test. Generalize that parameter to
      `RoomEventPayload?`, where null means "an act that revokes nobody". `revokesPrincipal(null, _)` is false, so a pin
      is never mutually revoked.
    - Use the same order gate and seal semantics as `AddAdmin`.
- `RoomReplayResult` gains `validPins: Set<MessageId>`.
- **Commit.** For every PIN row in the fold set:
    - write `authorization = VALID` if it is in `validPins`, else `INVALID`;
    - use a set-based update (`updateAuthorization(ids, value)`) and write only the rows whose value changed;
    - then call `messageRepository.recomputeMarksOf(changedIds)`.

  Pins outside the fold set (orphans, PENDING) stay NULL. They are hidden because the pin read requires VALID.
- **Authorization-change signal (I29).** The projector publishes `RoomStateChange.AuthorizationChanged(roomId)` when any
  value changed, which drives B4's window refresh.
    - Add the variant to the sealed interface.
    - Update every exhaustive `when` over it, GUI included.

### Tests

- `RoomFoldTest`:
    - an admin pin is valid;
    - a member pin is invalid;
    - a pin by an admin demoted concurrently is invalid unless it is in the demotion's ancestry;
    - a pin after a re-grant is valid.
- Extend `RoomFoldDynamicsFuzzTest`'s generator with pins. Its oracle must agree on `validPins`.
- Projector test: the authorization values are written and the change is emitted.
- Persistence (jvmTest): the render queries hide INVALID rows and pin/reaction rows.

**Verify:**

```bash
./gradlew :core:jvmTest --tests '*RoomFold*' --tests '*RoomEventProjector*' --tests '*RoomFoldQueries*' --tests '*Message*Query*'
```

---

## B4 — Runtime API: react, pin, read marks

### `MessagingService`

```kotlin
public suspend fun react(roomId: RoomId, target: MessageId, key: String, add: Boolean): MarkResult
public suspend fun pin(roomId: RoomId, target: MessageId, add: Boolean): MarkResult
public suspend fun pinned(roomId: RoomId): List<MessageDisplayItem>
```

- `public sealed interface MarkResult { data object Done; data class Refused(val refusal: SendRefusal) }`.
- `SendRefusal` gains `NotPermitted`, which is the honest-client refusal. In B that means a non-admin pin; C1 changes it
  to the access bits.
- Other refusals reuse the existing ones: `NotMember`, `HistoryIncomplete`, and `TooLarge` for a key over 64 bytes.
- The fan-out reuses the existing text-send path (`OutgoingSends` / `DefaultMessagingService` fan-out to ACTIVE
  members), with no new broadcast code. Find the shared piece the Text send uses and call it.

### Display items

- `MessageDisplayItem.Text` gains:
    - `reactions: List<ReactionSummary> = emptyList()`;
    - `pinned: Boolean = false`.
- `public data class ReactionSummary(val key: String, val accounts: List<AccountId>, val includesMe: Boolean)`.
- Fill them in batch per page with `selectMarksForTargets`, one query per page, never per row.
- `toDisplayItem` keeps mapping REACTION and PIN rows to null. They never appear as items, and the render queries
  already exclude them.

### Window refresh

When a REACTION or PIN node is ingested, or `RoomStateChange.AuthorizationChanged` fires for the room, every open window
holding the target re-reads that item and replaces it in `displayItems`. Use the window's existing per-room subscription
(find where `onNewItem` is driven), not a new collector per item.

### Public API

Add `MarkResult`, `ReactionSummary` and the new `SendRefusal` value to `PublicApiSurfaceTest`.

**Tests:** `DefaultMessagingServiceTest`:

- react appends and fans out;
- a pin by a non-admin is refused with `NotPermitted`;
- the page carries summaries;
- the window updates on a reaction ingest;
- `pinned` lists only valid pins.

**Verify:** `./gradlew :core:jvmTest --tests '*MessagingService*' --tests '*PublicApiSurfaceTest'`

---

## B5 — GUI: chips, picker, pin list, debounce

Read the GUI docs listed in A8 and `.maister` frontend/state.md.

- **Reaction chips** under a message. Tapping a chip toggles your own reaction. There is an emoji picker for new keys.
- **Pin and unpin** in the message menu, shown only when allowed. In B that means admin; C1 changes it to the `PIN`
  bit. A pinned-messages panel per room reads `pinned(roomId)`.
- **Debounce (I6, B3).** It lives in the room screen's controller.
    - A pending map per (target, kind, key) is compared against the published state, with a window of about 3 s. Make it
      a controller constant, or a GUI pref if the prefs pattern fits.
    - On flush, publish only the **net change**. An add that is un-clicked inside the window publishes nothing.
    - Flush on window expiry, room navigation and app exit.
    - Optimistic chip state is shown while the change is pending.
- Strings are single-line resources.

**Verify:** `./gradlew :composeApp:jvmTest`, plus a manual check (owner checkpoint 2).

---

## B6 — Docs and close-out

- `docs/modules/message-storage.md`:
    - the new node types;
    - the projected `mark_*` columns;
    - `message_reactions`;
    - `authorization`.
- `docs/modules/room events.md`: pin validation in the room fold, and the `validPins` output.
- `docs/guide.md` §4: rows for `message_reactions` (writer: the message repository) and `messages.authorization`
  (writer: the room fold, pins only).
- `docs/modules/gui-api.md`.
- Full suite: `./gradlew :core:jvmTest :composeApp:jvmTest`.
