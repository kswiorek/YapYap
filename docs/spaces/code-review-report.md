# Code Review Report

**Date**: 2026-12-12 **Path**: /run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap — uncommitted changes on branch `spaces`
(spaces Module C1)
**Scope**: all (quality, security, performance, best practices)
**Status**: ⚠️ Issues Found

Reviewed against docs/spaces/plan-C.md, docs/spaces/spaces.md §C, docs/guide.md and `.maister/docs/standards`.
Files read in depth: `RoomFold.kt`, `RoomFoldTypes.kt`, `RoomEventProjector.kt`, `DefaultDagEngine.kt` (diff),
`DefaultSyncCoordinator.kt` / `RoomVisibility.kt` (diff), `orchestrator/space/*`,
`runtime/space/DefaultSpaceService.kt`,
`SpaceRepository.kt`, `RoomRepository.kt` (diff), `4.sqm`, `Space.sq`, `Room.sq` / `Message.sq` (diff),
`AccessBits.kt`, `SpaceOfferPayload.kt`, `RoomEventPayload.kt` (RoomCreated + shared codec helpers), routing
offer path (`MessageInboundHandler`, `MessageService`, `OutboundMessenger`, `MessageCarrier`),
`DefaultMessagingService` /
`DefaultCallService` / `DefaultRoomService` (diff), `NodeGraph.kt` / `OrchestratorRuntime.kt` (diff), GUI
`SpacesController`, `RoomAccess`, `MainShell` access wiring, `MessageNotifier` / `TaskbarBadgeController` (diff),
governance test diffs. The pre-existing `MessageMarks.kt` staged-add/worktree-delete is out of scope.

Fold determinism looks sound: the walk is a pure function of (order, nodes, ancestors, genesis, defaultRoleId,
carried); every map is insertion-ordered by canonical order; the oscillation tie-break is total. No critical
defects were found. The main risks are in the offer/join plumbing, the reconciler's stale-view rule, and the cost of the
new render CTE.

## Summary

- **Critical**: 0 issues
- **Warnings**: 9 issues
- **Info**: 16 issues

## Critical Issues

None.

## Warnings

### W1. Space offers are ACKed before they are stored, and dropped when nobody is subscribed

- **Location**: `core/src/commonMain/kotlin/org/yapyap/routing/message/MessageInboundHandler.kt:67-70`,
  `core/src/commonMain/kotlin/org/yapyap/routing/message/MessageService.kt` (`spaceOfferFlow`, `onSpaceOffer`),
  `core/src/commonMain/kotlin/org/yapyap/wiring/NodeGraph.kt:505` vs `:524`,
  `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceOfferInbox.kt:48-53`
- **Description**: `onSpaceOffer` emits into a `MutableSharedFlow(extraBufferCapacity = 64)` with no replay and returns
  `InboundHandleResult.Success()`, so the packet is ACKed at once. The only subscriber is `DefaultSpaceOfferInbox`,
  which
  starts in `runtime?.start(scope)`, after `router.start()`. An offer that arrives in that window has no subscriber, so
  the emit drops it and the sender's outbox still gets its ACK. Relays deliver stored packets as soon as the router
  comes
  up, which is also when an invitee who was offline receives its offers. On nodes without a runtime (`runtime == null`)
  every offer is ACKed and dropped. A failure inside `receive` is also swallowed by `guarded` after the ACK.
- **Why it matters**: This breaks protocol/delivery.md ("ACK means processed"). An invitation can disappear silently
  even though the sender sees it as delivered.
- **Recommendation**: Make the dispatch synchronous: route the offer through a port the orchestrator implements (as
  `onSyncRequested` does), store it before returning, and return the disposition (DEFER if the inbox is not started).
  A replaying buffer would also work but is weaker.

### W2. A cited `cause` that no device holds blocks the reconciler on that key forever

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:144-166`
- **Description**: `isStale` skips a correction whenever the target row's (or the settings') `cause` is not in the local
  store, and files a sync row each time. `cause` is an unauthenticated extension field: any room admin can cite a random
  `MessageId`. A rogue admin, before being demoted, can write `MemberAdd(x, cause = <random id>)` (or `SetAccess` /
  `SettingSet`) in a room. Every honest reconciler then skips the matching narrowing (Remove/Ban/default-bits narrowing)
  until something else rewrites that row's or setting's cause. The row keeps the forged cause after the admin is
  demoted,
  because a seal voids only backdated events. A pending sync row for an id that does not exist is filed on every pass.
  spaces.md §C.5 says "a cause can only delay a correction, never authorize one". Here the delay is unbounded, so the
  automatic backstop can be defeated.
- **Recommendation**: Bound the wait. Treat a cause as stale only for a limited time or number of sync attempts. Or
  accept a cause only when it names a node of *this space's* control room that the device knows about, for example by
  checking that a sync row for it exists and was answered. Or skip only widenings and never narrowings. Also check that
  the cause is in the control room (`roomId == spaceId.roomId`): today `findById` accepts a message from any room.

### W3. An offer can be dismissed before any room join is written (partial catalog)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:253-264`
- **Description**: In `joinFromOffers`, a room that is not in `control.catalog.links` is skipped with `continue` and
  leaves `complete == true`. If the control room has committed but the local catalog does not yet hold the links (part
  of the ancestry is still PENDING or quarantined, or the catalog row is torn — see I4), every offered room is skipped
  and
  the offer is deleted (`offerInbox.dismiss`). That loses the only copy of the rooms' parents. The joiner does not hold
  those rooms, so `joinHeldRoom` cannot help (`linkedRooms` needs the room's `rooms` row and owner). From then on the
  joiner depends on an admin's `MemberAdd`.
- **Recommendation**: Count an offered room that is not (yet) linked as incomplete. Dismiss the offer only after every
  offered room is joined, banned, or known to be unlinked once the control DAG has folded past the offer's
  `controlParents`. Leave the rest to the offer's TTL.

### W4. The render CTE now walks the full ancestry once per (account, bit), many times per page

- **Location**: `core/src/commonMain/sqldelight/org/yapyap/persistence/Message.sq:145-157` and the same
  `bounds`/`closure` CTE in the other eight KEEP-IN-SYNC queries, including `selectMarksForTargets` and `selectPinned`
- **Description**: `closure(account, bit, node)` is keyed by (account, bit), so ancestor sets that share a boundary
  node are walked again for each key. The fold produces many such duplicates.
    - Every removal or ban sets the READ boundary and also records WRITE/REACT (and PIN for admins) boundaries at the
      same node (`RoomFold.refresh`, lines 544-557). That is 3–4 walks per removed member, where there used to be 1.
    - An archive, or a `defaultBits` narrowing, records a boundary for every member at one node. That is M×3 walks of
      the
      whole history (for example 40 members × 3 bits × 10k nodes ≈ 1.2M CTE rows) for each page, search, thread summary
      and marks read. `AccessChanged` now also triggers `refreshMarks` on every open window, which runs this CTE.
- **Recommendation**: Walk each distinct boundary node once and join the keys afterwards:
  `roots(node) AS (SELECT DISTINCT node FROM bounds)`, `anc(root, node)` recursive over `message_parents`, then match
  `EXISTS (SELECT 1 FROM bounds b JOIN anc ON anc.root = b.node WHERE b.account = m.sender_account_id AND b.bit = … AND anc.node = m.message_id)`.
  Alternatively, skip writing non-READ boundaries when they equal the row's `removal_node_id`, and let the predicate
  fall back to the READ boundary for non-ACTIVE authors. Add a perf test like `RenderPredicatePerBitJvmTest` with an
  archived 40-member room.

### W5. `sendMessage` lets INVITED (and row-less) accounts send

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/message/DefaultMessagingService.kt:340-358`
- **Description**: The send gate refuses only REMOVED/BANNED, and checks WRITE only for ACTIVE rows. An INVITED account,
  which has a row but is not yet a member, goes through both checks: the text is appended to the DAG and fanned out,
  then hidden by the render predicate. `react`/`pin` (`markRefusal`) correctly require ACTIVE + bit, so the two gates
  disagree. plan-C C1.12 says "send … refuse with `NotPermitted` without the bit".
- **Recommendation**: Allow sending only when the row is ACTIVE and holds WRITE, or there is no row at all (if the
  pre-fold provisional room case is intentional). Refuse INVITED with `NotMember`.

### W6. The genesis `spaceId` claim, not the link rule, decides leave/list/call behaviour

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/room/DefaultRoomService.kt:88-90, 179-180`;
  `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/call/DefaultCallService.kt:847-848`
- **Description**: `spaceId` is an unchecked claim in any `RoomCreated`. Any account can create an ordinary room with
  members X, Y and `spaceId = <some space>` (or a random UUID). That room is:
    1. filtered out of `RoomService.rooms` (`spaceId == null` filter);
    2. not shown by `SpaceService` (the link rule fails);
    3. **not leavable** (`leaveRoom` → `RoomEventRefusal.SpaceRoom`);
    4. a call-less room if it is a text channel.

  Its traffic still reaches the members, and `MessageNotifier` still fires for it, with an empty room title. R9 ("no
  single-room leave") is meant for *linked* rooms.
- **Recommendation**: Apply the link rule (`SpaceDesiredState.linkedRooms`, or a stored "linked" projection) in
  `refreshRooms`, `leaveRoom` and `holdsCalls`. Treat a broken-link room as standalone: list it and allow leaving it.

### W7. Offer inbox has no per-sender bound

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceOfferInbox.kt:72-100`,
  `Space.sq` `upsertOffer`
- **Description**: Upsert is keyed by (space, inviter). Any ACTIVE network account can mint unlimited random `spaceId`s,
  each with up to 256 room-parent lists of up to 256 ids. Each one becomes a stored row and a GUI entry for 48 h.
  `offers()` decodes every row on each refresh, and the reconciler reads it on every pass.
- **Recommendation**: Cap the stored offers per inviter (for example the newest N) and in total. Optionally drop an
  offer for a space whose control room is already committed with the local account ACTIVE.

### W8. `RoomCreated.bans` has no writer-side bound, but decoding rejects more than 256 bans

- **Location**: `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/RoomEventPayload.kt:67-74` (init),
  `:96-101` (encode), `:133-137` (decode);
  `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/space/DefaultSpaceService.kt:220`
- **Description**: `createLinkedRoom` passes every BANNED control member as genesis bans. The encoder writes any count,
  but `decode` enforces `readCount(MAX_WIRE_ID_LIST = 256)`. A space with more than 256 bans would publish a genesis
  that
  every receiver fails to decode, so the room breaks permanently. The id is self-certifying, so it cannot be
  republished.
- **Recommendation**: Add `require(bans.size <= MAX_WIRE_ID_LIST)` in `init` (fail fast, per validation.md). In
  `createLinkedRoom`, put the first 256 bans in the genesis and write the rest as `MemberBan`, mirroring the members.

### W9. The grace timer spawns one untracked coroutine per waiting correction on every pass

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:173-183`
- **Description**: `graceElapsed` calls `scope?.launch { delay(remaining); enqueue(spaceId) }` for each waiting key on
  each pass. Passes run on every room/control commit, so a burst creates K×passes timers. They are not stored in `jobs`,
  so `stop()` leaves them running. They then `enqueue` into a channel whose consumer is cancelled, and a restarted
  reconciler can receive stale wakeups.
- **Recommendation**: Keep one wakeup `Job` per space at the earliest deadline, re-armed when needed. Track it in
  `jobs` (or launch it in a child scope) so `stop()` cancels it.

## Informational

### I1. Reconciler and SpaceService write the same corrections concurrently

`DefaultSpaceService` mutators (for example `kick`, `ban` and `alignRoomSettings`, `DefaultSpaceService.kt:285-301,
441-468`) write the room events after the control event. The control commit's `SpaceChanged` starts a reconcile pass
right away (`actingHere` is true because the head is local, so there is no grace). That pass computes the same
corrections and writes them in parallel, with no lock shared with the service, so duplicate room nodes are written.
spaces.md §C.5 accepts duplicates as harmless, and the fold does treat them as no-ops, but they grow the DAG and trigger
more commits. Suggestion: give the service and the reconciler a per-space mutex (the reconciler already serializes
passes), or have the service enqueue the space instead of writing room events itself.

### I2. A handover Leave is ordered before the Add of its successor

`SpaceDesiredState.corrections` (`SpaceDesiredState.kt:94`) puts narrowings first. For a former space owner who still
owns a room and administers it, `Leave(successor = spaceOwner)` is executed before `Add(spaceOwner)` when the successor
is not ACTIVE in the room. `onHandover` then ignores the leave (`RoomFold.kt:284`), so an extra node is written and a
second pass is needed. Suggestion: make `Leave(successor)` depend on the successor being ACTIVE (plan it only then), or
order it after the successor's Add.

### I3. The `CASE payload_type` mapping returns NULL for unlisted types and hides them silently

`Message.sq:169` and the matching lines. `ROOM_EVENT` (and any future type) gives `1 << NULL` → NULL, so the row never
passes the predicate. This fails closed and `ROOM_EVENT` maps to no display item anyway, but the behaviour is implicit.
Add an explicit `ELSE` (or a comment) so a new renderable type is not hidden by accident. Also note that `PIN → 0`
(READ)
differs from plan C1.7, which says pins keep B's `authorization` rule. The implementation is consistent with the comment
at the top of the query.

### I4. Projector commit is not one transaction

`RoomEventProjector.kt:642-672`: `commitFold` (rooms + members + boundaries) and then, separately, `replaceCatalog`,
per-subject `metadataRepository.replace` and `commitPinVerdicts`. plan-C C1.6 says these belong in the existing
transaction. A crash in between heals on the next boot sweep, but readers in the meantime (the reconciler,
`SpaceService.refreshSpaces`) can see new members with an old catalog. Consider one `database.transaction` spanning the
repositories, or a `commit` port that takes the whole output.

### I5. Comment on reconciler start order is inaccurate

`OrchestratorRuntime.kt` ("Started after the room projector's boot sweep"). `roomEventProjector.start` launches the
sweep asynchronously, so the reconciler's boot pass can run against pre-sweep rows. Right after the 4.sqm migration,
those rows are an empty catalog and approximate `access_bits`. This is benign (it is a no-op, and the boot
`RoomCommitted` emissions enqueue a pass again), but the comment should say so, or the boot pass should wait for the
sweep.

### I6. Removals and bans that change nothing still record narrowings

`RoomFold.kt:260` and `:348`: `recordNarrowing` runs before the status check. A `MemberRemove` of a never-member, or a
self-`MemberRemove` by a BANNED or REMOVED account, still voids concurrent invites, adds or unbans of that account.
plan C1.4 speaks of *applied* narrowings. Only the actor's own membership is affected, so the security impact is nil,
but the semantics should be stated in docs/room events.md or the narrowing recorded only when it applies.

### I7. Genesis `owner` is a claim without the owner's consent

`RoomFold.kt:200-204`. Any author can make any initial member the irrevocable OWNER of a standalone room, and the author
becomes its ADMIN. This is by design for space rooms (R7), but for standalone rooms it lets someone impose ownership
(and the handover duty) on a victim. Consider honoring a foreign owner only when `spaceId` is set, or documenting the
residual.

### I8. Stale-view sync candidates differ from the design

`DefaultSpaceReconciler.kt:160-164` asks the room's ACTIVE admins. spaces.md §C.5 says "the room event's author as
candidate". This is harmless, but it should be aligned or the doc updated (documentation.md same-change rule).

### I9. `hasOutstandingJoin` loads and decodes the whole room

`DefaultSpaceReconciler.kt:282-291` uses `findAllInRoom(roomId)`, which loads every stored message (text bodies
included) and decodes every `RoomEvent`. It runs once per offered or linked room per pass, plus once for the control
room. Use a targeted query (sender = local, `payload_type = 'ROOM_EVENT'`, newest first) or keep the outstanding-join
ids in memory.

### I10. `SpaceService.refreshSpaces` runs N+1 reads on every state change and can race itself

`DefaultSpaceService.kt:98-101`: for every chat room it calls `views.control` (a `roomOf` read), then
`linkedRooms`, then per-room member and metadata reads. It runs on every projector `stateChanges` emission and after
every mutator, unconflated. Concurrent calls (from the collector and a mutator) can overwrite `spacesFlow.value`, so an
older snapshot can land last. Suggestion: one `refreshSpaces` actor with a CONFLATED trigger channel
(backend/concurrency.md), and `roomRepository` reads of SPACE_CONTROL rooms only.

### I11. GUI rebuilds all space rooms on every incoming message

`composeApp/.../state/SpacesController.kt:80-92`: `previewTick` changes on each `incomingMessageEvents`, and
`buildItems` then calls `runtime.rooms.room()` and `readPreview` for every space room, sequentially in `collect`. Use
`collectLatest`/`mapLatest`, or refresh only the room the event names.

### I12. Control rooms accept TEXT

`DefaultMessagingService.sendMessage` has no SPACE_CONTROL refusal, and a control room's default bits are the
standalone `WRITE | REACT`. spaces.md §C.3 says the control room carries no content. Refuse sends to SPACE_CONTROL
rooms, or create control rooms with `defaultBits = ""`.

### I13. Offers reuse `OutboxTag.Message`

`OutboundMessenger.kt:44` tags an offer as `OutboxTag.Message(MessageId(offer.contentId))`. Its ACK then appears in
`MessageCarrier.deliveries`, where `DeliveryTracker.onPushAck` finds no message and drops it. It works, but it mixes the
two vocabularies (protocol/delivery.md: outcomes reported once by tag). A dedicated `OutboxTag.SpaceOffer`, or no tag,
would be clearer.

### I14. Inconsistent decode bound for stored room parents

`SpaceRepository.kt` `decodeRoomParents` uses `MAX_PING_ROOMS` (1024), while the wire bound is `MAX_WIRE_ID_LIST`
(256). This is harmless today (the bigger bound is the store's), but the store should use the wire constant, the source
it mirrors.

### I15. Migration side notes

`4.sqm`: `UPDATE room_members SET access_bits = 7/15 WHERE status = 'ACTIVE'` also touches GLOBAL rows. GLOBAL rows
later written by `upsertMember` keep the default 0, so the column ends up mixed for GLOBAL (it is unused there). Until
the boot sweep runs, `room_access_boundaries` is empty, so removed authors' TEXT (which needs a WRITE boundary) is
briefly hidden. Both are transient or cosmetic. It would help to note the latter in the migration comment.

### I16. Standards nits

- `coding-style.md` (no extensions on types we control): `Harness.bootedRoom` in `DefaultRoomEventProjectorTest.kt`,
  and `YapYapDatabase.seedAccess / seedBoundary / clearBoundaries / seedRemovalBoundaries` in
  `JvmSqlitePersistenceFixtures.kt:175-200`. These follow an existing fixture pattern, but they are new extensions on
  project types.
- `RoomCreated.init` enforces a semantic rule (`owner in initialMemberIds`) inside decode, whereas plan C1.1 says
  "decode
  enforces framing only; semantic checks are the fold's". A violating genesis fails decode instead of folding. This only
  hurts its own author, but it departs from the plan.
- `SpaceOfferPayloadType` was added to the public surface whitelist (`PublicApiSurfaceTest`), but no public API uses it.
  Make it `internal` unless the GUI needs it.

## Metrics

- Max function length (new code): `DefaultSpaceService.createLinkedRoom` ≈ 43 lines; `RoomEventProjector.commit` ≈ 60
  lines (over the 50-line guide); `RoomFoldWalk.run` ≈ 42 lines
- Max nesting depth: 4 (`SpaceDesiredState.adminCorrections`)
- Potential vulnerabilities: 4 (W1 offer loss, W2 forged cause, W6 spaceId claim, W7 inbox flooding)
- N+1 query risks: 3 (I9, I10, `chatRoomsControlFirst` with its `roomOf` per room)
- Heavy SQL: 1 (W4, the render CTE fan-out)

## Prioritized Recommendations

1. Make offer intake synchronous and ACK only after storing (W1).
2. Bound or validate the reconciler's stale-view `cause` wait, and never let it block narrowings (W2).
3. Stop dismissing offers for rooms missing from a partial catalog (W3).
4. Restructure the render CTE to walk each distinct boundary node once, and add a perf regression test (W4).
5. Tighten the send gate to ACTIVE + WRITE (W5), and base leave/list/call gating on the link rule, not the claim (W6).
6. Bound genesis bans on write (W8) and cap the offer inbox per sender (W7).
7. Coalesce the grace timers per space and cancel them on stop (W9).
8. Clear up the informational items, starting with I4 (commit atomicity), I1 (service/reconciler lock) and I9/I10
   (reads).

## Structured Result

```yaml
status: "issues_found"
report_path: "/run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap/docs/spaces/code-review-report.md"
summary:
  critical: 0
  warning: 9
  info: 16
  files_analyzed: 42
issues:
  - { source: code_review, severity: warning, category: security, location: "routing/message/MessageInboundHandler.kt:67; wiring/NodeGraph.kt:505,524", description: "Space offers ACKed before storage; dropped with no subscriber", fixable: false, suggestion: "Synchronous orchestrator port; ACK after upsert" }
  - { source: code_review, severity: warning, category: security, location: "orchestrator/space/DefaultSpaceReconciler.kt:144-166", description: "Forged/unheld cause blocks reconciliation of a key indefinitely", fixable: false, suggestion: "Bound the wait; never block narrowings; require cause in the control room" }
  - { source: code_review, severity: warning, category: quality, location: "orchestrator/space/DefaultSpaceReconciler.kt:253-264", description: "Offer dismissed when offered rooms are absent from a partial catalog", fixable: true, suggestion: "Treat unlinked offered rooms as incomplete" }
  - { source: code_review, severity: warning, category: performance, location: "sqldelight/.../Message.sq:145-157 (+8 queries)", description: "Closure CTE walks ancestry per (account,bit); archive/removal multiply walks", fixable: false, suggestion: "Walk distinct boundary nodes once, then join keys" }
  - { source: code_review, severity: warning, category: best_practices, location: "orchestrator/runtime/message/DefaultMessagingService.kt:340-358", description: "INVITED/row-less accounts pass the send gate", fixable: true, suggestion: "Require ACTIVE+WRITE" }
  - { source: code_review, severity: warning, category: security, location: "orchestrator/runtime/room/DefaultRoomService.kt:88,179; runtime/call/DefaultCallService.kt:847", description: "Genesis spaceId claim (not link rule) hides rooms and forbids leaving them", fixable: false, suggestion: "Gate on the link rule" }
  - { source: code_review, severity: warning, category: security, location: "orchestrator/space/DefaultSpaceOfferInbox.kt:72-100", description: "Unbounded offers per inviter", fixable: true, suggestion: "Cap per inviter and total" }
  - { source: code_review, severity: warning, category: quality, location: "protocol/envelopes/RoomEventPayload.kt:67-137; runtime/space/DefaultSpaceService.kt:220", description: "Genesis bans unbounded on write, bounded to 256 on decode", fixable: true, suggestion: "require() in init; overflow via MemberBan" }
  - { source: code_review, severity: warning, category: performance, location: "orchestrator/space/DefaultSpaceReconciler.kt:173-183", description: "Untracked grace timer coroutine per correction per pass", fixable: true, suggestion: "One wakeup job per space, cancelled on stop" }
  - { source: code_review, severity: info, category: quality, location: "runtime/space/DefaultSpaceService.kt:285-301,441-468", description: "Service and reconciler write duplicate corrections concurrently", fixable: false, suggestion: "Shared per-space mutex" }
  - { source: code_review, severity: info, category: quality, location: "orchestrator/space/SpaceDesiredState.kt:94", description: "Handover Leave ordered before successor Add", fixable: true, suggestion: "Plan Leave(successor) only when successor ACTIVE" }
  - { source: code_review, severity: info, category: quality, location: "sqldelight/.../Message.sq:169", description: "CASE returns NULL for unlisted payload types (implicit hide)", fixable: true, suggestion: "Explicit ELSE / comment" }
  - { source: code_review, severity: info, category: best_practices, location: "fold/room/RoomEventProjector.kt:642-672", description: "Commit spans several transactions", fixable: false, suggestion: "Single transaction" }
  - { source: code_review, severity: info, category: best_practices, location: "orchestrator/runtime/OrchestratorRuntime.kt (spaceReconciler comment)", description: "Reconciler not actually started after the boot sweep", fixable: true, suggestion: "Fix comment or await sweep" }
  - { source: code_review, severity: info, category: quality, location: "fold/room/RoomFold.kt:260,348", description: "No-op removals/bans record narrowings", fixable: false, suggestion: "Document or record only when applied" }
  - { source: code_review, severity: info, category: security, location: "fold/room/RoomFold.kt:200-204", description: "Genesis owner claim without consent for standalone rooms", fixable: false, suggestion: "Honor foreign owner only with spaceId, or document" }
  - { source: code_review, severity: info, category: best_practices, location: "orchestrator/space/DefaultSpaceReconciler.kt:160-164", description: "Stale-view candidates differ from spaces.md §C.5", fixable: true, suggestion: "Align doc or code" }
  - { source: code_review, severity: info, category: performance, location: "orchestrator/space/DefaultSpaceReconciler.kt:282-291", description: "hasOutstandingJoin loads whole room", fixable: true, suggestion: "Targeted query" }
  - { source: code_review, severity: info, category: performance, location: "runtime/space/DefaultSpaceService.kt:98-101", description: "refreshSpaces N+1 and racy", fixable: true, suggestion: "Conflated actor" }
  - { source: code_review, severity: info, category: performance, location: "composeApp/.../state/SpacesController.kt:80-92", description: "Rebuild of all space rooms per incoming message", fixable: true, suggestion: "collectLatest / per-room refresh" }
  - { source: code_review, severity: info, category: quality, location: "orchestrator/runtime/message/DefaultMessagingService.kt:334", description: "TEXT accepted in control rooms", fixable: true, suggestion: "Refuse SPACE_CONTROL sends" }
  - { source: code_review, severity: info, category: best_practices, location: "routing/message/OutboundMessenger.kt:44", description: "Offer reuses OutboxTag.Message", fixable: false, suggestion: "Dedicated tag" }
  - { source: code_review, severity: info, category: quality, location: "orchestrator/store/SpaceRepository.kt (decodeRoomParents)", description: "Store decode bound MAX_PING_ROOMS vs wire MAX_WIRE_ID_LIST", fixable: true, suggestion: "Use MAX_WIRE_ID_LIST" }
  - { source: code_review, severity: info, category: quality, location: "sqldelight/.../4.sqm", description: "GLOBAL rows get access_bits; transient hidden history pre-sweep", fixable: true, suggestion: "Comment / scope update to chat rooms" }
  - { source: code_review, severity: info, category: best_practices, location: "jvmTest/.../JvmSqlitePersistenceFixtures.kt:175-200; DefaultRoomEventProjectorTest.kt; RoomEventPayload.kt:73; PublicApiSurfaceTest", description: "Extensions on own types; semantic require in decode; SpaceOfferPayloadType public", fixable: true, suggestion: "Plain functions; move check to fold; make internal" }
issue_counts:
  critical: 0
  warning: 9
  info: 16
```
