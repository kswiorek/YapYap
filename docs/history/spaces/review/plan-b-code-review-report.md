# Code Review Report

**Date**: 2026-12-11 **Path**: uncommitted changes on branch `spaces` (`git diff HEAD` + untracked) — spaces Module B
(reactions and pins as DAG nodes)
**Scope**: all (quality, security, performance)
**Status**: ❌ Critical Issues

Judged against `.maister/docs/INDEX.md` standards, `docs/guide.md`, `docs/modules/spaces/spaces.md` Module B (B1–B4, I6, I21,
I22, I29, R12) and `docs/history/spaces/plan-B.md`.
These deliberate decisions were not flagged: public `MarkOp`; `payload_type` (DagPayloadType) as the kind column;
`room_id` in the `message_reactions` PK; `MessageRepository.insert` writing parent edges; `updateAuthorization`
recomputing groups; pins publishing through `RoomEventProjector.publishPin`.

## Summary

- **Critical**: 1 issue
- **Warnings**: 5 issues
- **Info**: 9 issues

## Critical Issues

### C1. Pinned panel crashes when two admins pin the same message (duplicate LazyColumn key)

- **Location**: `core/src/commonMain/sqldelight/org/yapyap/persistence/Message.sq:623` (`selectPinned`),
  `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/message/DefaultMessagingService.kt:654` (`pinned`),
  `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/SidePanel.kt:122`
- **Description**: `message_reactions` holds one PIN row per **author** (the PK includes `author_account_id`).
  `selectPinned` returns `mr.target_id` with no `DISTINCT`/`GROUP BY`. When admins A and B both pin message M, the query
  returns M twice. `pinned()` maps each id to an item without deduplicating, and `PinnedPanel` renders the list with
  `items(pinned, key = { it.messageId.value.toString() })`. A Compose lazy list throws `IllegalArgumentException` (
  "Key … was already used") when a key repeats, so the shell crashes when the pinned panel opens.
- **Risk**: The app crashes during normal use (two admins in a room). Every device that opens the panel is hit, because
  the pins sync to all of them.
- **Recommendation**: Return each target once, ordered by the earliest valid pin:
  ```sql
  SELECT mr.target_id FROM message_reactions mr JOIN messages m ON ...
  WHERE ...
  GROUP BY mr.target_id
  ORDER BY MIN(m.created_at_epoch_seconds), MIN(m.message_id);
  ```
  You could also use `.distinct()` in `pinned()`. Add a `MessageReactionsJvmTest` / `DefaultMessagingServiceTest` case
  for two admins pinning one target. No current test covers it.

## Warnings

### W1. An admin cannot unpin another admin's pin; a removed or demoted admin's pin can never be unpinned

- **Location**: `core/.../store/MessageRepository.kt:728` (`recomputeMarkGroup`, group keyed by author),
  `composeApp/.../shell/MessageRow.kt:170-171`, `composeApp/.../shell/MessageActions.kt` (`Unpin` shown whenever
  `pinned`)
- **Description**: The group for PIN is (room, target, PIN, '', **author**), and `MessageDisplayItem.Text.pinned` is
  "any author's winning ADD". Admin B sees "Unpin message" on A's pin. B's REMOVE goes into B's own (empty) group and
  has no effect. The optimistic `MarkController` state then settles back to pinned after the settle window. Also, if A
  is later demoted, A's own REMOVE is judged INVALID and drops out of the group, so A's ADD wins again. A pin made by a
  member before removal stays inside the removal era and keeps rendering. So such pins are permanent for everyone.
- **Note**: This follows I21's literal "(author, target, key)" wording. The pin consequence does not seem to have been
  considered (spaces.md treats a pin as a room act gated by admin authority, not a per-author mark).
- **Recommendation**: For PIN, key the group by (room, target) across authors, e.g. a fixed author placeholder or a
  separate code path. Pick the winner among maximal VALID/unjudged pins. Alternatively, have the GUI offer "Unpin" only
  when the local account's own pin is the one holding. Either way, settle it in the design (an owner decision) before C1
  builds on it.

### W2. Group recompute does a full-history recursive walk for every member pair (O (n² · H)), inside write transactions

- **Location**: `core/.../store/MessageRepository.kt:728-756` (`recomputeMarkGroup`), `:703` (`rebuildMarks`)
- **Description**: Each `isAncestorOrSelf(other, candidate)` seeds the CTE at `other` and walks **all** of its ancestors
  back to genesis. With n nodes in a group that is n (n-1) full-history walks per recompute. It runs on every insert of
  a REACTION/PIN, on every verification or ancestry update of one, and for every pin whose authorization changed. All of
  it runs inside the DB transaction on the shared `dbDispatcher`. `rebuildMarks` (run after the v3 reprojection at
  upgrade) does this for every group in one transaction. A heavily toggled reaction in a long room, or a sync burst of
  reactions, makes DB access stall for everyone (concurrency standard: nothing slow on a shared path).
- **Recommendation**: Compute the maximal set with one CTE per group. Seed it with the parents of every group member and
  walk ancestors once (UNION dedups). The maximal members are those not in that ancestor set. This is O (H) per
  recompute instead of O (n²·H). The plan's "groups are a handful of rows" assumption bounds n but not H.

### W3. Pinned panel goes stale for pins on messages not loaded in the chat window

- **Location**: `composeApp/.../state/PinnedController.kt:43` (`pinsChanged`), `composeApp/.../shell/ChatView.kt`
  (`pinnedIds` from `ui.items`)
- **Description**: The panel re-reads only when the set of pinned messages **among the loaded window items** changes. If
  someone pins or unpins an older message outside the loaded page, `AuthorizationChanged` updates no visible item,
  `pinnedIds` stays the same, and the open panel keeps the old list until it is reopened.
- **Recommendation**: Drive the refresh from a core signal per room, e.g. expose a "pins changed" flow, or have the
  window's `AuthorizationChanged` handling surface a tick. Or re-read on every window `displayItems` change while the
  panel is open. The core already does one cheap query.

### W4. Concurrent `refreshMarks` calls can apply stale marks last

- **Location**: `core/.../runtime/message/DefaultMessagingService.kt:1112-1131` (`RoomWindow.refreshMarks`)
- **Description**: `marksOf` is read **outside** `windowMutex`, then applied under it. Refreshes come from four
  concurrent sources: the pipeline collector, the verification collector, the `roomEvents.stateChanges` collector, and
  the caller of `react()`. An older read can be applied after a newer one, and the window shows stale chips or pinned
  flags until the next mark event.
- **Recommendation**: Read and apply under the window mutex. Or serialize refreshes per window, e.g. a conflated "marks
  dirty" signal processed by one coroutine, as the concurrency standard's actor pattern suggests.

### W5. `pinned()` does N+1 queries, each with a recursive CTE

- **Location**: `core/.../runtime/message/DefaultMessagingService.kt:654-664`
- **Description**: For each pinned target it runs `findById` (decodes the payload) and then `isRenderable` (the full era
  CTE), on top of `selectPinned`. That breaks the queries standard ("avoid N+1"). The plan asked for marks "one query
  per page, never per row".
- **Recommendation**: Join the target's `messages` row and its render predicate into `selectPinned`, returning the
  target rows directly. Or add a batched `renderable(roomId, ids)` read.

## Informational

### I1. `insert`'s dedup check is always true

- **Location**: `core/.../store/MessageRepository.kt:274`
- **Description**: After `INSERT OR IGNORE`, `selectMessageById(...) != null` is true for duplicates too. This predates
  the change, but the new KDoc says "returns false if a row with the same message_id already exists", and the branch now
  also re-runs the parent edges and the group recompute. It is harmless today (`INSERT OR IGNORE` edges, idempotent
  recompute), but the contract is false.
- **Suggestion**: Check existence before inserting, or use `changes()`.

### I2. `react()` throws on a blank key instead of returning a refusal value

- **Location**: `DefaultMessagingService.kt:595`
- **Description**: `MarkResult` says domain refusals are values. A blank key throws `IllegalArgumentException` through
  the public API. The GUI's `runGuarded` turns it into a generic "Couldn't save" toast. The GUI never sends one, so this
  is only a contract issue.

### I3. Public API uses `add: Boolean` where the `MarkOp` vocabulary exists

- **Location**: `MessagingService.react/pin`
- **Description**: The vocabularies standard says no booleans as vocabulary. The plan prescribes `add: Boolean`, and
  `MarkOp` is already public, so this may be deliberate. Noted for C1, when the signature is touched again.

### I4. Reaction keys are not checked against an allowlist

- **Location**: `protocol/envelopes/MarkTypes.kt:23` (`requireValidReactionKey`)
- **Description**: Any non-blank UTF-8 string of 64 bytes or less is accepted. That includes control characters and bidi
  overrides, which are rendered as chip text. The validation standard prefers allowlists. With B3 (no wire cap), a
  member can also add any number of distinct keys to one message. This is accepted by design; consider capping the chips
  rendered.

### I5. `Capabilities.reactions` / `Capabilities.pins` are now unread

- **Location**: `composeApp/.../capabilities/Capabilities.kt:24-25`
- **Description**: `PinnedPanel` no longer reads `LocalCapabilities.current.pins`, and nothing reads either flag
  (minimal-implementation / no-dead-code standards). Delete them or keep reading them.

### I6. Pinned panel KDoc contradicts the order

- **Location**: `composeApp/.../shell/SidePanel.kt:100`
- **Description**: The KDoc says "newest content as the core lists it", but `pinned()` lists the oldest pin first.

### I7. `MarkOp` KDoc says "a SQLDelight column stores it later"

- **Location**: `protocol/envelopes/MarkTypes.kt:4`
- **Description**: The column exists in this change, so "later" is stale.

### I8. Import order in `MessageRow.kt`

- **Location**: `composeApp/.../shell/MessageRow.kt:96-97`
- **Description**: `kotlinx.coroutines.flow.*` imports sit after the `yapyap.*` imports. This is lexicographically out
  of order and the formatter/lint would reorder it.

### I9. Positional parameters of `isAncestorOrSelf` are easy to misread

- **Location**: `MessageRepository.kt` (`queries.isAncestorOrSelf(other.message_id, candidate.message_id)`)
- **Description**: The generated parameters are `(removalNode, messageId)`. The call is correct: it asks whether the
  candidate is an ancestor of `other`. But it reads backwards next to the repository's
  `isAncestorOrSelf(messageId, of)`. A named-argument call or a one-line comment would prevent a future inversion. This
  is moot if W2 replaces the call.

## Verified as correct (no finding)

- Wire codecs: body v1 layout, unknown op fails decode, unknown body version gives `Opaque` (REACTION is not
  fold-relevant, so it is chainable; PIN is fold-relevant, so it is UNSUPPORTED), and extensions are kept verbatim.
- All eight KEEP-IN-SYNC render queries carry both new predicates (`selectRenderableCallNodes` only the authorization
  one).
- Fold: a pin is valid if the author is an effective admin at its position and not sealed;
  `revokesPrincipal(null, _) = false`; verdicts are written only on change, grouped per value; `AuthorizationChanged` is
  emitted.
- Upgrade path: reprojection to v3 plus `rebuildMarks`, and reverify plus the `updateVerificationState` recompute,
  converge in either order.
- `MarkController` claim/settle/revert handling is safe under concurrent flushes (atomic `update`, `claimed` reset per
  attempt).

## Metrics

- Max function length (new code): ~45 lines (`MarkController.flush`, `DefaultMessagingService.react`/`pin` region)
- Max nesting depth: 4 levels
- Potential vulnerabilities: 0 security-critical (forged pins and reactions are correctly hidden by signature
  verification, the fold verdict and the render predicate)
- N+1 query risks: 2 (W2 pairwise CTE walks, W5 `pinned()`)

## Prioritized Recommendations

1. Deduplicate `selectPinned` / `pinned()` (C1) and add a two-admins test.
2. Decide pin group semantics across authors (W1). This is an owner/design decision before C1.
3. Replace the pairwise `isAncestorOrSelf` loop with one ancestor CTE per group (W2), especially before `rebuildMarks`
   runs on large upgraded databases.
4. Refresh the pinned panel from a core signal instead of the loaded window items (W3).
5. Serialize or lock `RoomWindow.refreshMarks` reads (W4); batch `pinned()` reads (W5).
6. Tidy the info items (I1 contract, I5 dead flags, I6/I7 docs).
