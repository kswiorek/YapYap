# Reconciled Review — Spaces Implementation

**Date:** 2026-12-15  
**Repository:** `C:\prog\git\YapYap` (branch `spaces`)  
**Scope:** New spaces implementation across core protocols, folds, stores, sync, runtime, and GUI, plus adjacent touched paths.  
**Analysis only.** No source, test, or configuration was modified.

**Reports reconciled (retained in full alongside this file):**
- [Pragmatic review](pragmatic-review.md): duplication, wrappers, special cases, design-induced mess.
- [Independent code review](code-review-report.md): quality, security, performance, best practices.

This reconciled document is the primary summary to read first; the linked source reports contain the full detailed evidence, before/after examples, metrics, and standalone structured results. Findings below reference the source IDs (e.g. `Pragmatic C1`, `Code W2`) so any detail can be traced back.

The independent code review confirmed the pragmatic review's highest-impact correctness finding (missing local-join gap backup) and surfaced additional security/reliability findings, notably unscoped room/role metadata identity, stale outstanding joins blocking fresh offers, permanent former-owner link exemption, forged-cause sync growth, unvalidated `appendJoin`/offer inputs, and several doc/GUI drifts. Related findings from both reports have been consolidated below under general fixes where one mechanism resolves multiple symptoms.

---

## 1. Executive Summary

**Overall assessment: ⚠️ Sound core model, but the space layer still has glued-on glue, duplicate policy, and several real reliability/authority-boundary gaps.**

The core direction is good: spaces are control rooms folded by the existing room fold (`R1–R13`), desired state is pure, the store commits a fold in one transaction, and the shared `RoomHistoryPush` / metadata tables / media push / offer intake are mostly well generalized.

The remaining problems cluster into a few root causes:

1. **Join lifecycle is not unified with ingest/fold state** — local joins bypass the pipeline and drop the documented gap-row backup (Critical), and stale/ignored joins are treated as outstanding forever, blocking fresh offers (High).
2. **Room/role metadata identity is not scope-aware and the fold accepts out-of-scope writes** — a space admin can overwrite another space's or standalone room's metadata/media (High security), and hot-media pulls are not entitlement-filtered.
3. **Room shape/capability/policy is expressed as scattered special cases** — two room models stitched in five GUI places, ad-hoc `isControlRoom`/`isLinked`/archive checks, inconsistent `RoomService` guards, and UI-only role-bit rules.
4. **Duplicate implementations of domain rules** — `DefaultRoomHistoryPush` re-implements membership semantics; `SpaceService` duplicates `RoomService` plumbing and result wrappers; room-creation/genesis and metadata validation/budget formulas are copied; access-bit constants exist in four places.
5. **Dead/test-only APIs, stale comments, and doc/behavior drift** accumulated around superseded designs (`requestJoinSync`, `firstAttemptAt`, `spacesLinking`, `defaultRoleBits`, `space_id` doc, archived-space GUI, See-gate, R15 bit writer).

### Consolidated severity counts

| Severity | Count |
|---|---:|
| Critical | 1 |
| High | 6 |
| Medium | 10 |
| Low | 2 |

---

## 2. Critical

### C1. Local `MemberJoin` gaps never mint pending sync rows — the documented "gap rows are the backup" path is absent

**Sources:** Pragmatic C1; Code Review W2; related stale docs from Pragmatic L1.

**Locations:**
- `core/.../orchestrator/dag/DefaultDagEngine.kt:274-291` — `appendJoin` stores the node via `store(...)` and discards the result; no `IngestResult` reaches the pipeline.
- `DefaultDagEngine.kt:308-390` — `store` builds orphan holds/`BecameOrphan` but emits nothing itself.
- `core/.../orchestrator/fold/room/RoomEventProjector.kt:387-414` — `appendJoin` folds and broadcasts only; removed `requestJoinSync` / `requestFrontierSync` calls.
- `core/.../orchestrator/sync/DefaultSyncCoordinator.kt:74-81, 133-154, 228-244, 266-317` — pending sync rows only minted from `pipeline.ingestResults` / ping frontiers. `firstAttemptAt` exists for "at once" but every caller passes `now + syncGracePeriod`; no immediate caller remains.
- Contradictory comments/docs: `RoomEventProjector.kt:178-190` ("missing parents are asked of candidates at once"), `docs/modules/spaces/spaces.md` §C.8 ("joins are orphans whose gap rows take the offer's candidates"), `DefaultSyncCoordinator.kt:266-274`.

**Description:** The joiner's local `MemberJoin` has `prevIds = offer parents` not held locally, but `appendJoin` bypasses `DefaultInboundMessagePipeline`, so `DefaultSyncCoordinator.processBecameOrphan` never creates pending sync rows for the missing parents. `RoomHistoryPush` only pushes if an authorizing account's device folds the joiner `ACTIVE`. If that inviter/owner is offline, the push is lost, the room history exceeds `historyPushMax`, or the join node never reaches a candidate, the joiner is permanently stuck on an orphan join with no backup pull path. This contradicts the explicit design/KDoc backup promise.

**Why it matters:** A one-shot user action (joining a space/room) can fail permanently despite other candidates holding the history. This is a regression from removing the join-sync special case without routing local joins through the general orphan path.

**General fix:**
- Make local join storage flow through the same orphan-gap machinery as network ingest: have `DefaultDagEngine.appendJoin` return/emit its `IngestResult`, or expose one generic `SyncCoordinator.requestFrontierSync(roomId, missingParents, candidates = offer candidates, immediate = true)` and call it from `appendJoin` (not a join-specific verb).
- Delete/repair dead `firstAttemptAt` API surface and stale "at once" comments once the path is unified.
- Add regression test: join while inviter is offline; assert pending-sync rows exist for missing parents and a non-inviter candidate can serve the history.

---

## 3. High

### H1. Room/role metadata and media are keyed without their scope room, and the fold accepts out-of-scope writes

**Sources:** Code Review W1 (expands Pragmatic M3); Code Review I7 (hot-media entitlement).

**Locations:**
- `core/.../orchestrator/fold/room/RoomFold.kt:509-545` — `onSpaceRoomMetadataSet` accepts any `roomId` (no `event.roomId in builder.links` check); `onRoleCreated` accepts any random `roleId` (only rejects attacker's own default role id), and `onRoleMetadataSet` then accepts metadata for it.
- `core/.../orchestrator/fold/room/RoomEventProjector.kt:763-800` — `spaceCommit` writes metadata for every room/role key carried by the fold.
- `core/src/commonMain/sqldelight/org/yapyap/persistence/Metadata.sq:8-53` — PKs are `(subject_kind, subject_id, entry_key)` / `(subject_kind, subject_id, media_key)`; `scope_room_id` is not part of identity and `delete*`/`select*` ignore it.
- `core/.../orchestrator/store/MetadataRepository.kt:65-112`.
- Hot-media pull: `core/.../orchestrator/file/FilePullCoordinator.kt:186-191`; `core/.../wiring/NodeGraph.kt:411-418`.

**Description:**
1. **Arbitrary room metadata injection:** A room admin of space S1 can publish `SpaceRoomMetadataSet(roomId = R)` for any room id R, stored in `builder.roomMetadata[R]` even when R is not in S1's catalog; projector writes `MetadataSubject.Room(R)` with S1's control room as scope. `SpaceService.detailsOf` later reads by id alone, so S2's linked room or a standalone room displays S1's injected name/category/description.
2. **Role id collision/overwrite:** A role in S1 can claim the id of S2's default role (`SpaceIds.defaultRoleId` derives from S2's space id, known to S2 members) or an S2 custom role id via `RoleCreated(roleId)`. The attacker then publishes `RoleMetadataSet` for that id, overwriting S2's metadata (`name`, `colour`, `order`, `hoist`) until S2's control room happens to commit again.
3. **Cross-space media entitlement:** The same event can carry `MediaEntry` values, writing `media_refs` for the victim room/role with the attacker's control room as `scope_room_id`. `DefaultFilePullCoordinator.pullHotMedia` pulls hot refs across all subjects/scopes without checking the local account is ACTIVE in the row's scope room (or own-account), so a poisoned row mixes entitlements and causes repeated pull attempts.
4. This satisfies the threat model (§C.9) assumption of compromised admins: admin authority is supposed to be confined to their own space. The schema keeps `scope_room_id` only as a column, not identity.

**General fix:**
- **Fold authority-shape checks:** ignore `SpaceRoomMetadataSet` when `event.roomId` is not linked to the space; reject `RoleCreated`/`RoleMetadataSet` for roles outside the space's own role set (default role derived from this space).
- **Scope-aware schema/store:** include `scope_room_id` in `metadata_entries`/`media_refs` primary keys and in all `select*`/`delete*` queries via new `.sqm` migration, or encode the space/control room in the subject id (e.g. `SpaceRole(spaceId, roleId)`).
- **Entitlement filter:** have `MetadataReader.hotMedia` / `FilePullCoordinator.pullHotMedia` filter to scope rooms where the local account is ACTIVE (or own-account media), and have `DefaultFileRequestSource` verify the scope room is a real control room/GLOBAL.
- Add cross-space collision tests: two control rooms writing metadata for the same room/role id keep both intact; no cross-space media entitlement appears.

### H2. A refused, void, or orphan `MemberJoin` counts as outstanding forever and blocks fresh offers/joins

**Sources:** Code Review W3.

**Locations:**
- `core/.../orchestrator/space/OutstandingJoin.kt:15-28`
- `core/.../orchestrator/runtime/space/DefaultSpaceService.kt:470-490` — `acceptOffer` returns `Published` without writing when an outstanding join exists.
- `core/.../orchestrator/space/DefaultSpaceReconciler.kt:287-297, 307-333` — `joinHeldRoom`/`joinFromOffers` skip any room with `hasOutstandingJoin`; offer completion then dismisses it.

**Description:** `hasOutstandingJoin` returns true if any `MemberJoin` authored by the account is not an ancestor of the current `removalNodeId`. It does not check whether the join was applied by the fold, was ignored/void (closed join policy, withdrawn invite, concurrent close, ignored join leaves no removal row), or is still an orphan whose parents never arrived. Consequences:
- `acceptOffer` answers `Published` and writes nothing for a fresh valid offer.
- `joinFromOffers` treats the room as handled and dismisses the offer (`complete` stays true), deleting the only copy of room parents.
- `joinHeldRoom` returns early, so a reopened open room or fresh invite cannot write a new join from the joiner's device; recovery depends on an admin reconciler `MemberAdd`.

**Why it matters:** The design promises a fresh offer/invite recovers from a stale template (§C.8), but implementation rejects it and can dismiss the last copy of the offer.

**General fix:** Distinguish applied joins from ignored/orphan joins instead of "exists after last removal". For example:
- Consider only joins with complete/folded ancestry outstanding; track join node id/parent set with the offer and allow a new join when parents differ.
- Include bounded retry/expiry for orphan joins.
- Never let `joinFromOffers` dismiss an offer whose join is still an orphan with unheld parents.
- Add tests for ignored/void/orphan join followed by a fresh offer/invite.

### H3. Two overlapping room models force five GUI merge sites and disagree on unlisted rooms

**Sources:** Pragmatic H1 + M8 (GUI merge/notification part).

**Locations:**
- Core DTO overlap: `RoomDetails` (`runtime/room/RoomServiceTypes.kt:19-30`) vs `SpaceRoomView` (`runtime/space/SpaceServiceTypes.kt:54-66`); populated in `DefaultSpaceService.detailsOf` (`runtime/space/DefaultSpaceService.kt:130-161`, `defaultRoleBits` at 142, `archived = view.room.settings.archived` at 143).
- GUI merge sites:
  - `SpacesController.kt:124-181` — calls `runtime.rooms.room(view.roomId)` + `readPreview` per room, rebuilds full list on every `previewTick`; passes `archived = view.archived || details.archived` (guessing from line 176).
  - `MainShell.kt:264-293` — composes `spaceRooms`, `allItems`, selected room/space, access from two streams.
  - `MessageNotifier.kt:67-90` — rebuilds own `spaceRooms`/title maps; `audible` checks `rooms.value` only for `UNSUPPORTED` (74); no equivalent handling for a room claiming a space whose control room is not committed (`isStandalone` returns false in `DefaultRoomService.kt:102-105`), so it can notify with blank title/no space suffix.
  - `TaskbarBadgeController.kt:16-17,36` — separate merge of `items` + `spaces`.
  - `ShellSelection.kt:14-26` + `SpacePane.kt` — consume merged `SpaceRoomItem`.
- Dead field: `SpaceRoomView.defaultRoleBits` populated at `DefaultSpaceService.kt:142` but only asserted in test (`DefaultSpaceServiceTest.kt:1259`).
- Doc/code drift: `SpaceRoomView.archived` KDoc says own or space archive (`SpaceServiceTypes.kt:62-63`), core sets only room setting; GUI repairs with `|| details.archived`.
- Root design choice: `docs/modules/gui-api.md` I17 ("`RoomService.rooms` keeps standalone rooms only; a space room is listed only where member is ACTIVE in it") forces every consumer to know the merge rule.

**General fix:**
- Expose one room view/catalog at core→GUI boundary: extend `RoomDetails`/`RoomService.rooms` with `spaceId`, effective `archived`, `spaceName`/projection, or provide one `RoomCatalog`/`RoomSummary` query for standalone+linked rooms with scope. `SpaceService` returns only space policy/members/roles and room ids/metadata.
- Alternatively, expose one derived `RoomListItem` stream/controller in GUI and have `MainShell`, `MessageNotifier`, `TaskbarBadgeController`, `ShellSelection` consume that single stream.
- Compute effective `archived` in core; delete dead `defaultRoleBits`.
- Update `docs/modules/gui-api.md` I17 decision if API shape changes.
- Notifications should consult the unified catalog (never notify for unlisted/broken-link/control rooms with empty titles).

### H4. Room capabilities and action permissions are scattered special cases; control-room typing still passes and membership mutators bypass space policy

**Sources:** Pragmatic H2 + M7; connected to Pragmatic L6 / H1.

**Locations:**
- `DefaultMessagingService.kt:245-268` — `setTyping` uses `canWrite` (ACTIVE + `WRITE` only; no control-room/content check); `isControlRoom` helper at 267-268.
- `DefaultMessagingService.kt:298-307` — `onTypingIndicatorReceived` checks ACTIVE + `WRITE` only.
- `DefaultMessagingService.kt:341-380` — `sendMessage` has three separate refusal blocks (ACTIVE, `WRITE`, control room).
- `DefaultMessagingService.kt:636-675` — `react`/`pin` use `markRefusal` with `isControlRoom` at 672.
- `RoomFold.kt:656-662` — `effectiveBits` gives admins/owner all `GRANTABLE_BITS`; control room archive masks nothing; control room gets content bits, hence separate call-site checks.
- `DefaultCallService.kt:842-843` — `holdsCalls` special-cases linked `TEXT_CHANNEL` via `spaceViews.isLinked`.
- `DefaultRoomService.kt:91-105` — `isStandalone` combines `spaceViews.control` + `isLinked`; `190-193` `leaveRoom` calls `isLinked`; `140-187` `addMember`/`removeMember`/`grantAdmin`/`revokeAdmin` do NOT check the link rule/control room (only `leaveRoom` refuses linked rooms with `SpaceRoom`).
- `SpaceViewReader.kt:42-46` — `isLinked` builds full `ControlView` + room members per call.
- GUI hides room-member actions for space rooms, masking the API inconsistency.

**Description:** "A control room carries no content" and "a linked text room holds no calls" are expressed by ad-hoc checks at call sites instead of one capability/permission model. Because the fold grants content bits to owner/admins in control rooms, `sendMessage` needs an explicit check, `markRefusal` copies it, but `setTyping`/`canWrite` and the receiver check forgot it — owner/admin can broadcast/accept typing in a control room. Similarly `RoomService` membership mutators can write events on linked/control rooms contrary to R9/space policy; GUI hiding prevents exposure but public API is inconsistent. Future room types/bits can easily miss one check.

**General fix:**
- Model room capabilities once, e.g. `RoomCapabilities`/`RoomPolicy` derived from `Room` + link rule: `hasContent`, `holdsCalls`, `isControl`, `isLinked`, `effectiveAccess(member)`.
- Prefer fixing the content rule in the fold: `effectiveBits` for `SPACE_CONTROL` should exclude content bits (only `READ`), while `effectiveAdmin` still governs structural control-room events. Then ACTIVE + bit checks naturally refuse send/react/pin/typing for everyone including admins.
- Provide one `contentRefusal(roomId, bit): SendRefusal?` used by `sendMessage`, `react`, `pin`, `setTyping`, and receiver-side typing drop.
- Use one policy guard across all `RoomService` membership mutators and route space-room member operations through space-policy/reconciler paths; add tests for linked-room `addMember`/`removeMember`/`grantAdmin`/`revokeAdmin` matching `leaveRoom`.
- Tests: control-room typing/send/react/pin for owner/admin/member; receiver drop.

### H5. `DefaultRoomHistoryPush` re-implements fold membership semantics and rescans every room event

**Sources:** Pragmatic H3; Code Review I6 (history push performance).

**Locations:**
- `core/.../sync/DefaultRoomHistoryPush.kt:74-99` — `onMemberAdded` loads/decodes whole room before checking pusher.
- `DefaultRoomHistoryPush.kt:112-153` — `traceMembership` replays raw `RoomEventPayload` to compute activator/authorisers/last removal.
- `DefaultRoomHistoryPush.kt:156-166` — `closureOf` re-implements ancestry closure via `StoredMessage.payload.prevIds`.
- Fold rules being duplicated/drifted:
  - `RoomFold.kt:324-338` ignores invites when target is ACTIVE/BANNED/non-member; `DefaultRoomHistoryPush.kt:132-133` unconditionally records `MemberInvite` author even if target already ACTIVE/BANNED.
  - `DefaultRoomHistoryPush.kt:144-150` `MemberRemove`/`MemberBan` handling is simplified and does not model `INVITED` withdrawal, `MemberUnban`, or invite invalidation exactly like the fold.
- Performance: `DefaultRoomHistoryPush.kt:74-99,112-153` decodes every room event for every `MemberAdded` on every device (before `isPusher` rejects non-pushers).

**Description:** The fold already knows who became ACTIVE and why; sync layer replays raw events with a second membership-rule implementation. This duplicates domain logic, risks wrong-pusher cases on stale inviter sets/ban/unban/invite-while-active, and is expensive (scales with events per member addition). The doc's claim "the fold keeps neither" (`DefaultRoomHistoryPush.kt:33-36`) is a design choice that forces duplication and should be reconsidered.

**General fix:** Have the fold output a small `MembershipProvision` (activator node, authoriser account(s), last removal node) per member whose status changed, and put it on `RoomStateChange.MemberAdded`/projector map. Only authorizing account's device should push. While migrating, refactor `traceMembership` to use a shared pure helper or document/test mirror; fix invite-while-active and ban/unban drift. Reuse existing graph closure helpers instead of private `closureOf`.

### H6. `SpaceService` duplicates `RoomService` plumbing and adds three redundant `Create*Result` wrappers

**Sources:** Pragmatic H4.

**Locations:**
- `core/.../runtime/space/SpaceServiceTypes.kt:79-104`: `SpaceEventOutcome`, `CreateSpaceResult`, `CreateRoleResult`, `CreateSpaceRoomResult`.
- `core/.../runtime/space/DefaultSpaceService.kt`:
  - `Gate`/`authorize`/`act`/`actWriting` at 576-631.
  - `createRoom` at 204-224 bypasses `act`, duplicates `authorize` + `FrontierUnavailable`.
  - `createSpace` at 181-202 and `createRole` at 333-347 manually map refusals to separate wrappers.
  - `shareOffer` at 426-433 re-reads `views.control(spaceId) ?: gate.control` after just authorizing with no write in between.
  - `createLinkedRoom` catches its own `FrontierUnavailable` separately (219-223).
- `core/.../runtime/room/DefaultRoomService.kt:205-240` duplicates same authorization/`DagException.FrontierUnavailable` pattern.
- GUI: `composeApp/.../gui/copy/RefusalText.kt:80-110,131-154` maps overlapping `RoomEventRefusal`/`SpaceEventRefusal`; `SpacesController.kt:185-218,289-305` repeats three near-identical `when` blocks for create results.

**General fix:**
- Replace three create result types with one generic public result, e.g. `SpaceResult<out T>` / `Outcome<Created(value)>` (or reuse `SpaceEventOutcome` with payload), removing duplicate vocab and three GUI switch blocks; keep `RefusalText` mapping centralized.
- Generalize `DefaultSpaceService.act` into result-returning helper (`actResult<Result>(...)`) so `authorize` + `FrontierUnavailable` + refresh + outcome mapping exist once for createRoom/createSpace/createRole and `createLinkedRoom`.
- Remove redundant control re-read in `shareOffer`.

---

## 4. Medium

### M1. Room archive policy is implemented in several layers and drifted; archived-space GUI contradicts design

**Sources:** Pragmatic M5; Code Review I4.

**Locations:**
- `RoomFold.effectiveBits` masks content bits on archived ordinary rooms (`RoomFold.kt:656-662`).
- GUI `RoomAccess` re-masks again (`composeApp/.../gui/state/RoomAccess.kt:20-24`).
- `SpacesController.kt:176` passes `archived = view.archived || details.archived`; `SpaceRoomView.archived` KDoc says own or space archive (`SpaceServiceTypes.kt:62-63`), core sets only own setting (`DefaultSpaceService.kt:143`).
- `DefaultMessagingService` send/react/pin inspect only `own.accessBits` (`DefaultMessagingService.kt:357,672`); space archive reaches room settings only after reconciler pass.
- GUI archived-space gate: `SpacesController.kt:70-72` (`canInvite` includes `!details.archived`); `ShellOverlays.kt:170-189`, `SpaceProfileModal.kt:154-161`, `SpacePane.kt:200-219` hide manage when archived; contrast `docs/modules/spaces/spaces.md:542-546` ("Structural management stays live ... admins can still invite readers, kick, ban and edit, owner can still hand over") and `docs/modules/gui/04-screens.md:270-274`.

**General fix:** Choose one owner of effective archive: either expose effective bits/access from core that include space archive from control view, or make `SpaceRoomView.archived` effective in core and have GUI compute `RoomAccess.from(bits, archived)` once (remove double masking and compensating OR). Decide archived-space management rule and align GUI, GUI docs, service, and `spaces.md` C.6 (order/masking policy should not be duplicated). Consider making space archive take effect synchronously enough for core checks, or explicitly document the reconciler window.

### M2. Access-bit model is inconsistent: duplicated constants, GUI-only See gate, create-dialog drift, and `AccessBits.of` truncates >7 bits

**Sources:** Pragmatic M1 (constants) + L2 (See gate) + M4 (codec); Code Review I8 (create dialog).

**Locations:**
- Duplicated `GRANTABLE_BITS`/dependent sets:
  - `core/.../fold/room/RoomFold.kt:30`
  - `core/.../orchestrator/space/SpaceDesiredState.kt:17`
  - `composeApp/.../gui/state/SpaceDraft.kt:15` (`SEE_DEPENDENT`)
  - `CreateSpaceRoomDialog.kt:66-67` (hard-coded removal of `REACT`/`PIN` for voice rooms)
- See gate only in GUI: `SpaceDraft.kt:21-25,78-92` clears `WRITE/REACT/PIN` when `READ` off; `SpaceDesiredState.desiredRoom` (`SpaceDesiredState.kt:45-91`) just unions role bits; `RoomFold` accepts arbitrary `SetAccess`/`SpaceRoomAccessSet`; docs `spaces.md` C.7/C2 as-built only says union, no deny/ordering/See-gate.
- Create dialog inconsistency: `CreateSpaceRoomDialog.kt:66-71,111-124` turning `READ` off leaves `WRITE`/`REACT`/`PIN` checked; creates room whose default role holds bits while not seeing it (voice rooms `bits - REACT - PIN` can still leave `WRITE` without `READ`). Role editor clears dependent bits (`SpaceDraft.clearedWhereUnseen`); access matrix disables them.
- Codec: `AccessBits.kt:44-46` `of(bits)` returns one byte only (`maskOf(bits).toByte()`); `ProtocolTypes.kt:54-66` `mask` is `Int` (`1 shl index`); `ByteReaderWriter.kt:281` `MAX_ACCESS_BIT_BYTES = 32`; `docs/modules/spaces/spaces.md` R15 says new bit added by next index and unknown bits kept; storage uses `Int` masks (`RoomRepository.kt:272,286,287`, `SpaceRepository.kt:105`); `RoomRepository.accessBitOf` (`RoomRepository.kt:346`) throws on any unknown bit row.

**Description:** A modified client/API can create roles/default roles with bits without `READ`, and core grants them to anyone who reads via another role; GUI hides this. The GUI rule is sensible but undocumented/unenforced in core and duplicates bit dependency knowledge. Separately, encoder can never write bit beyond index 7 (`maskOf({index 8}) = 256 -> toByte() = 0`); multi-byte/unknown bits collapse; adding next R15 bit silently loses it on encode, storage `Int` masks break >31; throwing on unknown bit rows conflicts with "unknown bits kept".

**General fix:**
- Create one shared core `AccessBits`/grantable/dependent-bits concept, public if GUI needs it; use in fold, desired state, GUI draft, and create dialog.
- Decide and enforce See-gate policy in core (`RoomFold`/`SpaceDesiredState`, e.g. intersect role bits with READ presence per room) and document in `spaces.md`; at minimum clear dependent bits when READ toggled off in `CreateSpaceRoomDialog` (matching `SpaceDraft.withBit`) and/or refuse server-side.
- Implement `AccessBits.of` using `byteCount = maxIndex / 8 + 1` into a `ByteArray`; either widen storage/mask helpers to `Long`/array or document/test the practical limit. Add bit 8 and bit 200 encode/decode/re-encode tests; reconcile unknown-bit preservation vs throwing.

### M3. Metadata validation and budget logic duplicated three ways

**Sources:** Pragmatic M2.

**Locations:**
- `DefaultSpaceService.metadataRefusal` (`runtime/space/DefaultSpaceService.kt:395-403`) + `nameProblem` (405-406).
- `DefaultAccountService.validateText` (`runtime/account/DefaultAccountService.kt:189-197`).
- `RoomEventProjector.metadataReplacement` (`fold/room/RoomEventProjector.kt:806-820`).
- `DefaultGlobalEventProjector.accountMetadataOf` (`fold/global/GlobalEventProjector.kt:661-676`).
- `RoomFold.entriesHaveShapeProblems`/`hasShapeProblems` (`fold/room/RoomFold.kt:758-762`).

**Description:** "Check shape, name separately, exclude name from budget, admit within budget, refuse if any field dropped" has slightly different null/name semantics in each writer. Shape check is reused but surrounding name-first+budget rules are copied; fold applies same rules on commit.

**General fix:** Add one metadata-validation/budget helper (e.g. `validateTextDiff(entries, requireName, allowNullValues)` returning typed problem and `commitEntries(name, others, budget)`); have both services and both projectors call it; keep fold shape check authoritative but share rule functions.

### M4. Room-creation/genesis policy duplicated between desired state and imperative creation

**Sources:** Pragmatic M1 (room-creation half).

**Locations:**
- `SpaceDesiredState.desiredRoom` (`orchestrator/space/SpaceDesiredState.kt:45-91`) computes member status/admin/extra bits, `defaultBits`, `joinPolicy`, `archived`.
- `DefaultSpaceService.createLinkedRoom` (`runtime/space/DefaultSpaceService.kt:232-268`) recomputes `genesisMembers`, `bans`, `defaultBits`, `joinPolicy`, `archived` manually (236-249), plus extra `MemberAdd`s (261) and `MemberBan`s (264) despite comment at 57-58 saying only genesis/access/link written here.
- `DefaultRoomService.createRoom` (`runtime/room/DefaultRoomService.kt:125-138`) has another genesis construction path.

**Description:** Genesis for a new space room does not simply come from desired-state rules. `genesisMembers` includes only owner/author/admins (plus everyone if default role reads), so non-admin members who read only via custom role are not in genesis and are added later by reconciler. Settings/bans formulas agree today but must be kept in sync by hand. Duplicates declarative and imperative rules.

**General fix:** Extract shared `AccessBits.grantable`/`RoomAccessBits` (ties = also two options). Make `createLinkedRoom` ask `SpaceDesiredState` for initial member set/settings/bans: split `desiredRoom` into a pure part taking a `RoomId`-agnostic room access input (or compute desired state for virtual room) and reuse. Consider shared `RoomCreation`/`RoomGenesisDraft` factory for both `DefaultRoomService` and `DefaultSpaceService`. Test freshly created room genesis equals desired state.

### M5. Repeated control/link reads, N+1 space queries, and GUI/room scan rebuilds

**Sources:** Pragmatic M6 + L4; Code Review I6 (excluding history push, merged in H5); Pragmatic M8 (rebuild loop).

**Locations:**
- `SpaceViewReader.kt:19-29` — `control` reads room, members, full catalog, computes `defaultRoleId` via suspend crypto hash every call; `42-46` `isLinked` reloads `control(spaceId)` + full room member rows and calls `linkedRooms` on a one-element list.
- `DefaultRoomService.kt:91-105` — `refreshRooms` calls `isStandalone` per chat room; `isStandalone` calls `control(spaceId)` then `isLinked` which calls `control(spaceId)` again => O(M²) DB reads per space; also `roomOf` per room in `RoomEventProjector.kt:296-300` despite `controlRoomIds()` existing.
- `DefaultCallService.kt:842-843` — `holdsCalls` hits `isLinked` on join/presence paths.
- `DefaultSpaceService.kt:117-175` — `refreshSpaces` sequential per-room/per-role `metadata.entriesOf` + per-offer `hasJoined` queries (conflated worker fixed race, not read fan-out); `detailsOf` at 130-161 reads room metadata + every linked room's members each refresh.
- `RoomEventProjector.kt:763-800` `spaceCommit` rebuilds metadata replacements for every linked room/role on every control commit even when unchanged.
- `SpacesController.kt:124-181` full `buildItems` rebuild per `previewTick` (per incoming message; `collectLatest` prevents queued rebuilds but not full rebuild).
- `DefaultRoomHistoryPush.kt:74-99,112-153` full-room event decode per `MemberAdded` (also in H5).

**General fix:**
- Give `SpaceViewReader` an overload `isLinked(control: ControlView, room: Room)` and cache/load control view once; `DefaultRoomService.isStandalone` should load control once, not twice.
- Cache/compute `defaultRoleId` once per space (pure map or store in `ControlView`) instead of re-hashing per read.
- Build one `RoomLinkIndex`/`linkedRooms` set per refresh or projector change (one control read + one `roomsOfSpace` query), consumed by room/call/messaging capability checks rather than repeated `linkedRooms` scans.
- Batch `metadata_entries` reads per subject; only replace changed metadata on commit; batch offer `hasJoined`; query control room ids directly instead of per-room `roomOf`.
- Refresh `SpacesController` only changed rooms or reuse `RoomsController.roomListItem`/`readPreview` over a combined room flow.
- Add read-count guard/unit test around `isStandalone`/`refreshRooms`.

### M6. Input-boundary validation/hardening gaps: `appendJoin` accepts GLOBAL/arbitrary rooms, offers unvalidated, forged causes mint permanent sync rows

**Sources:** Code Review I3 + I1.

**Locations:**
- `DefaultDagEngine.kt:274-291` `appendJoin` stores verified `MemberJoin` without structural/derivation checks or rejecting `RoomId.GLOBAL`.
- `DefaultSpaceService.kt:470-487`; `DefaultSpaceOfferInbox.kt:67-89` offer intake filters only already-ACTIVE spaces/rooms; on acceptance `publishControlJoin` writes the join and broadcasts to attacker-chosen candidates (at GLOBAL `broadcast` fans out to all active GLOBAL members if local GLOBAL row not ACTIVE).
- `DefaultSpaceReconciler.kt:188-208` `requestCause` files pending sync row for unauthenticated `cause` from any room admin; each forged random id creates pending row + unretryable schedule (no pruning; TODO in docs/modules/room events §6); rogue room admin can grow `pending_syncs`/`sync_attempts` and retry traffic. §C.9 treats DoS out of scope => robustness.
- Fold ignores/rejects crafted events later, but node/causal holds/outbound traffic already created.

**General fix:**
- Reject `RoomId.GLOBAL` and non-space/arbitrary room ids in `DefaultDagEngine.appendJoin`; require room-scoped non-GLOBAL room for `MemberJoin`; in `acceptOffer`/`receive` require `spaceId != GLOBAL` and (when known) `SPACE_CONTROL`; cap/validate offer candidates before broadcasting.
- For causes: only file sync row if cause can plausibly be a node of the control room's DAG (or is referenced by another member/frontier), or cap pending sync rows/attempts and prune unresolved pending syncs after bounded attempts.

### M7. `space_former_owners` link exemption is permanent, not "pending handover"

**Sources:** Code Review I2.

**Locations:** `orchestrator/space/SpaceDesiredState.kt:25-33`; `fold/room/RoomFold.kt:288-301`; `store/SpaceRepository.kt:100,128`.

**Description:** Link rule accepts `roomOwner in control.catalog.formerOwners` forever. Design says room owned by predecessor counts as linked until pending handover completes; §C.9 claims "a room counts as linked only while the space owner owns it". Former owner whose device is lost/compromised can keep room linked/controlled indefinitely (owner slot is irrevocable and admins cannot remove/demote). The pending-handover exception is needed for honest handover but unbounded exception is enduring bypass.

**General fix:** Bound exception (e.g. only while current room admins still include space owner or fold can prove handover pending); otherwise state and test permanent residual explicitly, and consider surfacing such rooms as standalone/unlinked after handover settles.

### M8. GUI duplication: dialog chrome, metadata/access constants, profile layout; profile temp files leak

**Sources:** Pragmatic M9; Code Review I9.

**Locations:**
- Duplicated dialog skeleton (`ScrimOverlay` + `YapDialogCard` + header/close + footer cancel/create): `CreateSpaceDialog.kt:42-95`, `CreateSpaceRoomDialog.kt:58-155`, `SpaceInviteDialog.kt:53-137`, existing `CreateRoomDialog.kt:56-...`.
- Duplicated `DESCRIPTION_KEY`/`NAME_KEY`: `SpaceDraft.kt:11-12`, `SpaceProfileModal.kt:56`, `SpaceRoles.kt:13-28`.
- `SpaceProfileModal.kt:75-170` duplicates banner/icon/ring layout constants from account profile components (`ProfileCard.kt:29-...` `ProfileBanner`) instead of generalized icon/banner component.
- `CreateSpaceRoomDialog.kt:80-130` re-declares bit toggles/options also in `RoleAccessMatrix.kt:35-50` (also see M2).
- Temp files: `ProfileImagePreparation.jvm.kt:39-48` writes temp file + registers `deleteOnExit()`, `ProfileEditorController.kt:126-138`; cancel/discard or replace leaves previous temp file until JVM exit (hygiene only, not data issue).

**General fix:** Add one `YapFormDialog`/header+footer helper or compose existing primitives; centralize metadata keys in one GUI/core constants object; generalize `ProfileBanner` to accept arbitrary icon slot (account avatar or space icon); reuse role access-matrix toggle definitions. Clean up temp files on discard/replace or use per-session temp directory cleaned on controller dispose.

### M9. Dead code, test-only production APIs, duplicate join publishing and divergent candidate computation

**Sources:** Pragmatic M10 + M11.

**Locations:**
- `SpaceRepository.spacesLinking` (`store/SpaceRepository.kt:61,136-139`; `Space.sq:116-117`) — only fakes/tests.
- `SpaceRepository.deleteOffersOf` (`SpaceRepository.kt:74,169-171`; `Space.sq:133-134`) — only tests.
- `SpaceRoomView.defaultRoleBits` (`SpaceServiceTypes.kt:61`; populated `DefaultSpaceService.kt:142`) — only test assertion.
- `RoomRepository.boundariesOf` (`RoomRepository.kt:132,303-307`; `Room.sq:156`) — tests/fixtures only.
- `DefaultSpaceReconciler.hasOutstandingJoin` forwarding wrapper (`DefaultSpaceReconciler.kt:346-347`).
- `DefaultSpaceService.shareOffer` redundant `views.control(spaceId) ?: gate.control` (`DefaultSpaceService.kt:431`).
- `RoomEventProjector.publishMemberJoin` (`RoomEventProjector.kt:387-395`) and `publishControlJoin` (397-406) identical except `SpaceId.roomId` wrapping.
- `DefaultSpaceReconciler.joinHeldRoom` candidates = `offer.candidates + view.members(ACTIVE)` (294-296); `joinFromOffers` candidates = `offer.candidates - local` (329) — two join paths compute candidates differently.

**General fix:** Delete unused queries/fields/methods or add real caller (move test-only queries to fixtures/explicitly limit); remove forwarding wrapper and redundant re-read; collapse `publishControlJoin` into `publishMemberJoin(spaceId.roomId, ...)`; extract one `joinCandidates(offer, roomView)` helper used by both join paths. Respect existing "Unused Code Is Debt" standard.

### M10. Documentation, contract drift, decode bounds, and unfinished C3 surface nits

**Sources:** Code Review I5 + I10; Pragmatic L1 (stale comments).

**Locations:**
- `docs/modules/room events.md:428-431` says null genesis `spaceId` preserves local value; `Room.sq:123-132` `updateRoomFromFold` always sets `space_id = :spaceId`; `RoomRepository.kt:268-277`; `RoomEventProjector.kt:688`. Today no local writer sets it (migration 4 sets NULL), so harmless but docs/code disagree.
- Stale comments/docs: `RoomEventProjector.kt:180-181` says nobody pushes history / parents asked at once; `DefaultSyncCoordinator.kt:266-274` "at once" but callers pass grace; `DefaultSpaceService.kt:57-58` says only genesis/access/link written but createLinkedRoom also writes MemberAdds/Bans; `docs/modules/spaces/spaces.md:606-610` join gap backup (see C1); `SpaceRoomView.archived` KDoc (see M1/H3).
- `docs/modules/spaces/spaces.md:975` says authorized narrowing-intent event recorded even when no-op; `RoomFold.kt:269` (`onMemberRemove`) and `:363` (`onMemberBan`) do this for self-leaves of never-members and bans of non-members, letting self-leave void a concurrent admin add/invite (bounded by admin retry). Document accepted consequence or restrict recording to applied changes.
- `RoomEventPayload.kt:506,649` (`SettingSet`/`SpaceRoomSettingSet`) reads `value` with unbounded `readNullableString()` while key is bounded; frame budget bounds it, but codec decode bounds inconsistent with other payloads.
- `SpaceService` exposes archive, join-policy, kick/ban/unban, withdraw-invite, admin grant/revoke, leave-with-successor not wired into GUI yet (C3 scope, `docs/modules/gui/04-screens.md`/plan C3). Not strictly dead code, but public surface wider than shipped GUI; keep C3 pointer/documentation close.

**General fix:** Implement `space_id = COALESCE(:spaceId, space_id)` if local value ever meaningful, or fix doc to say genesis is sole source written verbatim. Update stale comments/docs in same change as code fixes (prefer one comment near unified path). Decide/document no-op narrowing behavior or restrict. Bound setting `value` decode consistently with key/frame limits. Keep C3-gap documented or trim public surface until wired.

---

## 5. Low

### L1. Logging vocabulary and `RoomAccess.READ_ONLY` naming

**Sources:** Pragmatic L5 + L6.

- `DefaultSpaceService.start` logs refresh failures under `LogEvent.SPACE_RECONCILED` (`DefaultSpaceService.kt:88-96`), and `reconcile` uses same event (634-640); invite/history push semantics not reflected in event names. Minor observability/DX: add distinct event or reuse appropriate.
- `RoomAccess.READ_ONLY` has `archived = false` (`RoomAccess.kt:16`); callers use as fallback when no room selected (`MainShell.kt:290-293`). Not a bug, but name suggests archived meaningful; easy to misread. More substantive masking issue in H3/M1.

### L2. `RoomEventProjector` publish surface mirrors every wire kind (optional)

**Sources:** Pragmatic L3.

- `RoomEventProjector.kt:151-221` declares ~20 publish methods; implementations 435-499 mostly one-line `publishEvent(...)` wrappers (role kinds 456-481, space kinds 435-454, member kinds 332-381). `publishEvent`/`publishNode` centralization is good, but interface nearly 1:1 mirrors `RoomEventPayload`; `NoopRoomEventProjector` grew many methods.
- Optional: keep typed methods with side effects (courtesy push, media push, cause), consider generic `publishSpaceEvent(spaceId, event)` for pure control-room role/space events or group role methods behind `publishRole(event)`. Low priority; explicit methods may be preferred by standards.

---

## 6. Consolidated Priority Plan

1. **Fix C1 + H2 together (join lifecycle).** Route local `MemberJoin` through the general ingest/orphan sync path so gap rows exist; derive "outstanding join" from applied/complete fold state and stop dismissing orphan offers. Delete dead `firstAttemptAt`/stale comments. Add offline-inviter and stale-join recovery tests.
2. **Fix H1 (scope-aware metadata/media identity).** Make `metadata_entries`/`media_refs` identity include `scope_room_id` (migration + queries), enforce room-link/role-set authority in `RoomFold`, filter hot-media pulls by local entitlement, add cross-space collision tests.
3. **Fix H3 + H4 + M1 + M2 together (unified room/access model).** One room catalog/view (standalone+space) consumed by all GUI and notification paths; one `RoomCapabilities`/policy helper (including control-room content bits in fold, membership mutation guards, effective archive owner); one core access-bit constant/See-gate policy and correct `AccessBits.of` encoder. This eliminates five merge sites, double control reads, control-room typing bug, archive/access drift, and bit-rule duplication.
4. **Fix H5 + M5 (fold provenance and read fan-out).** Fold emits membership provenance consumed by `RoomHistoryPush` instead of replaying events; cache `ControlView`/link index/defaultRoleId, batch metadata queries, avoid per-message full list rebuilds.
5. **Fix H6 + M3 + M4 + M9 + M10 (collapse wrappers/duplicates/dead surfaces/docs).** Generic create outcome + shared auth pipeline; shared metadata validation/budget helper; genesis from desired-state; delete dead repo methods/field/wrapper/duplicate publish; reconcile stale comments/docs and decode bounds.
6. **Then hardening/cleanup:** M6 input validation/forged causes, M7 former-owner exception, M8 GUI component/temp-file cleanup, L1/L2 cosmetic.

## 7. Reconciliation Notes

- Both reports independently identified the missing local-join pending-sync backup (Pragmatic C1 = Code W2). Merged into C1 with the pragmatic details on dead `firstAttemptAt`/comments.
- Pragmatic M3 (role metadata not scoped) is a subset of Code W1; expanded into H1 with the room/role authority-shape and media-ref security analysis, and absorbed hot-media entitlement (Code I7).
- Pragmatic H3 and Code I6 (history push performance) merged into H5; remaining N+1 findings (Code I6) merged with Pragmatic M6/L4 into M5.
- Pragmatic M8 was split between H3 (merge/notification inconsistency) and M5 (per-message rebuild cost).
- Pragmatic M5 (archive masking) merged with Code I4 (archived-space GUI gate) into M1.
- Pragmatic M1 (bit constants + room-creation policy) split: bit/See-gate/encoder issues merged with Code I8 into M2; room genesis duplication became M4.
- Pragmatic M7 (RoomService guard inconsistency) merged into H4 as the same capability/policy root cause.
- Pragmatic M10/M11 merged into M9; Pragmatic L1 and Code I5/I10 merged into M10; Pragmatic L3/L5/L6 kept as low-severity L1/L2.
- Code-only new findings retained: W1 security scope (expanded), W3 stale outstanding join (H2), I1 forged causes + I3 GLOBAL/offer validation (M6), I2 permanent former-owner (M7), I7 hot media (H1), I5 space_id drift (M10), I4 archived GUI (M1), I9 temp files (M8).
- Prior-report fixes confirmed in the current tree by the independent review: synchronous offer intake, bounded stale-cause wait, partial-catalog offer dismissal, per-boundary-node render CTE, ACTIVE+WRITE send gate, link-rule reads in leave/list/call gating, offer inbox caps, genesis ban bound, tracked wakeup job, single-transaction fold commit, conflated refresh worker, control-room content refusal.

**Source reports retained (all in `docs/history/spaces/review/`):**
- [reconciled review](spaces-review-reconciled.md) — this document, the first thing to read
- [pragmatic review](pragmatic-review.md) — full pragmatic analysis (duplication, wrappers, special cases)
- [code review report](code-review-report.md) — full independent code review (quality, security, performance, structured result)

No information from either source report was dropped; where findings overlapped or shared a root cause, this document merges them under one consolidated item while retaining the source IDs and all distinct locations/details. No code was modified.
