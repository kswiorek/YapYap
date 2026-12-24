# Code Review Report

**Date**: 2026-12-15
**Path**: C:\prog\git\YapYap (branch `spaces`, focus on the spaces implementation and adjacent touched paths)
**Scope**: all (quality, security, performance, best practices)
**Status**: ⚠️ Issues Found

Reviewed against `docs/modules/spaces/spaces.md`, `docs/history/spaces/plan-C.md`, `docs/guide.md`, `docs/modules/room events.md`, `docs/modules/gui/04-screens.md` and `.maister/docs/standards`.

Files read in depth (current tree): `spaces.md`, `RoomFold.kt`, `RoomFoldTypes.kt`, `RoomEventProjector.kt`, `DefaultDagEngine.kt`, `SpaceDesiredState.kt`, `DefaultSpaceReconciler.kt`, `DefaultSpaceService.kt`, `SpaceService.kt`/`SpaceServiceTypes.kt`, `DefaultSpaceOfferInbox.kt`, `SpaceRepository.kt`, `OutstandingJoin.kt`, `SpaceViewReader.kt`, `MetadataRepository.kt`, `MetadataTypes.kt`, `MetadataBudget.kt`, `Metadata.sq`, `Space.sq`, `Room.sq`, `Message.sq`, `4.sqm`/`5.sqm`, `DatabaseInitializer.kt`, `DatabaseFactory.kt`, `AccessBits.kt`, `ProtocolTypes.kt`, `RoomEventPayload.kt`, `SpaceOfferPayload.kt`, `MetadataEntries.kt`, `GlobalEventPayload.kt`, `DagPayload.kt`, `GlobalFold.kt`, `GlobalEventProjector.kt`, `DefaultMessagingService.kt`, `DefaultRoomService.kt`, `DefaultCallService.kt`, `DefaultRoomHistoryPush.kt`, `DefaultSyncCoordinator.kt`, `DefaultSyncPayloadProvider.kt`, `RoomVisibility.kt`, `DefaultFileRequestSource.kt`, `FilePullCoordinator.kt`, `MediaPush.kt`, `NodeGraph.kt`, `OrchestratorRuntime.kt`, `DefaultAccountService.kt`, `DefaultIdentityService.kt`, `AccountRecoveryKeyCodec.kt`, `DefaultIdentityProvisioning.kt`, routing offer path (`MessageInboundHandler`, `MessageService`, `OutboundMessenger`, `SpaceOfferIntake`), and GUI `SpacesController`, `SpaceDraft`, `SpaceDraftTypes`, `SpaceRoles`, `RoleOrder`, `RoomAccess`, `MainShell`, `SpacePane`, `SpaceRailColumn`, `SpaceInviteDialog`, `SpaceProfileModal`, `SpaceMembersPanel`, `InboxPopout`, `ManageSpaceDialog`, `ManageSpaceNav`, `RolePane`, `RoleAccessMatrix`, `RoleMembers`, `MemberPicker`, `CreateSpaceDialog`, `CreateSpaceRoomDialog`, `MarkController`, `PinnedController`, `ProfileCache`, `ProfileEditorController`, `ProfileImagePreparation`, `DatabaseInitializer`, `DefaultRoomEventProjector`.

Most of the earlier review's findings in `docs/modules/spaces/code-review-report.md` are fixed in the current tree: synchronous offer intake (W1), bounded stale-cause wait (W2), partial-catalog offer dismissal (W3), per-boundary-node render CTE (W4), ACTIVE+WRITE send gate (W5), link-rule reads in leave/list/call gating (W6), offer inbox caps (W7), genesis ban bound (W8), tracked wakeup job (W9), single-transaction fold commit (I4), conflated refresh worker (I10), and control-room content refusal (I12).

## Summary

- **Critical**: 0 issues
- **Warnings**: 3 issues
- **Info**: 10 issues

## Critical Issues

None.

## Warnings

### W1. Room/role metadata and media are keyed without their scope room, so one space's admin can overwrite another space's (or a standalone room's) metadata

- **Location**:
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomFold.kt:509-518` (`onSpaceRoomMetadataSet` accepts any `roomId`; no `event.roomId in builder.links` check)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomFold.kt:528-545` (`onRoleCreated` accepts any random `roleId`, including another space's custom or derived default role id; `onRoleMetadataSet` then accepts metadata for it once it exists in the attacker's space)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:763-800` (`spaceCommit` writes metadata for every room/role key the fold carries)
  - `core/src/commonMain/sqldelight/org/yapyap/persistence/Metadata.sq:8-53` (PKs are `(subject_kind, subject_id, entry_key)` / `(subject_kind, subject_id, media_key)`; `delete*`/`select*` ignore `scope_room_id`)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/store/MetadataRepository.kt:65-112`
- **Description**: `metadata_entries` and `media_refs` store `scope_room_id`, but it is not part of the primary key and every read/delete is by `(subject_kind, subject_id)` only. The writing side of the room fold is also missing authority-shape checks:
  1. A room admin of space S1 can publish `SpaceRoomMetadataSet(roomId = R)` for **any** room id R (the fold stores it in `builder.roomMetadata[R]` even when R is not in S1's catalog), and the projector commits `MetadataSubject.Room(R)` with S1's control room as scope. `SpaceService.detailsOf` later reads `MetadataSubject.Room(R)` by id alone, so S2's linked room (or a standalone room) displays S1's injected name/category/description.
  2. A role in S1 can claim the role id of S2's default role (`SpaceIds.defaultRoleId` is derived from S2's space id and is therefore known to S2 members) or an S2 custom role id via `RoleCreated(roleId)`. `onRoleCreated` only rejects the *attacker's own* default role id. The attacker can then publish `RoleMetadataSet` for that id, overwriting S2's committed role metadata (`name`, `colour`, `order`, `hoist`) until S2's control room happens to commit again.
  3. The same event can carry `MediaEntry` values; `media_refs` rows for the victim room/role are then written with the attacker's control room as `scope_room_id`. `DefaultFilePullCoordinator.pullHotMedia` pulls hot refs across all subjects and `DefaultFileRequestSource.canServe` serves a media-ref file to ACTIVE members of the row's scope room, so a crafted row also mixes entitlements across spaces.
- **Why it matters**: A rogue admin of any space can persistently spoof room names and role display metadata in unrelated spaces/standalone rooms, and can inject references into the global media-ref table. The threat model (§C.9) explicitly assumes compromised admins and expects an admin's authority to be confined to their own space; here the scope column exists but is not part of identity or enforced at read/write.
- **Recommendation**:
  - Fold: ignore `SpaceRoomMetadataSet` when `event.roomId` is not in `builder.links` (and/or the catalog may be built in the same commit; requiring a link matches the service's own `RoomNotFound` refusal), and reject `RoleMetadataSet`/`RoleCreated` material that is outside the space's own role set (the default role is the one derived from this space).
  - Schema/store: make the subject identity scope-aware — include `scope_room_id` in the `metadata_entries` / `media_refs` primary keys and in `delete*`/`select*` (new `.sqm` migration), or encode the control room in the role/room subject id. Add tests where two control rooms write metadata for the same room/role id and assert both remain intact and no cross-space media entitlement appears.
  - Optionally have `DefaultFileRequestSource` require that a media row's scope room is a real control room/GLOBAL and that the requester's membership is read from the appropriate owner row, not an attacker-written scope.

### W2. Local `MemberJoin` gaps never become pending sync rows — the documented "gap rows are the backup" path is absent

- **Location**:
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/dag/DefaultDagEngine.kt:274-291` (`appendJoin` stores the join as an orphan with causal holds but emits no `IngestResult`)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:387-414` (`appendJoin` folds and broadcasts the node only)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/sync/DefaultSyncCoordinator.kt:74-81, 228-244, 270-317` (pending sync rows are minted only from `pipeline.ingestResults` / ping frontiers)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:178-190` (KDoc: "the missing parents are asked of [candidates] at once"); `docs/modules/spaces/spaces.md` §C.8 ("The joins are orphans whose gap rows take the offer's candidates")
- **Description**: A joiner's own `MemberJoin` is written locally by `appendJoin` with `prevIds = offer parents` that this device does not hold. `appendJoin` inserts causal holds but never passes an `IngestResult.BecameOrphan` through the pipeline, and `DefaultSyncCoordinator` only calls `processBecameOrphan` (which would mint pending sync rows for the missing parent IDs) for pipeline results. Nothing calls `requestFrontierSync` for the join's missing parents, and `RoomEventProjector.publishMemberJoin`/`publishControlJoin` only broadcast the join node. The primary path works when a candidate receives the join and `RoomHistoryPush` pushes history, but if that push is lost/expired, the room history exceeds `historyPushMax` and the pushed prefix is lost, or the join node itself does not reach any candidate, the joiner has no pending sync row to pull its parents with. This contradicts the explicit design/KDoc backup mechanism and "asked of candidates at once".
- **Why it matters**: Joining a space or a room is a one-shot user action; a dropped invite/history push can leave the account permanently stuck on an orphan join with no retry trigger (especially for a joiner whose local fold has no genesis/frontier to ping about).
- **Recommendation**: After `dagEngine.appendJoin` stores the node (or inside `appendJoin`), expose the missing parent IDs to `SyncCoordinator` (e.g., have `DagEngine.appendJoin` return the ingest result or call `syncCoordinator.requestFrontierSync(roomId, missingParents, candidates = offer candidates, grace zero)` as a port) so gap rows are created immediately with the offer's candidates as the documented backup. Add an integration/unit test asserting a local join with unheld parents creates sync rows for those parents.

### W3. A refused, void or orphan `MemberJoin` counts as outstanding forever and blocks fresh offers/joins

- **Location**:
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/OutstandingJoin.kt:15-28`
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/space/DefaultSpaceService.kt:470-490` (`acceptOffer` returns `Published` without writing when an outstanding join exists)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:287-297, 307-333` (`joinHeldRoom`/`joinFromOffers` skip any room with `hasOutstandingJoin`; offer completion then dismisses it)
- **Description**: `hasOutstandingJoin` returns true if *any* `MemberJoin` authored by the account exists that is not an ancestor of the row's current `removalNodeId`. It does not check whether the join was actually applied by the fold, was ignored (closed join policy, withdrawn invite, concurrent close — a void join), or is still an orphan whose parents never arrived. A room fold that ignores a join emits no removal row, so the stale node keeps `hasOutstandingJoin` true permanently. Consequences:
  - `acceptOffer` on a fresh, valid offer answers `Published` and writes nothing when an older join exists.
  - `joinFromOffers` treats the room as already handled (`continue` / `hasOutstandingJoin == true`) and dismisses the offer (`complete` stays true), deleting the only copy of the room parents.
  - `joinHeldRoom` returns early, so even a reopened open room or a fresh room invite cannot be used by the joiner's own device to write a new join (recovery then depends on an admin's reconciler `MemberAdd`).
- **Why it matters**: The design promises a fresh offer/invite recovers from a stale template (§C.8 "Old templates: ... the joiner needs a fresh offer"), but the implementation rejects it. Offers are dismissed while the account never became a member, and a joiner may have no self-service recovery path.
- **Recommendation**: Distinguish an applied join from an ignored/orphan one instead of using only "exists after last removal". For example: treat only joins whose ancestry is complete (folded or foldable) as outstanding; include a bounded retry/expiry for orphan joins; or when a fresh offer/invite arrives with newer parents, allow a new join (e.g., track the join node id/parent set with the offer and allow a new join when its parents differ). At minimum, do not let `joinFromOffers` dismiss an offer whose join is still an orphan with unheld parents.

## Informational

### I1. Forged `cause` values mint permanent pending sync rows

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:188-208`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/sync/DefaultSyncCoordinator.kt:133-154, 270-317`
- **Description**: The stale-view fix bounds how long a missing `cause` blocks a correction (`staleCauseWait`), but `requestCause` still files a pending sync row for an unauthenticated `cause` from any room admin. Each forged random `cause` produces a `pending_syncs` row and a pull attempt schedule that can never resolve (no pruning exists; see the `TODO` in docs/modules/room events §6). A rogue room admin can grow `pending_syncs`/`sync_attempts` and generate retry traffic by citing fresh random ids on repeated events. §C.9 treats DoS as out of scope, so classify as robustness rather than a security boundary failure.
- **Recommendation**: Skip filing a sync row for a cause that cannot be a node of the control room's DAG (e.g. only file if another control-room member/frontier references it or cap pending sync rows / attempts for causes), or prune unresolved pending syncs after a bounded number of attempts.

### I2. `space_former_owners` exemption is permanent, not "pending handover"

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/SpaceDesiredState.kt:25-33`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomFold.kt:288-301`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/store/SpaceRepository.kt:100,128`
- **Description**: The link rule accepts `roomOwner in control.catalog.formerOwners` forever. The design says a room whose owner is the predecessor still counts as linked *until* the pending handover completes, and §C.9 claims "a room counts as linked only while the space owner owns it". A former owner whose device is lost or modified can keep a room linked/controlled indefinitely (the room owner slot is irrevocable and other admins cannot remove or demote it). The pending-handover exception is needed for honest handover, but without a bound/correlation (e.g. only accepting a former owner while the successor's handover is pending or while the former owner is not yet out of the room) the exception is an enduring bypass.
- **Recommendation**: Bound the exception (e.g. only when the room's owner is a former owner and the room's current admins still include the space owner, or when the control fold can prove a handover is pending), or state and test the permanent residual explicitly; consider surfacing such rooms as standalone/unlinked after the handover settles.

### I3. `appendJoin` accepts `RoomId.GLOBAL` / arbitrary room ids, and offer intake only filters already-ACTIVE spaces

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/dag/DefaultDagEngine.kt:274-291`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/space/DefaultSpaceService.kt:470-487`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceOfferInbox.kt:67-89`; `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:397-414`
- **Description**: Any ACTIVE network account can send a `SpaceOfferPayload.Offer` naming any `spaceId` (subject only to the local account not already being ACTIVE in that room). On acceptance, `publishControlJoin` calls `appendJoin`, which stores a `RoomEvent.MemberJoin` with `VerificationState.VERIFIED` for that room id, without the engine's structural/derivation checks and without rejecting `RoomId.GLOBAL`. A crafted offer naming `GLOBAL` (if the local GLOBAL row is not ACTIVE) or an arbitrary room lets a victim's device write a room-event node into that room and broadcast it to attacker-chosen `candidates` (and at `GLOBAL`, `broadcast` fans it out to every active GLOBAL member). The fold ignores or rejects it later, but the node, causal holds and outbound traffic were created. This is a hardening gap rather than a direct confidentiality break.
- **Recommendation**: Reject `RoomId.GLOBAL` in `DefaultDagEngine.appendJoin` (and generally require a room-scoped, non-GLOBAL room for `MemberJoin`), and in `acceptOffer`/`receive` require that `spaceId` is not GLOBAL and (when known) names a `SPACE_CONTROL` room; cap or validate offer candidates before broadcasting courtesies.

### I4. Archived spaces hide invite/manage in the GUI although the design keeps structural management live

- **Location**: `composeApp/src/commonMain/kotlin/org/yapyap/gui/state/SpacesController.kt:70-72` (`canInvite` includes `!details.archived`); `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/ShellOverlays.kt:170-189`; `SpaceProfileModal.kt:154-161`; `SpacePane.kt:200-219`; contrast `docs/modules/spaces/spaces.md:542-546` ("Structural management stays live ... admins can still invite readers, kick, ban and edit, the owner can still hand over") and `docs/modules/gui/04-screens.md:270-274`
- **Description**: The service (`DefaultSpaceService.invite`, role/metadata setters) allows inviting and editing while a space is archived, and the design says archive masks only content bits. The GUI sets `canInvite = !details.archived && ...` and hides the manage button when archived, so an admin cannot invite a reader or edit roles/metadata in an archived space from the app. The C1 GUI docs themselves mention "space not archived" for Manage, so this is also a documentation/behavior divergence rather than only a code bug.
- **Recommendation**: Decide the intended rule and align GUI, docs and service. If §C.6 is authoritative, drop `!details.archived` from the invite gate and allow opening the manage dialog while archived (content remains read-only through the room bits); otherwise update §C.6 to say the GUI defers these actions to C3/archive state.

### I5. Documentation drift: `space_id` is overwritten unconditionally on fold commit

- **Location**: `docs/modules/room%20events.md:428-431` ("a null one preserves any local value"); `core/src/commonMain/sqldelight/org/yapyap/persistence/Room.sq:123-132` (`updateRoomFromFold` always sets `space_id = :spaceId`); `core/src/commonMain/kotlin/org/yapyap/orchestrator/store/RoomRepository.kt:268-277`; `RoomEventProjector.kt:688`
- **Description**: The doc says a null genesis `spaceId` preserves a local value, but the projector passes `created.spaceId` directly and `updateRoomFromFold` always overwrites the column. Today no local writer sets it (migration 4 sets NULL), so behavior is harmless, but the doc and code disagree (same-change rule).
- **Recommendation**: Either implement the documented preservation (`space_id = COALESCE(:spaceId, space_id)`) if a local value is ever meaningful, or fix `docs/modules/room events.md` to state that genesis is the sole source and is written verbatim.

### I6. Remaining N+1 reads in space list refresh, room link checks and history push

- **Location**:
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/SpaceViewReader.kt:42-46` (`isLinked` reads control room, its members and catalog, then the room's members for one room)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/room/DefaultRoomService.kt:91-105` (calls `control` + `isLinked` per chat room on every projector change)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/call/DefaultCallService.kt:842-843` (`holdsCalls` hits `isLinked` on join/presence paths)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/space/DefaultSpaceService.kt:117-175` (`refreshSpaces` does sequential per-room and per-role `metadata.entriesOf` reads and per-offer `hasJoined` queries; the conflated worker fixed the race, not the read fan-out)
  - `core/src/commonMain/kotlin/org/yapyap/orchestrator/sync/DefaultRoomHistoryPush.kt:74-99,112-153` (loads all foldable rows, builds canonical order/adjacency and decodes every room event for every `MemberAdded`)
- **Description**: These paths are bounded at 10–20 users, but `refreshSpaces`, `RoomService.refreshRooms` and `RoomHistoryPush` scale with rooms × members × events and run on state changes/member additions. `isLinked` re-reads the control view for every room and `refreshRooms` calls `control` twice (once in `isStandalone`, once inside `isLinked`).
- **Recommendation**: Build a `linkedRooms` set once per refresh (one control read + one `roomsOfSpace` query), batch `metadata_entries` reads per subject, and avoid re-decoding all room events in `RoomHistoryPush` (targeted `findRoomEventsBySender`/membership query or cache the trace). Keep the conflated worker.

### I7. Hot-media pull is not scoped to spaces/rooms the local account is entitled to

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/file/FilePullCoordinator.kt:186-191`; `core/src/commonMain/kotlin/org/yapyap/wiring/NodeGraph.kt:411-418`
- **Description**: `pullHotMedia` iterates `metadata.hotMedia()` across every subject and scope and calls `maybePull` for every allowed-size image, without checking that the local account is an ACTIVE member of the row's scope room (or that it is the account's own media). After leaving a space, or from a poisoned media row (W1), the device keeps pulling files it cannot be served; the remote serve gate merely declines each attempt.
- **Recommendation**: Filter `hotMedia()` rows to subjects whose scope room the local account is ACTIVE in (or own-account rows), or have `MetadataReader.hotMedia` accept the local account/visibility filter. This also reduces noise after `SpaceChanged`.

### I8. `CreateSpaceRoomDialog` does not apply the See-gating rule used by the role editor

- **Location**: `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/createspace/CreateSpaceRoomDialog.kt:66-71,111-124`; contrast `composeApp/src/commonMain/kotlin/org/yapyap/gui/state/SpaceDraft.kt:70-92`
- **Description**: Turning `READ` off in the create-room dialog leaves `WRITE`/`REACT`/`PIN` checked, and creates a room whose default role holds those bits while not seeing the room (and for voice rooms, `bits - REACT - PIN` can still leave `WRITE` without `READ`). The role editor clears dependent bits when See is turned off (`clearedWhereUnseen`), and the GUI access matrix disables them; the create dialog is inconsistent and can persist confusing room settings (the desired-state/reconciler ignores default bits for non-readers, but the stored setting is still written).
- **Recommendation**: Clear `SEE_DEPENDENT` bits when `READ` is toggled off in `CreateSpaceRoomDialog` (matching `SpaceDraft.withBit`), and/or refuse non-READ bits without READ in `SpaceService.createRoom` with a clear refusal.

### I9. Profile image preparation leaves temporary files behind

- **Location**: `composeApp/src/jvmMain/kotlin/org/yapyap/gui/media/ProfileImagePreparation.jvm.kt:39-48`; `composeApp/src/commonMain/kotlin/org/yapyap/gui/state/ProfileEditorController.kt:126-138`
- **Description**: `prepareProfileImage` writes a temporary file and registers `deleteOnExit()`. If the user picks an image and then cancels/discards the profile editor, or picks another image before saving, the previous temporary file is never deleted until JVM exit. This is hygiene only, not a data issue.
- **Recommendation**: Delete the temp file after a failed/cancelled save or replace (or allocate in a per-session temp directory cleaned on editor dispose/`ProfileEditorController` lifecycle).

### I10. Standards/documentation nits in the new surfaces

- **Location**:
  - `docs/modules/spaces/spaces.md:975` says an authorized narrowing-intent event is recorded even when it changes nothing; `RoomFold.kt:269` (`onMemberRemove`) and `:363` (`onMemberBan`) do this for self-leaves of never-members and bans of non-members. This lets a self-issued leave of a never-member void a concurrent admin add/invite of that account (bounded by the admin retrying). Worth documenting as an accepted consequence or restricting recording to applied changes.
  - `RoomEventPayload.kt:506,649` (`SettingSet`/`SpaceRoomSettingSet` read `value` with unbounded `readNullableString()` while key is bounded; frame budget bounds it, but the codec's decode bounds are inconsistent with the rest of the payloads).
  - `SpaceService` exposes archive, join-policy, kick/ban/unban, withdraw-invite, admin grant/revoke and leave-with-successor that are not wired into the GUI yet (C3 scope: `docs/modules/gui/04-screens.md`/plan C3). No dead code is strictly implied, but the public surface is wider than the shipped GUI; keep the C3 doc pointer close if that is intentional.

## Metrics

- **Max function length (reviewed new/changed code)**: ~96 lines (`DefaultMessagingService.sendMessage`, 341-437; modified); largest new space functions: `DefaultSpaceReconciler.joinFromOffers`/`RoomFold.run`/`DefaultRoomEventProjector.commit` ~50-75 lines
- **Max nesting depth**: 4 (`SpaceDesiredState.adminCorrections`, `RoomFold` handler nesting, `DefaultMessagingService` send/file paths)
- **Potential vulnerabilities**: 4 (W1 cross-space metadata/media overwrite; I1 forged-cause sync row growth; I3 `appendJoin` arbitrary room/GLOBAL; W3 offer/join lock-out as availability issue)
- **N+1 query risks**: 3 (I6 `SpaceViewReader.isLinked`/`RoomService.refreshRooms`, `SpaceService.refreshSpaces` per-room/role metadata reads, `RoomHistoryPush` per `MemberAdded` full-room scan)
- **Heavy SQL**: 0 new outstanding (the render CTE `roots`/`anc` fix from the prior report is in place; `searchRenderable` repeats the bounds query in its CTE but is bounded to rooms with hits)

## Prioritized Recommendations

1. **Fix W1**: scope `metadata_entries`/`media_refs` by `scope_room_id` in the schema/queries and validate `SpaceRoomMetadataSet` room links and role ids in the room fold. Add cross-space collision tests; this is the only real authority-boundary defect found.
2. **Fix W2**: make local `MemberJoin` gaps create pending sync rows for the offer's candidates (or emit the ingest result through the pipeline), so the documented pull backup actually exists.
3. **Fix W3**: make `hasOutstandingJoin` distinguish applied joins from ignored/orphan joins, and stop dismissing offers whose joins never folded; allow a fresh offer/invite to produce a new join.
4. **Harden I3**: reject `RoomId.GLOBAL` in `appendJoin` and validate offer `spaceId`/candidates; then reduce forged-cause sync-row growth (I1).
5. **Align behavior/docs**: archived-space invite/manage (I4), `space_id` preservation doc (I5), and former-owner link rule bound (I2).
6. **Clean-up/perf**: batch the N+1 space reads (I6), filter hot-media pulls by entitlement (I7), align create-room See gating (I8), and clean temp profile files (I9).

## Structured Result

```yaml
status: "issues_found"
report_path: "verification/code-review-report.md"
summary:
  critical: 0
  warning: 3
  info: 10
  files_analyzed: 60
issues:
  - source: code_review
    severity: warning
    category: security
    description: "Room/role metadata and media_refs are unscoped in the schema and fold accepts arbitrary room/role ids; one space admin can overwrite another space's or standalone room's metadata/media"
    location: "fold/room/RoomFold.kt:509-545; sqldelight/.../Metadata.sq:8-53; orchestrator/store/MetadataRepository.kt:65-112; fold/room/RoomEventProjector.kt:763-800"
    fixable: false
    suggestion: "Include scope_room_id in subject keys/queries, require link/role existence in fold, add cross-space tests"
  - source: code_review
    severity: warning
    category: quality
    description: "Local MemberJoin gaps never mint pending sync rows; documented gap-row backup is missing"
    location: "dag/DefaultDagEngine.kt:274-291; fold/room/RoomEventProjector.kt:387-414; sync/DefaultSyncCoordinator.kt:74-81,228-244"
    fixable: false
    suggestion: "Request missing join parents from offer candidates at once (or emit ingest result through pipeline) and test it"
  - source: code_review
    severity: warning
    category: quality
    description: "Ignored/void/orphan MemberJoin counts as outstanding forever; fresh offers/invites blocked and offers dismissed"
    location: "space/OutstandingJoin.kt:15-28; runtime/space/DefaultSpaceService.kt:470-490; space/DefaultSpaceReconciler.kt:287-333"
    fixable: false
    suggestion: "Distinguish applied from ignored/orphan joins; do not dismiss offers whose joins never folded; allow a new join on fresh parents"
  - source: code_review
    severity: info
    category: quality
    description: "Forged cause values mint permanent pending_sync rows and retry traffic"
    location: "space/DefaultSpaceReconciler.kt:188-208; sync/DefaultSyncCoordinator.kt:270-317"
    fixable: false
    suggestion: "Only file sync rows for plausible control-room causes or prune/limit unresolved rows"
  - source: code_review
    severity: info
    category: security
    description: "space_former_owners link exemption is permanent, not pending-handover bounded"
    location: "space/SpaceDesiredState.kt:25-33; fold/room/RoomFold.kt:288-301; store/SpaceRepository.kt:100,128"
    fixable: false
    suggestion: "Bound the exception or document/test the permanent residual"
  - source: code_review
    severity: info
    category: security
    description: "appendJoin accepts GLOBAL/arbitrary rooms and offer intake only filters already-ACTIVE spaces"
    location: "dag/DefaultDagEngine.kt:274-291; runtime/space/DefaultSpaceService.kt:470-487; space/DefaultSpaceOfferInbox.kt:67-89"
    fixable: true
    suggestion: "Reject RoomId.GLOBAL/non-space offers and validate candidates"
  - source: code_review
    severity: info
    category: best_practices
    description: "GUI blocks invite/manage for archived spaces while design keeps structural management live"
    location: "gui/state/SpacesController.kt:70-72; gui/screens/shell/ShellOverlays.kt:170-189; SpaceProfileModal.kt:154-161; docs/modules/spaces/spaces.md:542-546"
    fixable: true
    suggestion: "Align GUI gate and docs with the intended archived-space rule"
  - source: code_review
    severity: info
    category: best_practices
    description: "Docs say null genesis spaceId preserves local value, but updateRoomFromFold always overwrites space_id"
    location: "docs/modules/room events.md:428-431; sqldelight/.../Room.sq:123-132; orchestrator/store/RoomRepository.kt:268-277"
    fixable: true
    suggestion: "Implement COALESCE or fix the doc"
  - source: code_review
    severity: info
    category: performance
    description: "N+1 reads in SpaceViewReader.isLinked/RoomService.refreshRooms, SpaceService.refreshSpaces and RoomHistoryPush"
    location: "space/SpaceViewReader.kt:42-46; runtime/room/DefaultRoomService.kt:91-105; runtime/space/DefaultSpaceService.kt:117-175; sync/DefaultRoomHistoryPush.kt:74-99,112-153"
    fixable: true
    suggestion: "Compute linked rooms once per refresh, batch metadata reads, avoid full-room event re-scan per MemberAdded"
  - source: code_review
    severity: info
    category: performance
    description: "Hot-media pull iterates every metadata row without local entitlement filter"
    location: "file/FilePullCoordinator.kt:186-191; wiring/NodeGraph.kt:411-418"
    fixable: true
    suggestion: "Filter hotMedia by scope-room ACTIVE membership or own account"
  - source: code_review
    severity: info
    category: best_practices
    description: "CreateSpaceRoomDialog allows Write/React/Pin without Read, unlike the role editor's See rule"
    location: "gui/screens/createspace/CreateSpaceRoomDialog.kt:66-71,111-124; gui/state/SpaceDraft.kt:70-92"
    fixable: true
    suggestion: "Clear dependent bits when READ is turned off (and/or refuse server-side)"
  - source: code_review
    severity: info
    category: best_practices
    description: "Profile image preparation temp files leak until JVM exit when editor is cancelled/replaced"
    location: "gui/media/ProfileImagePreparation.jvm.kt:39-48; gui/state/ProfileEditorController.kt:126-138"
    fixable: true
    suggestion: "Delete temp files on discard/replace or use a cleaned session temp dir"
  - source: code_review
    severity: info
    category: best_practices
    description: "Doc/standards nits: no-op narrowings documented as applied, unbounded SettingSet value decode, SpaceService surface ahead of C3 GUI"
    location: "docs/modules/spaces/spaces.md:975; fold/room/RoomFold.kt:269,363; protocol/envelopes/RoomEventPayload.kt:506,649; runtime/space/SpaceService.kt:76-111"
    fixable: true
    suggestion: "Document/limit no-op narrowings, bound setting values, keep C3 gap documented"
issue_counts:
  critical: 0
  warning: 3
  info: 10
```
