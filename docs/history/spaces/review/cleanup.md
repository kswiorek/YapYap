# Spaces cleanup — agreed plan

**Date:** 2026-12-15 **Source:** [reconciled review](spaces-review-reconciled.md) (item ids such as C1, H3, M2 refer to
it; its line
numbers come from another checkout).

This file records what the owner and Claude decided for each finding, and the order to do the work in. Items 1–3 are
already done in the working tree (uncommitted); the rest is to do.

---

## Decisions

### 1. Local join files gap rows (C1) — done

- `joinRoom` (a plain function in `orchestrator/space/SpaceJoins.kt`, beside `hasOutstandingJoin`) is the one place
  a join is written. It publishes the
  `MemberJoin`, then calls the existing `SyncCoordinator.requestFrontierSync(roomId, parents, senderAccount = null,
  candidates)`. The missing parents get ordinary gap rows with the normal `syncGracePeriod`: push stays primary, the
  gap rows are the backup, and sync has no join special case.
- The projector does not depend on sync. `publishControlJoin` is folded into `publishMemberJoin`.
- Both reconciler join paths use one candidate rule: the offer's candidates plus the room's ACTIVE members, minus the
  local account.
- `DefaultSyncCoordinator.insertSyncForTarget` lost its `firstAttemptAt` parameter (every caller passed the grace).
- Not tested: the grace timing inside the sync coordinator itself, and a two-device `SpaceConvergenceTest` scenario.

### 2. Outstanding join (H2) — done

`hasOutstandingJoin` is true only when the account has a `MemberJoin` newer than its last removal **and** either that
join is still an orphan, or every node on the room's chainable frontier is the account's own (nothing from anyone else
arrived since, so a retry would loop). A join the fold applied and ignored stops blocking as soon as a fresh invite, a
reopen or any other foreign node arrives.

### 3. Scoped metadata and media (H1) — done

- Migration `6.sqm`: `scope_room_id` is part of the primary key of `metadata_entries` and `media_refs`. Every
  select, delete and replace names its scope.
- Scopes: GLOBAL for accounts, the space's control room for a space and its rooms and roles. The space service reads
  under its own control room.
- No fold change: scoped storage alone stops one space overwriting another's room or role rows; a control room may
  still write rows for any room id under its own scope, which nothing reads.
- Hot-media pulls only fetch refs whose scope is GLOBAL or a room the local account is ACTIVE in. The serving side
  already answered only ACTIVE members of the ref's scope room.

### 4. One room list (H3) — done

- `RoomService.rooms` lists every room the account sees, space rooms included. Each row carries its `spaceId`, its
  effective `archived` (own archive or the space's), and its display name from the right metadata scope.
- `SpaceService` keeps only space data: members, roles, the room order and categories, per-role access, room ids.
- The five GUI merge sites (`MainShell`, `MessageNotifier`, `TaskbarBadgeController`, `ShellSelection`/`SpacePane`,
  `SpacesController`) read the one stream. Notifications never fire for unlisted, broken-link or control rooms.
- Delete `SpaceRoomView.defaultRoleBits` and any other field the unified row makes redundant.
- Reverses decision I17 in `docs/modules/gui-api.md`; update it.

Done. `RoomDetails` gains `spaceId` and the effective `archived`; `DefaultRoomService.refreshRooms` lists standalone
rooms and linked rooms the local account is ACTIVE in (by `RoomPolicy`), loads each control view once per pass, and
reads a space room's name from the control scope through `SpaceRoomMetadata` (shared with `DefaultSpaceService`). It
already refreshes on every projector change, `SpaceChanged` included. `SpaceRoomView` is now `roomId` + `metadata`;
`defaultRoleBits` is gone. `RoomsController.items` is the one GUI list (`RoomListItem` gains `hidden` and `access`);
`SpaceRoomItem` is deleted, `SpacesController` only groups. Left: `RoomsController` still reads every room's preview on
each incoming message (the M5 per-message cost, now in one place); a per-room refresh is the next step there.

### 5. Room capabilities (H4) — done

- Fold: in a control room everyone, admins and the owner included, gets only `READ`. Structural authority in the
  control room still comes from `effectiveAdmin`.
- Send, react, pin, typing (sending and the receiver-side drop) become plain "ACTIVE + bit" checks; every
  `isControlRoom` special case goes. This fixes typing in control rooms.
- One `RoomPolicy` (control room, linked, holds calls) replaces the scattered link checks in `DefaultRoomService`,
  `DefaultCallService` and messaging.
- `RoomService` `addMember`, `removeMember`, `grantAdmin` and `revokeAdmin` refuse linked rooms with `SpaceRoom`, as
  `leaveRoom` already does.
- Tests: control-room send/react/pin/typing for owner, admin and member; the receiver drop; linked-room membership
  mutators refused.

Done. The fold gives a control room `READ` only. Messaging has one `contentRefusal(roomId, account, bit)` (ACTIVE +
bit) behind send, react, pin, `setTyping` and the typing drop. `SpaceViewReader.policyOf(room)` returns the internal
`RoomPolicy` (`isControlRoom`, `isLinked`, `isStandalone`, `holdsCalls`, and `isSpaceRoom`), loading the control view
once; it replaced `SpaceViewReader.isLinked`, `DefaultRoomService.isStandalone`'s double read and
`DefaultCallService.holdsCalls`'s check. The four mutators and `leaveRoom` refuse a linked or control room with
`SpaceRoom`. No refusal was removed: `NotPermitted` covers the control room now. Not done: nothing.

### 6. History push from fold provenance (H5) — done

- When a member becomes ACTIVE, the fold records the node that admitted them and the accounts that authorised it
  (`MemberAdd` author, the inviters, or the owner for an open join).
- `RoomStateChange.MemberAdded` carries those plus the previous removal node, taken from the member's row before the
  commit.
- `DefaultRoomHistoryPush` uses them and an existing ancestry query; `traceMembership` and the private `closureOf`
  are deleted. Only the authorising account's device pushes, and it decides before loading any room events.

Done. `FoldRoomMember.admission` (`MemberAdmission(nodeId, authorisers)`) is set when a member becomes ACTIVE (genesis
author, `MemberAdd` author, the valid inviters of an invited join, the owner for an open join), kept through role
changes and cleared on leaving ACTIVE. The projector's diff sees the fold output, so storage did not change.
`MemberAdded(roomId, accountId, admission, previousRemovalNodeId)`; `admission` is null only for a row that lands
already REMOVED. The push reads the closure with the new SQL query `selectAncestorClosure` /
`MessageRepository.findAncestorClosure(node, excluding)`. A further valid invite of an already INVITED member now adds
its author to the authorisers (the fold used to drop it). Not done: nothing.

### 7. One "create" result (H6) — done

- A generic `CreateResult` (`Created(value)` / `Refused(reason)`; later made generic in the refusal too, see "Second
  review") replaces `CreateSpaceResult`,
  `CreateRoleResult` and `CreateSpaceRoomResult`.
- One shared helper does authorise → write → handle `FrontierUnavailable` → refresh → map the outcome, for
  `createSpace`, `createRole`, `createRoom` and `createLinkedRoom` (and `act`): `authorized` (gate;
  `FrontierUnavailable` → `HistoryIncomplete`, reconcile and refresh on `Created`); `act` maps `CreateResult<Unit, _>`
  to
  `Outcome`. `createSpace` uses the frontier helper without a gate.
- The GUI's three near-identical `when` blocks in `SpacesController` collapse into one `create` helper; `RefusalText`
  stays the one mapping. Not done: nothing.

### 8. Archiving (M1) — done

- The core computes effective `archived` (own or space) once; the GUI masks access bits once (`RoomAccess`), with no
  compensating `||` and no second mask.
- Archived space: follow `spaces.md` §C.6. Structural management stays live — admins can still invite readers, kick,
  ban and edit, the owner can still hand over, members can always leave. The GUI shows Manage and Invite for an
  archived space instead of hiding them (`SpacesController.canInvite`, `ShellOverlays`, `SpaceProfileModal`,
  `SpacePane`). Otherwise archiving would have to be permanent, which was decided against. Align
  `docs/modules/gui/04-screens.md`.

Done. `SpaceRoomView.archived` is own-or-space in `detailsOf`; `SpacesController` passes it as is; `roomAccess` is the
GUI's only mask, and the room fold masks the bits for the core's own checks (same rule, different consumer). Archived
spaces show Invite and Manage again (`SpacesController.canInvite`, `SpaceProfileModal`); creating a room stays hidden in
one (it would be born archived), and `ShellOverlays` and `SpacePane` held no other archive gate. Left: the reconciler
window, in which a space archive is not yet in a room's bits, so `DefaultMessagingService` still accepts a send, react
or pin until the pass has written it (documented in `spaces.md` §C.6, `gui-api.md` and the `SpaceRoomView.archived`
KDoc). `RoomAccess.READ_ONLY` became `NONE_SELECTED` (L1).

### 9. Access bits (M2) — done

- No See gate in the core: room membership is already the gate (a member whose roles have no `READ` on a room is not
  in it, so its other bits there do nothing). Write without See only matters when another held role sees, which the
  union model allows. Document this in `spaces.md` §C.7.
- One public set on `AccessBit` for "the bits beyond See" (`WRITE`, `REACT`, `PIN`), replacing `GRANTABLE_BITS` in
  `RoomFold` and `SpaceDesiredState`, `SEE_DEPENDENT` in `SpaceDraft`, and the hand-written set in
  `CreateSpaceRoomDialog`. The fold's private bit parser uses it too.
- `CreateSpaceRoomDialog`: turning See off clears Write, React and Pin, as the role editor does; reuse the role
  editor's toggle definitions.
- `AccessBits.of` encodes across several bytes (bit 8 and beyond); tests for bit 8 and bit 200; reconcile "unknown
  bits are kept" with `RoomRepository.accessBitOf` throwing on unknown rows, and with `Int` masks in storage.

Done as written. `AccessBit.GRANTABLE` is the one set; `AccessBit`'s companion is public, with `maskOf`/`setOf` internal
and the `Int` limit (indices below 31, only known bits in storage) stated on them. `RoleAccessMatrix`'s column
definitions are internal and the create-room dialog iterates them (voice rooms get fewer columns). Not done: storage
was not widened; `RoomRepository.accessBitOf` stays as a corrupt-data check, and no path was found for unknown bits to
reach storage.

### 10. Space handover and the link rule (M7) — done

**The link rule stays.** A room belongs to space S when its genesis names S, S's catalog links it with the same type,
and its owner is in S's ownership history (the current owner or a former owner). Belonging alone is already a ledger
(`catalog.links` plus the genesis); the owner check carries authority: inside a room's DAG only the owner slot is
irrevocable, and R7 needs the space owner to hold it in every space room. Feeding authority from the control fold into
room folds was rejected, because it would make a fold depend on a second DAG. Dropping the owner check was rejected,
because a rogue admin could then link a room they own forever.

**Making handover hard to break:**

1. Leaving the space with a successor writes the control-room handover and then a `MemberRemove(self, successor)` in
   every room the owner owns, all in the same action. The reconciler is only the backup.
2. Room fold: in a room-level `MemberRemove(self, successor)` the successor no longer has to be ACTIVE in the room,
   only not banned there; the handover makes them the room's ACTIVE owner. Their activation is a widening of their
   membership, so a concurrent ban or removal voids it, and then the whole handover is ignored and the old owner stays
   owner. The control room keeps its rule: the successor must be ACTIVE in the space.
3. The handover shows as in progress in the GUI ("keep YapYap open") until every handover node (control room and each
   room) has a push ACK (`MessageCarrier.deliveries`) from at least one other account, the successor being the natural
   one. Relay deposits are not observable, but another account holding a node is enough: pings and sync spread it
   from there. A restart resends from the durable outbox.
4. The reconciler hands over every space room the device owns while it is not the space owner, naming the space owner.
   If it is still a space member, desired state re-adds it as an ordinary member. This also covers an old owner
   invited back before its device caught up.
5. Document the residual risk in §C.9: the device is lost before any other account has received the handover. The
   former owner then keeps owner power in those rooms, and the rooms stay linked through the ownership history.

### 11. Forged causes (M6, first half) — done

Sync is not changed: a row every candidate has NACKed stays as the deliberate "nobody has this" marker. Delete the
reconciler's `requestCause` instead. The wait it feeds is already capped (`staleCauseWait`), and a cited control node
arrives the normal way (control-room pushes, ping frontiers). A forged cause then costs at most a capped delay and
mints no rows.

### 12. Narrowing events that change nothing (M10) — done

Keep: a self-leave or a ban that changes nothing still voids a concurrent add or invite — the person declined, or the
ban should win. Document the consequence in `spaces.md` (near the concurrency rule).

Done 10: `DefaultSpaceService.leave` writes the control handover, then a room handover (citing the control node) in
every
linked room the owner owns, unless the successor is banned there. The fold's ordinary-room handover needs only a
non-banned successor, creates the ACTIVE owner with admission at the handover node, and is voided by a concurrent
narrowing; for that, an authorised removal or ban aimed at the owner now records its narrowing even though it changes
nothing. `SpaceService.handovers: StateFlow<Set<SpaceId>>` is in memory (cleared on ACKs from another account through
`MessageCarrier.deliveries`, a restart forgets it); the GUI shows `HandoverBanner`. The reconciler hands over any linked
room its device owns while not the space owner (skipped while the space owner is banned there). Not done: the GUI has
no space-leave action yet, so only the progress display exists.
Done 11: `requestCause` deleted; the reconciler keeps `syncCoordinator` for joins. Done 12: documented in `spaces.md`
§C.2.

---

## Mechanical fixes

- **Dead code (M9):** `SpaceRepository.spacesLinking` and `deleteOffersOf` (and their queries), `RoomRepository.
  boundariesOf` once confirmed test-only, the redundant control re-read in `shareOffer` (done with decision 7).
  `defaultRoleBits` goes with
  decision 4. — done (core): `spacesLinking`, `deleteOffersOf` and `boundariesOf` and their queries removed (the
  boundary rows stay: `Message.sq` reads them; the persistence test reads them through a fixture).
- **Metadata validation (M3):** one helper for "check shape, name separately, admit within budget, refuse if a field
  was dropped", used by `DefaultSpaceService`, `DefaultAccountService`, `RoomEventProjector` and the global
  projector; the fold's shape check stays authoritative and shares the rule functions. — done: `metadataTextProblem`/
  `admittedFields` in `orchestrator/metadata/MetadataText.kt` back the space service, the account service and both
  projectors.
- **Genesis from desired state (M4):** `createLinkedRoom` takes its genesis members, settings and bans from
  `SpaceDesiredState` instead of recomputing them; consider one genesis factory shared with `DefaultRoomService.
  createRoom`. Test: a fresh room's genesis equals its desired state. Fix the `DefaultSpaceService` comment that says
  only genesis, access and link are written there. — done: `SpaceDesiredState.desiredNewRoom` feeds `createLinkedRoom`;
  not shared with `DefaultRoomService.createRoom` (it does not fall out naturally).
- **Read fan-out (M5):** link checks take an already loaded control view (no double `control()` in `isStandalone`);
  cache `defaultRoleId` per space; batch metadata reads; read control rooms with `controlRoomIds()` instead of
  `roomOf` per room; replace only changed metadata on a control commit; `SpacesController` stops rebuilding the
  whole list per message (largely solved by decision 4). Add a read-count guard test around `refreshRooms`. — core part
  done: `defaultRoleId` hashed once per space in `SpaceViewReader`, `entriesOfKind` batches metadata reads in
  `detailsOf`, `controlRoomIds()` in the projector sweep, unchanged metadata is not replaced on a control commit. The
  read-count guard test and the `SpacesController` part are not done here.
- **Input checks (M6, second half):** `DefaultDagEngine.appendJoin` refuses `RoomId.GLOBAL`; accepting or receiving an
  offer refuses a GLOBAL space id; offer candidates are capped before broadcasting. — done: `appendJoin` requires a
  non-GLOBAL room, `acceptOffer` and the offer inbox refuse a GLOBAL space, `joinRoom` caps candidates at
  `MAX_WIRE_ID_LIST`.
- **GUI duplication (M8):** one dialog skeleton (header, close, footer) for the create/invite dialogs; one place for
  the metadata keys (`name`, `description`); `ProfileBanner` takes any icon slot so `SpaceProfileModal` reuses it;
  profile temp files deleted on discard or replace. — done: `YapFormDialog` (create/invite/create-room dialogs),
  `SpaceMetadataKeys`
  (the core's `MetadataBounds` is internal), `ProfileBanner` with an icon slot, `ProfileEditorController.dispose` plus
  `discardPreparedProfileImage`.
- **Docs and comments (M10):** `docs/modules/room events.md` on the genesis `spaceId` (`updateRoomFromFold` writes it
  verbatim — fix the doc, or `COALESCE` if a local value ever matters); stale comments in `RoomEventProjector`,
  `DefaultSyncCoordinator` and `SpaceRoomView.archived`; bound `SettingSet`/`SpaceRoomSettingSet` `value` decode like
  the key; keep the C3 note for the service surface the GUI does not use yet. — done (core): `room events.md` genesis
  `spaceId` fixed, setting values bounded by `SettingKeys.MAX_VALUE_BYTES`; the other comments were already fixed by
  earlier decisions.
- **Logging (L1):** a distinct `LogEvent` for refresh failures instead of `SPACE_RECONCILED`; `RoomAccess.READ_ONLY`
  (renamed, decision 8)
  naming checked when decision 8 touches it. — `SPACE_REFRESH_FAILED` added and used by `DefaultSpaceService.start` (the
  `READ_ONLY` naming is the GUI's).
- **L2:** no change — the explicit publish methods stay.

### Follow-up gaps

- **M6 tests — done:** `appendJoin` refuses GLOBAL (`DefaultDagEngineTest`), `acceptOffer` refuses a GLOBAL space with
  `SpaceNotFound` and `joinRoom` caps candidates at `MAX_WIRE_ID_LIST` for both the join's pushes and the frontier sync
  (`DefaultSpaceServiceTest`), the offer inbox ignores a GLOBAL-space offer (`DefaultSpaceOfferInboxTest`).
- **`refreshSpaces` `hasJoined` per offer — left as is:** `hasJoined` is the member row plus `hasOutstandingJoin`
  (join events by sender, ancestry of the removal, the room frontier). The ancestry check cannot be one SQL statement,
  and batching only the status read would save nothing, because an offer is kept only for a space the account has not
  joined.
- **Join backup tests — (a) done:** `DefaultSyncCoordinatorTest` covers `requestFrontierSync` with a null sender and
  candidates (rows for unheld tips only, with the candidates, first attempt after `syncGracePeriod`). **(b) skipped:**
  `SpaceConvergenceTest`'s `Simulation` folds and reconciles states only; it has no sync coordinator, gap rows or
  device-level delivery loss, so "inviter offline, another member serves the history" cannot be expressed there.

---

## Order

1. Decisions 4, 5, 8 and 9 together (one room and access model), with the M5 read fan-out fixes they touch.
2. Decisions 6 and 7.
3. Decision 10 (handover), then 11 and 12.
4. The remaining mechanical fixes, each alongside or after whatever touches the same files.
5. Full `:core:jvmTest :composeApp:jvmTest`, lint, and a run of the app.

---

## Second review (pragmatic-review.md, 2026-12-16)

- **One outcome shape, separate refusal vocabularies (decision 2):** `Outcome<R>` (`Published` / `Refused(reason)`) and
  `CreateResult<T, R>` (`Created(value)` / `Refused(reason)`) in `org.yapyap.orchestrator.runtime` replace
  `RoomEventOutcome`, `SpaceEventOutcome`, `CreateRoomResult`, the space `CreateResult` and `ProfileUpdateResult`. The
  refusals stay each service's own contract (`RoomEventRefusal`, `SpaceEventRefusal`, `ProfileUpdateRefusal`,
  `CreateRoomRefusal`): same-named cases mean different things (`NotAdmin` of a room vs. of a space, `NotReady` vs.
  `HistoryIncomplete`), and a merged vocabulary would let a service return a case that cannot happen there and
  force every GUI `when` to handle it.
- **The frontier catch stays one per service, on purpose (decision 2):** `DagException.FrontierUnavailable` is caught
  once in the function each service's writes already go through (`DefaultRoomService.publish`,
  `DefaultSpaceService.authorized` and `createSpace`, `DefaultAccountService.updateProfile`), logging `APPEND_REFUSED`
  with the room and returning that service's own "not ready" value. A shared helper only threaded each service's
  refusal through another wrapper, and the eight other catch sites (messaging, account, admin, call log, onboarding)
  were never shared either.
- **Fewer wrappers in `DefaultSpaceService` (decision 3):** `authorize`, `authorized` (merged with `writing`: gate,
  write,
  then a reconcile pass and a refresh after a `Created`) and `act`; `actWriting` and the manual reconcile in
  `createLinkedRoom` are gone. The pass is idempotent, so room-only actions find nothing to do. `invite` keeps its
  mid-body `reconcile` (the offer must name the room invites that pass writes).
- **One image pipeline, one image refusal (decision 4):** `ProfileImageImporter.publish(replacements, write)` is the
  only
  entry (import, write, release on any exception, confirm); `ImageRefusal` is a public GUI-API type (`runtime.account`)
  carried by `SpaceEventRefusal.Image` and `ProfileUpdateRefusal.Image`, mapped by one
  `RefusalText` function that takes the subject (profile or space picture).
- **Reads batched (M-1, 3.4.4, L-4):** `RoomRepository.memberStatusesOfRooms(roomIds)` (`selectMemberRowsForRooms`, one
  `IN` statement, grouped by room, no migration) replaces a `memberRowOf` and a `memberStatusesOfRoom` per room in
  `DefaultRoomService.refreshRooms` and `detailsOf` (the rows are read once and handed to `SpaceViewReader.policyOf` and
  `detailsOf`), and the per-room `membersOf` in `SpaceViewReader.linkedRooms`. `SpaceRoomMetadata.fieldsBySubject`
  replaces
  `fieldsByRoom` and serves rooms and roles; `DefaultSpaceService` has one `nameOf(control, spaceFields)`. The
  read-count
  guard test (3.4.4, M6) exists: `DefaultRoomServiceTest` counts catalog, metadata and member reads of a refresh.
- **Offers read once per reconcile pass (M-3):** `DefaultSpaceReconciler.pass` reads the space's offers once and passes
  them to `joinHeldRoom` and `joinFromOffers`. The `hasOutstandingJoin` wrapper (3.4.1) and the divergent `acceptOffer`
  candidates (3.4.2, H-1) are gone: `SpaceJoins` is the one join rule and the sync coordinator follows up published
  joins.
- **`DefaultSyncCoordinator.start` uses `guarded`:** the ping and published-join collectors log through the shared
  helper (same event, message and fields as before).
- **Small items done:** `DefaultSpaceOfferInbox.receive` reads the offer list once (L-1); `ControlView`/`RoomView` share
  `ownerOf` and `RoomCorrection.target` removed the second 12-branch match (L-5); `docs/modules/gui-api.md` names only
  `RoomDetails.accessBits` (L-6); the GUI account multi-pickers and person rows share `AccountPickList`, `PersonRow` and
  `PanelRow` (M-5); the import order in `DefaultRoomServiceTest` is fixed.
- **One `MemberRow` in the right panel (M-5):** `RightPanel.kt` defines the public `MemberRow` and `SpaceMembersPanel`
  calls it (one definition, two call sites); the two other `MemberRow`s are private to the settings and space-management
  member panes, with different content (device expansion, a role menu) and unrelated parameters, so they stay.
- **Left on purpose:**
    - The reconciler's `spaceOf` reads one indexed room row per change: caching control ids would need its own
      invalidation.
    - The offer inbox's "already joined" check reads only the member row; `SpaceJoins.status` would add the history scan
      for nothing.
    - `allChatRoomIds()` stays beside `allChatRooms()`: its callers need ids only.
    - `requestFrontierSync` stays on the `SyncCoordinator` interface: onboarding uses it.
    - `sendOffer` still reads the space name itself: nothing has read it already.
    - `SpaceViewReader.defaultRoleIds` stays a cache (L-2): bounded by the spaces known, a pure hash.
    - `MessageNotifier` keeps looking up the space name (L-3): adding it to `RoomDetails` would mix space data into the
      room model.
- **`GlobalEventOutcome` is `Outcome<GlobalEventRefusal>`:** the same `Published` / `Refused(reason)` shape as the
  shared
  `Outcome`, so the type is gone from core, the GUI, the `PublicApiSurfaceTest` whitelist and the docs
  (`GlobalEventRefusal.kt` keeps the refusal vocabulary). `SponsorOutcome` stays: it carries `adminGranted`.
- **`DefaultAccountService.publish`:** `removeOwnDevice`, `removeThisDevice` and `removeOwnAccount` write through one
  private `publish` with the one `FrontierUnavailable` catch; `updateProfile` keeps its own, because its refusal type
  differs.
- **`DefaultRoomService.refuseMemberChange`:** `removeMember`, `grantAdmin` and `revokeAdmin` run the three pre-checks
  (room, local admin right, target) as one function returning the first refusal.
- **`invite` (decision 3 follow-up):** the pass after the offer finds nothing to do; its KDoc says so, and the code
  stays (a separate path through the helpers would cost more than the idempotent pass).
- **Also left on purpose:** the account and space media reads serve different purposes (the account republishes what it
  keeps, the space only displays); the two `APPEND_REFUSED` warnings in `createSpace` log different failures; the other
  frontier catches (messaging, admin, onboarding, call log) are each the only one in their service.

## Twin types and extensions (2026-12-17)

An audit of every extension on a type we control and every `when` or constructor that copies one type into a
same-shaped twin (owner request after `TransportStatusMapping.kt`).

- **Twin types merged into the lower layer's public type:** `LocalTransportStatus`, `TransportProblem`,
  `TransportProblemKind`, `RecoveryAction`, `DirectLinkStatus` and `PeerConnectionState` (routing), `SourceKind`,
  `MediaSize` and `MessageAttachment` (protocol). The orchestrator copies (`TransportStatusMapping.kt`,
  `CallConnection`, `MediaRole`, `DagPayload.PixelSize`, the runtime `MessageAttachment`) and their mappers are gone.
  `WireExtension` is public with an internal constructor, because `MessageAttachment.copy` carries its unknown fields.
- **Codecs on their types:** the identity keys, `AccountIdentity`, `DeviceIdentity`, `SignedPreKey` and the bootstrap
  prefix encode and decode themselves; `writeNullable`/`readNullable` replace four copies. `DagPayload` encodes on the
  interface over `bodyBytes()`. `FileSeal`, `FileDescriptor` and `FileReceiveRow` hold one `FileManifest`.
- **Extensions became members** where the logic belongs to the type, and the copies of the same logic point at them:
  `OnboardingState.inProgress` (four copies; `MainShell` keeps its own "done or never started" check),
  `MessageCursor` ordering, `RoomDetails.isGroup`, `MediaSize.aspect`, `FileSource.location`, `DeviceDirectory`
  (`isKnownNonBanned`, `isActive`), `PeerState`, `SessionPhase`, `TorHealth`, `Link`, `OutboxTag`,
  `FilePullAttempt.waiting`, the settings fields' TOML codec, the GUI's `VoicePrefs`/`EmbedPrefs`/`UiPreferences`,
  `Video.subscribe`, `MediaKind.isImage`, `AttachedFile.toPicked`. Display strings went to `copy/` (`TransportText`,
  `AccountText`); Android intents to one object per concern (`RoomIntents`, `CallIntents`, `ShareIntents`) with one
  room lookup and one replay guard.
- **Kept:** extensions on SQLDelight rows and on third-party, platform, Compose and stdlib types; `FileSource.localFile`
  (JVM glue); private helpers that need their owner's state (`isStale`, `isWatching`, `iceServers`). The ban checks in
  `InboundEnvelopeProcessor`, `CryptoMaintenance` and `BootDiagnoser` each check something different, so they stay.
  `FileFailureReason` is not a twin of `FileCancelReason` (six routing outcomes against the GUI's reasons).
- **Tests:** extensions on a test's own harness became members; extensions on production types in tests stay until the
  tests are rewritten.
