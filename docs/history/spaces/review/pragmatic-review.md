# Pragmatic Review — Spaces Implementation (post-cleanup re-review)

**Date:** 2026-12-16  
**Repository:** `C:\prog\git\YapYap` (branch `spaces`, HEAD `70edf72e "spaces gui and cleanup"`)  
**Scope:** Spaces implementation in `core` and `composeApp`, plus adjacent/similar paths (room/account services, metadata stores, GUI dialogs/pickers).  
**Analysis only.** No source, test, or configuration was modified. This report is the deliverable.

**Inputs read:**
- Project scale: `.maister/docs/project/vision.md` (pre-release v0.0.6, 20–40-person trusted network), `.maister/docs/standards/global/minimal-implementation.md`.
- Design: `docs/modules/spaces/spaces.md`; GUI contract: `docs/modules/gui-api.md`.
- **Previous review:** `docs/history/spaces/review/pragmatic-review.md` (2026-12-15).
- **Cleanup/response notes:** `docs/history/spaces/review/cleanup.md` (agreed plan and "done" notes).
- Current source under `core/src/commonMain`, `composeApp/src/commonMain`.

---

## 1. Executive Summary

**Overall assessment: ⚠️ Over-Engineered (residual, materially reduced by cleanup).**

The first clean-up pass did real work, not just cosmetic edits: the three space create-result wrappers are now one `CreateResult<T>`, the room models were unified (`RoomDetails` now carries `spaceId` + effective `archived`; `SpaceRoomView` is only room id + control-room metadata), `RoomPolicy` + `SpaceViewReader.policyOf` replaced the scattered link checks, the fold now emits member admission provenance consumed by `DefaultRoomHistoryPush`, `joinRoom` restored the local-join gap-row backup, scoped metadata identity landed in `6.sqm`, and the archive/See-gate/logging decisions were recorded with rationale. Most prior findings are genuinely closed.

What remains is a smaller, more specific set of **"glued-on" paths and duplicate flows** — especially around joins, space-room reads, and service plumbing:

- **One special publish path still bypasses the general projector pattern.** `RoomEventProjector.publishMemberJoin` is the only publish method that does not go through `publishNode`; it stores a join without the inbound pipeline, and the required frontier-sync backup is bolted on **outside** the projector by the free function `SpaceJoins.joinRoom`. Three call sites compute candidates in two different ways, and two space classes still take a `SyncCoordinator` dependency solely for this. This is exactly a convention-only exception in a general module.
- **One prior finding was silently dropped.** The prior pragmatic review explicitly flagged the forwarding wrapper `DefaultSpaceReconciler.hasOutstandingJoin` twice (M10 and M11). `cleanup.md` never mentions it and the wrapper is still present at `DefaultSpaceReconciler.kt:340-341`.
- **Two prior findings were only half-addressed without saying so.** Cleanup says "one candidate rule" for joins, but `DefaultSpaceService.acceptOffer` still uses a different candidate formula; cleanup says "Not done: nothing" for H4 while the cross-service `RoomService` publish/outcome/refusal duplication it named is still there.
- **Two space-room read/composition paths remain.** `DefaultSpaceService.detailsOf` batches metadata with `entriesOfKind`, while `DefaultRoomService.detailsOf` still does one `SpaceRoomMetadata.of` metadata query per room inside `refreshRooms` (N+1), and `DefaultSpaceReconciler.start` still scans `allChatRoomIds()` + `roomOf` per room instead of using `controlRoomIds()`. Cleanup's "batches metadata reads in `detailsOf`" and "`controlRoomIds()` in the projector sweep" describe only half the code.
- **Adjacent duplicated flows remain:** image-change import/publish handling between `DefaultSpaceService.setSpaceMedia` and `DefaultAccountService.updateProfile` (including identical `refusalOf(ImageRefusal)` mappers), four layered authorization/result helpers inside `DefaultSpaceService`, duplicated "joined/outstanding join" queries between service and reconciler, and several near-identical GUI account multi-pickers and person rows.

**Counts for new/remaining issues in this review:**

| Severity | Count |
|---|---:|
| Critical | 0 |
| High | 1 |
| Medium | 5 |
| Low | 6 |

**Previous-finding reconciliation:**

| Status | Count |
|---|---:|
| Fully addressed (incl. documented residual decisions) | 16 |
| Partially addressed | 5 |
| Deliberate no-change, explained | 1 |
| **Silently omitted** | **1 (`DefaultSpaceReconciler.hasOutstandingJoin` wrapper)** |

---

## 2. Complexity Assessment

**Project scale (`.maister/docs/project/vision.md:5-18`):** pre-release v0.0.6, small trusted network of 20–40 people, no servers, every device runs the same Kotlin core. `.maister/docs/standards/global/minimal-implementation.md` explicitly says: "Create only methods, classes, and functions that will actually be called", "No Speculative Abstractions", "Unused Code Is Debt".

**Complexity indicators in the current tree:**
- The space feature remains large but the *centre* is appropriately simple: one room fold, pure `SpaceDesiredState`, one `RoomFoldStore` transaction, one `DefaultSpaceReconciler`, one derived GUI room list (`RoomsController.items`).
- The *periphery* still carries optional wrappers/parallel paths that cost more to learn than they return:
  - `DefaultSpaceService` has four nested auth/result helpers (`authorize`, `authorized`, `writing`, `act`, `actWriting` — five if `authorize` is counted) and two places that call `reconcile()` manually inside a body (`DefaultSpaceService.kt:302,477`).
  - `SpaceJoins.kt` is a bag of two free functions taking 4–7 dependencies, because the projector cannot call sync; callers must remember an external two-step protocol.
  - Space-room metadata/name reading is implemented twice (`DefaultSpaceService` with `entriesOfKind`, `DefaultRoomService` with per-room `SpaceRoomMetadata.of`) and control-room discovery/scans are still done per-room by `roomOf` in two places.

**Appropriateness judgement:** The booking model (spaces as control rooms, rooms as authority) is appropriate and the cleanup made the room/capability model match the 20–40-user project. The remaining complexity is concentrated in *one-off paths and half-finished generalizations*, not in the core design. Fixing the top three items below would bring the periphery in line with the project's minimal-implementation standard.

---

## 3. Previous Review vs Cleanup — Reconciliation

Sources: prior findings in `docs/history/spaces/review/pragmatic-review.md`; responses/decisions in `docs/history/spaces/review/cleanup.md`.

### 3.1 Fully addressed (with any residual explicitly explained)

| Prior item | Cleanup handling | Current-tree verification |
|---|---|---|
| **C1** Join-history gap-row backup | Decision 1: `joinRoom` in `SpaceJoins.kt` publishes `MemberJoin`, then calls `SyncCoordinator.requestFrontierSync`; `publishControlJoin` folded into `publishMemberJoin`; `firstAttemptAt` removed. Explicitly notes grace timing / two-device convergence tests are not added (follow-up gaps section explains why (b) is skipped). | `SpaceJoins.kt:22-33`; `RoomEventProjector.kt:390-406`; no `requestJoinSync`/`firstAttemptAt` callers left in orchestrator sync (`DefaultSyncCoordinator.kt:314` uses grace). Backup path exists. |
| **H1** Two overlapping room models / five GUI merge sites | Decision 4: `RoomDetails` gains `spaceId` + effective `archived`; `SpaceRoomView` reduced to id + metadata; `defaultRoleBits` deleted; GUI reads one `RoomsController.items` stream; `docs/modules/gui-api.md` updated for `rooms`/`spaces`. Residual: `RoomsController` still rebuilds per incoming message, explicitly called "the next step". | `RoomServiceTypes.kt:21-34`; `SpaceServiceTypes.kt:62-70`; `RoomsController.kt:102-156`; `TaskbarBadgeController.kt:15-23`; `MessageNotifier.kt:77-82` filters the unified list. |
| **H2** Room capabilities scattered (`isControlRoom`, `holdsCalls`, typing bug) | Decision 5: control-room folder gives `READ` only; one `contentRefusal(roomId, account, bit)`; `RoomPolicy` replaces link checks; all `RoomService` membership mutators refuse space rooms; tests added per cleanup. | `RoomFold.kt:695-704`; `DefaultMessagingService.kt:246,295,632-645`; `RoomPolicy.kt:14-21`; `DefaultRoomService.kt:160-237`. |
| **H3** `DefaultRoomHistoryPush` duplicated fold membership semantics | Decision 6: fold records `MemberAdmission`; `MemberAdded` carries `admission` + `previousRemovalNodeId`; history push uses them and SQL closure; `traceMembership`/private `closureOf` deleted. | `RoomFoldTypes.kt:59-64`; `RoomEventProjector.kt:88-93,823-827`; `DefaultRoomHistoryPush.kt:66-88` uses admission and `findAncestorClosure`. |
| **M1** Duplicated `GRANTABLE_BITS` / room-creation policy | Decision 9 + mechanical M4: `AccessBit.GRANTABLE` is one set; `desiredNewRoom` feeds `createLinkedRoom`; `DefaultRoomService.createRoom` not shared, explicitly explained ("does not fall out naturally"). | `SpaceDesiredState.kt:57-112`; `DefaultSpaceService.kt:279-286`; `SpaceDraft.kt:112`; `CreateSpaceRoomDialog.kt:100`; `SpaceDesiredState.kt:86,108`. |
| **M2** Metadata validation/budget duplicated 3 ways | Mechanical: `metadataTextProblem`/`admittedFields` in `orchestrator/metadata/MetadataText.kt`, used by space service, account service, both projectors. | `MetadataText.kt:19-39`; `DefaultSpaceService.kt:451-456`; `DefaultAccountService.kt:183-189`; `RoomEventProjector.kt:790-805`. |
| **M3** Role metadata subject not scoped | Decision 3: `6.sqm` adds `scope_room_id` to PKs of `metadata_entries`/`media_refs`; selects/deletes take scope. Explicit **"No fold change"** rationale recorded (scoped storage stops cross-space overwrites; a control room may only write rows under its own scope that nothing reads). | `6.sqm`; `MetadataRepository.kt:70-125`; `DefaultSpaceService.kt:177-204`. Rationale is explicit in cleanup. |
| **M4** `AccessBits.of` one byte | Decision 9: multi-byte `of` implemented; tests for bit 8/200 claimed; storage not widened and `RoomRepository.accessBitOf` kept as corrupt-data check, explicitly explained. | `AccessBits.kt:44-56` (`byteCount = maxIndex/8+1`, loop over bits); `AccessBits.kt:19-31`. |
| **M5** Archive masking duplicated / drift | Decision 8: effective `archived` in core `RoomDetails`; GUI masks once in `roomAccess`; archived-space Invite/Manage aligned with `spaces.md` §C.6; residual reconciler window documented in `spaces.md`, `gui-api.md`, KDoc. Double mask is explicitly explained as same rule, different consumers (fold vs GUI). | `DefaultRoomService.kt:138`; `RoomAccess.kt:22-26`; `RoomFold.kt:701-704`; `SpacesController.kt:67-68`, `SpaceProfileModal.kt:128-143`; cleanup decision 8. |
| **M7** `RoomService` membership ops bypass space policy | Decision 5: all four mutators + `leaveRoom` refuse linked/control rooms with `SpaceRoom`; tests per cleanup. | `DefaultRoomService.kt:160-237` all call `refuseUnknownOrSpaceRoom` / check `isSpaceRoom`. |
| **M8** GUI merge/notification/taskbar duplication + unlisted notification bug | Decision 4: unified list; notifier only notifies rooms in unified list; per-message preview rebuild residual explicitly noted as next step. | `MessageNotifier.kt:77-82`; `RoomsController.kt:123-130`; `SpacesController.kt:102-108` groups only. |
| **M9** GUI dialog/constants/banner/access duplication | Mechanical: `YapFormDialog`; `SpaceMetadataKeys`; `ProfileBanner` icon slot; `RoleAccessMatrix` columns reused; temp files removed via `ProfileEditorController.dispose`/`discardPreparedProfileImage`. Cleanup explains why core `MetadataBounds` is not reused ("the core's `MetadataBounds` is internal"). | `CreateSpaceDialog.kt:34-44`; `CreateSpaceRoomDialog.kt:63-71`; `SpaceInviteDialog.kt:62-70`; `SpaceMetadataKeys.kt`; `ManageSpaceDialog.kt:328-364`; `ProfileBanner`; `RoleAccessMatrix.kt:44-56`, `CreateSpaceRoomDialog.kt:25-26`. |
| **L1** Stale comments/docs | Mechanical: `room events.md` genesis `spaceId` fixed, setting values bounded; cleanup says other comments were already fixed by earlier decisions. `DefaultSpaceService` KDoc now mentions members/bans; `RoomEventProjector` join KDoc updated; `SpaceRoomView.archived` removed; `firstAttemptAt` gone. | `DefaultSpaceService.kt:68-75`; `RoomEventProjector.kt:188-194`; `spaces.md` §C.8 now matches `joinRoom`. |
| **L2** See gate GUI-only policy | Decision 9: **documented decision** — no See gate in core (membership is the gate); `spaces.md` §C.7 documents it as GUI UX rule; `AccessBit.GRANTABLE` shared. | `spaces.md:623-628`; `SpaceDraft.kt:92-114`. |
| **M? (Cleanup 10)** Handover / link rule / former owner | Decision 10: ownership-history link rule kept with written rationale; handover writes both tiers; folder change allows non-banned successor; handover ACK banner added; residual documented §C.9. | `SpaceDesiredState.kt:24-33`; `DefaultSpaceService.kt:556-599`; `RoomFold.kt:299-325`; `SpaceViewReader` unchanged link rule. |
| **M?** Forged causes (code-review I1) | Decision 11: `requestCause` deleted; stale-cause wait capped; sync rows only from joins/ping frontiers. | No `requestCause` in current tree; `DefaultSpaceReconciler.kt:161-198` only reads `causeFirstMissing` and does not file sync rows. |
| **L5** Logging vocabulary | Mechanical: `SPACE_REFRESH_FAILED` added and used by `DefaultSpaceService.start`. | `LoggingTypes.kt:133`; `DefaultSpaceService.kt:125`. |
| **L6** `RoomAccess.READ_ONLY` naming | Decision 8/mechanical: renamed `NONE_SELECTED`. | `RoomAccess.kt:18`. |

### 3.2 Partially addressed

| Prior item | Cleanup says | What remains in the tree |
|---|---|---|
| **H4** `SpaceService` duplicates `RoomService` plumbing / wrappers | Decision 7: generic `CreateResult`, shared `authorized`/`writing`/`act` helper, GUI `create` helper, no re-read; ends with **"Not done: nothing."** | Space-internal wrappers were collapsed, and the GUI's three `when` blocks are gone. But the cross-service half it named is unchanged: `DefaultRoomService.publish` (`DefaultRoomService.kt:255-268`) still duplicates the `DagException.FrontierUnavailable` handling/logging of `DefaultSpaceService.writing` (`703-711`); `RoomEventOutcome` (`RoomServiceTypes.kt:60-66`) and `SpaceEventOutcome` (`SpaceServiceTypes.kt:84-90`) are identical shapes; `RefusalText.roomEvent`/`RefusalText.space` (`RefusalText.kt:77-112`) still duplicate mappings for `NotAdmin`/`NotMember`/`OwnerIrrevocable`/`InvalidSuccessor`/`RoomNotFound`/`UnknownAccount` vs `UnknownMember`. Cleanup does not mention leaving this half. |
| **M6** Repeated reads / link checks / read-count guard | Mechanical: "core part done: `defaultRoleId` hashed once per space in `SpaceViewReader`, `entriesOfKind` batches metadata reads in `detailsOf`, `controlRoomIds()` in the projector sweep, unchanged metadata is not replaced on a control commit. **The read-count guard test and the `SpacesController` part are not done here.**" | The guard test is simply not done, with no reason. `SpacesController` part is resolved by Decision 4. Residuals not mentioned in cleanup: `DefaultRoomService.detailsOf` still calls `SpaceRoomMetadata.of(metadata, it.spaceId, record)` per room (`DefaultRoomService.kt:134`) → one metadata query per room per `refreshRooms`; `DefaultRoomService.refreshRooms` still calls `roomOf(roomId)` per room (`104-105`); `DefaultSpaceReconciler.start` still scans `allChatRoomIds()` + `roomOf` to find control rooms (`100-104`) instead of using `controlRoomIds()`; `DefaultRoomService.refuseUnknownOrSpaceRoom`/`leaveRoom` call single-arg `spaceViews.policyOf(record)` (`170-175,212`) which reloads full control view per mutation. |
| **M10** Dead code / test-only APIs | Mechanical: listed `spacesLinking`, `deleteOffersOf`, `boundariesOf`, redundant `shareOffer` re-read, `defaultRoleBits`; **does not mention the `DefaultSpaceReconciler.hasOutstandingJoin` wrapper** that M10 also listed. | All listed items except the wrapper are gone (test-only `boundariesOf` survives only as a test helper in `JvmSqlitePersistenceFixtures.kt:195`, which is fine). **`DefaultSpaceReconciler.kt:340-341` still contains the forwarding wrapper** (`private suspend fun hasOutstandingJoin(roomId: RoomId, local: AccountId): Boolean = hasOutstandingJoin(roomRepository, messageRepository, roomId, local)`), used at lines 279, 306, 317, 324. See §3.4.1. |
| **M11** Join publish methods / candidate rule / forwarding wrapper | Decision 1: `publishControlJoin` folded into `publishMemberJoin`; "Both reconciler join paths use one candidate rule: the offer's candidates plus the room's ACTIVE members, minus the local account." No mention of wrapper. | `publishControlJoin` gone; `joinHeldRoom`/`joinFromOffers` share `joinCandidates` (`DefaultSpaceReconciler.kt:291-292`) — good. **Wrapper still there** (see §3.4.1). **Third join call site still diverges:** `DefaultSpaceService.acceptOffer` passes `offer.candidates.toSet() - local` (`DefaultSpaceService.kt:545`), not `joinCandidates`, so the control-room join has different candidates than the reconciler's room joins. See §3.4.2. |
| **L4** Minor repeated reads / wrappers | Covered partially by M6 "read fan-out" and M10 "dead code". | Wrapper still present; `DefaultSpaceService.detailsOf` still rebuilds linked room member maps per refresh by design (acceptable at this scale) but `DefaultRoomService` per-room metadata/room reads and `DefaultSpaceReconciler.start` scan remain; `RoomEventProjector.chatRoomsControlFirst` now uses `controlRoomIds()` (`300-303`) — fixed. |

### 3.3 Deliberately left as-is, with rationale

- **L3** `RoomEventProjector` publish surface mirrors wire kinds: cleanup records **"L2: no change — the explicit publish methods stay."** That is an explicit decision, not an omission. (Note: the new join finding in §4 is not about the number of methods but about one method bypassing the standard publish shape, which L3 did not cover.)

### 3.4 Unaddressed / silently omitted findings (explicit call-outs)

Per the additional instruction, these are findings from the previous pragmatic report that the cleanup file does **not** properly explain or account for.

#### 3.4.1 `DefaultSpaceReconciler.hasOutstandingJoin` forwarding wrapper — silently dropped

**Original prior finding (M10):**
> "`DefaultSpaceReconciler.hasOutstandingJoin` wrapper — `DefaultSpaceReconciler.kt:346-347` only forwards to top-level helper; a private method with repos captured or direct calls would suffice."
> Recommendation: "Remove the redundant wrapper/re-read."

**Original prior finding (M11):**
> "`DefaultSpaceReconciler` uses a private forwarding wrapper `hasOutstandingJoin` (`346-347`)."
> Recommendation: "…and remove the forwarding wrapper."

**What `cleanup.md` says:** It mentions `hasOutstandingJoin` only when describing the behavior of the top-level helper (Decision 2, and the `refreshSpaces` follow-up note). The mechanical "Dead code (M9)" paragraph lists every other dead item (`spacesLinking`, `deleteOffersOf`, `boundariesOf`, redundant control re-read, `defaultRoleBits`) but **never mentions the forwarding wrapper**. There is no rationale, no "left as is" note.

**Current tree:**
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/DefaultSpaceReconciler.kt:340-341`:
  ```kotlin
  private suspend fun hasOutstandingJoin(roomId: RoomId, local: AccountId): Boolean =
      hasOutstandingJoin(roomRepository, messageRepository, roomId, local)
  ```
- Used four times (`279`, `306`, `317`, `324`).
- The top-level function already lives in `org.yapyap.orchestrator.space.SpaceJoins.kt:43-58` and is already called with the repositories directly from `DefaultSpaceService.kt:170,538`; calling it directly in the reconciler needs no wrapper.

**Verdict:** **Unaddressed gap, silently omitted.** Remove the wrapper (or, better, fold join state into a small injected object/class as suggested in §4 High-1, which removes the top-level free function plus wrapper together). Severity: Low code-level, but report it as a process/cleanup gap because the prior review named it twice.

#### 3.4.2 Prior M11 "one candidate rule" does not cover `acceptOffer`

**Original prior finding (M11):**
> "`DefaultSpaceReconciler.joinHeldRoom` builds candidates as `offer.candidates + view.members(ACTIVE)` … while `joinFromOffers` uses only `offer.candidates - local`; two join paths in one class compute candidates differently."
> Recommendation: "extract one `joinCandidates(offer, roomView)` helper used by both join paths, and remove the forwarding wrapper."

**What `cleanup.md` says (Decision 1):**
> "Both reconciler join paths use one candidate rule: the offer's candidates plus the room's ACTIVE members, minus the local account."

That is true for the **two reconciler** paths, and `joinCandidates` now exists at `DefaultSpaceReconciler.kt:291-292`. But the report is silent about the third join path: `DefaultSpaceService.acceptOffer` joins the **control room** with `offer.candidates.toSet() - local` at `DefaultSpaceService.kt:545`. No rationale explains why the control-room join deliberately asks only the offer's candidates while the reconciler also asks every `ACTIVE` member of the room. Also, `acceptOffer` uses `joinRoom`, so a single `joinRoom` helper now has three callers and two candidate policies.

**Verdict:** **Partially addressed; cleanup's "one candidate rule" overstates the result and the remaining divergence is not mentioned.** Either use one shared `joinCandidates(offer, roomId, local)` helper for all three call sites (recommended, since the control room's ACTIVE members are valid history sources too), or state explicitly why the control-room join intentionally differs. Severity: Medium (behavioral inconsistency in recovery candidates; also a maintenance trap if a fourth join call site appears).

#### 3.4.3 Prior H4 cross-service plumbing half not mentioned; cleanup says "Not done: nothing"

**Original prior finding (H4):**
> "`core/.../runtime/room/DefaultRoomService.kt:205-240` duplicates the same authorization pattern (`checkAdmin`/`localActiveRow`/`publish` with `DagException.FrontierUnavailable`)."
> "`composeApp/.../gui/copy/RefusalText.kt:80-110,131-154` maps both `RoomEventRefusal` and `SpaceEventRefusal`, with overlapping values (`NotMember`, `NotAdmin`, `OwnerIrrevocable`, `InvalidSuccessor`, `RoomNotFound`, `UnknownAccount`/`UnknownMember`, `HistoryIncomplete`/`NotReady`)."
> Problem: "`DefaultSpaceService` also duplicates `RoomService`'s authorization/exception-to-refusal plumbing."

**What `cleanup.md` says (Decision 7):** It describes the generic `CreateResult`, the shared `authorized`/`writing`/`act` helper for the four space create paths and `act`, and the GUI `create` helper, then ends **"Not done: nothing."**

**Current tree:** The space-service-internal wrappers are collapsed, and the GUI's three `when` blocks are gone. The cross-service half is still present:
- `DefaultRoomService.kt:255-268` catches `DagException.FrontierUnavailable`, logs `APPEND_REFUSED` and returns `RoomEventOutcome.Refused(RoomEventRefusal.NotReady)`; `DefaultSpaceService.kt:703-711` catches the same exception, logs `APPEND_REFUSED` via `historyIncomplete` and returns `CreateResult.Refused(SpaceEventRefusal.HistoryIncomplete)` -> `SpaceEventOutcome.Refused(...)`. Two publish-guard implementations.
- `RoomEventOutcome` (`RoomServiceTypes.kt:58-66`) and `SpaceEventOutcome` (`SpaceServiceTypes.kt:83-90`) are the same two-case shape; `CreateRoomResult` (`RoomServiceTypes.kt:42-48`) and `CreateResult<T>` (`SpaceServiceTypes.kt:92-97`) are the same `Created/Refused` shape.
- `RefusalText.kt:77-112` still maps both refusal hierarchies with overlapping entries, and `SpaceEventRefusal` itself duplicates `NotMember`, `NotAdmin`, `RoomNotFound`, `UnknownAccount`/`UnknownMember`, `OwnerIrrevocable`, `InvalidSuccessor`, `InvalidName`/`InvalidMetadata` semantics from `RoomEventRefusal`/`ProfileUpdateRefusal` (compare also `SpaceServiceTypes.kt:146-152` vs `AccountServiceTypes.kt:49-56` for image refusals).

**Verdict:** **Partially addressed; the unaddressed cross-service half is not explained.** Cleanup's "Not done: nothing" is misleading relative to the finding it was responding to. Minimal fix: extract one `publishGuarded`/`frontierRefusal` helper shared by `DefaultRoomService` and `DefaultSpaceService` (both map `FrontierUnavailable` to their `NotReady`/`HistoryIncomplete` refusal plus the same log), and either share a generic `MutationOutcome<T>`/`CreateResult<T>` in `runtime` or explicitly record why the two vocabularies stay separate.

#### 3.4.4 Prior M6 read-count guard test left undone without rationale; residual reads not mentioned

**What `cleanup.md` says:**
> "Add a read-count guard test around `refreshRooms`." — "core part done: … **The read-count guard test and the `SpacesController` part are not done here.**"

**Verdict:** Explicitly acknowledged as not done, but no rationale is given for dropping the regression test; the remaining read fan-out (§4 Medium-1) is exactly the kind of regression such a test would catch. Additionally, cleanup's "`entriesOfKind` batches metadata reads in `detailsOf`" is only true for `DefaultSpaceService.detailsOf`; `DefaultRoomService.detailsOf` still does one `SpaceRoomMetadata.of` read per room inside `refreshRooms` (`DefaultRoomService.kt:134`), and `DefaultSpaceReconciler.start` still scans `allChatRoomIds()` + `roomOf` for control rooms (`100-104`) despite the cleanup's "`controlRoomIds()` in the projector sweep" note applying only to `RoomEventProjector.chatRoomsControlFirst`. Recommend either adding the guard test with these paths fixed, or recording why the test is intentionally deferred.

---

## 4. Key Issues Found (current tree)

Severity reflects pragmatic impact (duplication, special paths, DX), not security correctness.

### High

#### H-1. The join write path is a convention-only exception to the projector's standard publish path, with three call sites and two candidate rules

**Evidence:**
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:148-226` — the interface documents every publish as "engine append → synchronous fold + commit → broadcast"; `publishNode` (`497-514`) is the one implementation shared by all event methods.
- `RoomEventProjector.kt:390-406` — `publishMemberJoin` is the **only** publish method that does **not** use `publishNode`: it calls `dagEngine.appendJoin(roomId, parents)`, folds, and broadcasts. It stores the join without the inbound pipeline, so it does not file gap rows. Its KDoc (`188-194`) says "callers go through `org.yapyap.orchestrator.space.joinRoom`" — a comment, not a compiler/API constraint.
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/space/SpaceJoins.kt:22-33` — the compensating step lives outside the projector:
  ```kotlin
  val joinId = projector.publishMemberJoin(roomId, parents, asked)
  syncCoordinator.requestFrontierSync(roomId, parents, senderAccount = null, candidates = asked)
  ```
  If any future caller invokes `publishMemberJoin` directly, the original C1 bug (missing gap-row backup) returns silently; nothing catches it.
- Three call sites:
  1. `DefaultSpaceService.kt:545` (`acceptOffer`, control room) — candidates = `offer.candidates.toSet() - local` (**no room ACTIVE members**).
  2. `DefaultSpaceReconciler.kt:284` (`joinHeldRoom`) — candidates = `joinCandidates(roomId, offer, local)` = offer candidates + `membersOfRoom(roomId)` − local.
  3. `DefaultSpaceReconciler.kt:323` (`joinFromOffers`) — same `joinCandidates` helper.
- Two classes depend on `SyncCoordinator` solely for joins: `DefaultSpaceService` constructor (`DefaultSpaceService.kt:78`; used only at line 545) and `DefaultSpaceReconciler` (`DefaultSpaceReconciler.kt:54`; used via `joinRoom` at lines 284, 323).
- `SpaceJoins.kt` also holds `hasOutstandingJoin` as a free function; the reconciler adds a forwarding wrapper (`DefaultSpaceReconciler.kt:340-341`). These free functions + wrapper + duplicate candidate rule are the glue around the special path.

**Impact:** This is the clearest remaining instance of the user's concern: a general module (`RoomEventProjector`) has one event kind with a special publish path because it was easier to implement than threading missing-parent reporting into the general orphan/ingest path, and correctness depends on every caller remembering an outside helper. It already caused one divergence (acceptOffer candidates), and the previous C1 regression shows the failure mode if the convention is missed.

**Recommendation (concrete):**
- Make the join publication self-contained: either (a) have `appendJoin` return the missing parents / an `IngestResult` that the existing `DefaultSyncCoordinator.processBecameOrphan` consumes (the original C1 recommendation), or (b) give `RoomEventProjector.publishMemberJoin` an explicit `candidates` parameter and a small injected port for frontier sync so it calls `syncCoordinator.requestFrontierSync` itself (the cleanup's rationale "projector does not depend on sync" can be preserved with a narrow `FrontierSyncPort` interface implemented by `SyncCoordinator`).
- Replace `SpaceJoins.kt`'s free functions + reconciler wrapper with one small injected `SpaceJoins`/`JoinCoordinator` (or extension on the projector) that owns both `join(...)` and `hasOutstandingJoin(...)`; call it from `DefaultSpaceService` and `DefaultSpaceReconciler`. Remove `syncCoordinator` from both space classes' constructors and the forwarding wrapper.
- Put one `joinCandidates(offer, roomId, local)` helper (offer candidates + room ACTIVE members − local) in that object and use it for **all three** join paths, including `acceptOffer` (control room members are legitimate history sources too).
- Keep a regression test for "call join path → gap rows exist with candidates" (only the helper's public entry point), so the convention cannot be bypassed again.

### Medium

#### M-1. Space-room metadata/name reading is done two different ways; `DefaultRoomService` still does per-room N+1 reads and control-room scans use per-room `roomOf`

**Evidence:**
- `DefaultSpaceService.detailsOf` (`DefaultSpaceService.kt:172-210`) batches metadata with three `metadata.entriesOfKind(...)` calls (`177-179`) and maps entries by subject; good.
- `DefaultRoomService.detailsOf` (`DefaultRoomService.kt:120-143`) computes the room name with `SpaceRoomMetadata.nameOf(SpaceRoomMetadata.of(metadata, it.spaceId, record), record)` (`134`). `SpaceRoomMetadata.of` (`SpaceRoomMetadata.kt:17-18`) calls `metadata.entriesOf(MetadataSubject.Room(room.roomId), spaceId.roomId)` — **one per room**, inside `refreshRooms`'s per-room `mapNotNull` (`DefaultRoomService.kt:104-111`). This is the N+1 metadata read cleanup's "batches metadata reads in `detailsOf`" did not remove.
- `SpaceRoomMetadata.of` has exactly one production caller (`DefaultRoomService.kt:134`); `textFields` is called both there and three times in `DefaultSpaceService.detailsOf` (`180,185,198`). Two service paths independently turn scoped metadata rows into display maps.
- `DefaultRoomService.refreshRooms` (`104-105`) still maps `roomRepository.allChatRoomIds()` through `roomRepository.roomOf(roomId)` per room; prior L4 named this, cleanup only fixed `RoomEventProjector.chatRoomsControlFirst` (`RoomEventProjector.kt:300-303` uses `controlRoomIds()`).
- `DefaultSpaceReconciler.start` (`DefaultSpaceReconciler.kt:100-104`) does the same scan to find control rooms:
  ```kotlin
  for (roomId in roomRepository.allChatRoomIds()) {
      if (roomRepository.roomOf(roomId)?.type == RoomType.SPACE_CONTROL) enqueue(SpaceId(roomId))
  }
  ```
  `roomRepository.controlRoomIds()` already exists and is used in `DefaultRoomService.kt:102` and `DefaultSpaceService.kt:161`.

**Impact:** Per refresh, `DefaultRoomService` issues one metadata query per listed room plus one `roomOf` query per chat room; boot/reconcile scans all chat rooms via `roomOf` to find control rooms. At 20–40 users this is small but runs on every projector commit, and it leaves two evolving implementations of "space room display name" (one batched, one not), so a fix in one is easy to miss in the other.

**Recommendation:**
- In `DefaultRoomService.refreshRooms`, load metadata per space once (e.g. `control` + `metadata.entriesOfKind(MetadataSubjectKind.ROOM, spaceId.roomId)` or simply `entriesOfKind(ROOM, scope)` for each control) and pass the already-resolved `fields`/name into `detailsOf`; keep `SpaceRoomMetadata.of` for the single-room `room(roomId)` path, or let `detailsOf` accept a preloaded `Map<RoomId, Map<String, String>>?` so there is one text-field helper.
- Replace the `DefaultSpaceReconciler.start` loop with `roomRepository.controlRoomIds().forEach { enqueue(SpaceId(it)) }`.
- Consider a repository read that returns all room rows (`selectAllRooms`) used by `DefaultRoomService.refreshRooms` instead of N `roomOf` calls; if not, at least record the guard test (see prior M6).
- Add the deferred read-count guard test from the prior review around `refreshRooms` / `detailsOf` now that paths are known.

#### M-2. `DefaultSpaceService` has four layered auth/result helpers and manual `reconcile()` calls inside two bodies; adjacent services duplicate the same plumbing

**Evidence:**
- `DefaultSpaceService.kt:663-737`: `Authority`, `Gate`, `authorize` (`672-684`), `authorized` (`690-697`), `writing` (`703-711`), `act` (`714-726`), `actWriting` (`729-737`). `act` wraps `authorized` + maps `CreateResult<Unit>` back to `SpaceEventOutcome`; `actWriting` wraps `act` + conditional `reconcile`. Five helpers (incl. `authorize`) for three body shapes.
- Two places call `reconcile` manually inside a body, bypassing `actWriting`'s "reconcile after write" shape:
  - `createLinkedRoom` line `302`: `reconcile(control.spaceId)` inside `createRoom` → `authorized` → `writing`.
  - `invite` line `477`: `reconcile(spaceId)` **before** `sendOffer` because the offer's room parents must include the room invites the pass writes (comment at 476). This is the one case where reconcile genuinely must run mid-body.
- Result: a reader must trace four wrappers to know whether reconcile runs, and the `invite` exception is a hidden special order inside `act`. `createSpace` uses `writing(spaceId = null)` only to map `FrontierUnavailable`/refresh; `createRoom` uses `authorized` without `act`.
- Cross-service duplicate: `DefaultRoomService.kt:255-268` (`publish`) repeats the `DagException.FrontierUnavailable` catch/log/refuse shape of `DefaultSpaceService.writing` (`703-711`); `RoomEventOutcome`/`RoomEventRefusal` (`RoomServiceTypes.kt:58-93`) and `SpaceEventOutcome`/`SpaceEventRefusal` (`SpaceServiceTypes.kt:83-156`) are parallel vocabularies; `RefusalText.kt:77-112` maps overlaps twice. (See §3.2 H4 and §3.4.3.)

**Impact:** Six methods to learn the authorization/outcome vocabulary for space actions; manual `reconcile` ordering is easy to miss when adding a new action; `DefaultRoomService.publish` and space `writing` can drift in logging/refusal mapping. `DefaultSpaceService` also manually calls `reconcile` in `invite` with no wrapper-level guard that `sendOffer` follows the reconcile.

**Recommendation:**
- Collapse to two helpers: `authorizedWriting<T>(spaceId, authority, reconcile: Boolean = true, body): CreateResult<T>` and `act(...)` (which delegates to it with `Unit`), or make `actWriting` take an optional `afterWrite`/`beforeReturn` lambda only for `invite`'s documented two-phase order. `createRoom` can use the same `authorizedWriting` and let the helper reconcile once after `createLinkedRoom`, removing the manual line 302 call.
- Extract the shared `FrontierUnavailable` publish guard (log + refusal mapping via caller-provided refusal value) into a small helper used by `DefaultRoomService.publish` and `DefaultSpaceService.writing`; share `CreateResult<T>`/outcome shape across `RoomService`/`SpaceService` or record why not in cleanup. Keep `RefusalText` as the one UI mapper, but derive the overlapping refusal cases from one shared type if feasible.

#### M-3. "Joined / outstanding join" state is computed inline in the service and reconciler, and `hasOutstandingJoin` is re-scanned inside loops

**Evidence:**
- `DefaultSpaceService.kt:167-170`:
  ```kotlin
  private suspend fun hasJoined(spaceId: SpaceId, local: AccountId): Boolean =
      roomRepository.memberRowOf(spaceId.roomId, local)?.status == RoomMemberStatus.ACTIVE ||
              hasOutstandingJoin(roomRepository, messageRepository, spaceId.roomId, local)
  ```
- `DefaultSpaceReconciler.kt:304-318` (`joinFromOffers`) repeats the same predicate inline:
  - `controlRow?.status == RoomMemberStatus.BANNED` → return;
  - `joinedSpace = controlRow?.status == ACTIVE || hasOutstandingJoin(spaceId.roomId, local)`;
  - per room: `row?.status == ACTIVE || hasOutstandingJoin(roomId, local)` → continue; `row?.status == BANNED` → continue.
- `SpaceJoins.kt:43-58`: each `hasOutstandingJoin` call loads all room events by the sender (`messageRepository.findRoomEventsBySender`), decodes each payload, tests ancestry (`isAncestorOrSelf` per join), then calls `findRoomFrontier`. `DefaultSpaceService.refreshSpaces` calls `hasJoined` per offer (`162-165`), and `joinFromOffers` calls it inside the offer×room loop (`306,317,324`), possibly multiple times for the same room in one pass.
- `DefaultSpaceReconciler.joinFromOffers` runs from every reconcile pass; `DefaultSpaceService.refreshSpaces` runs on every projector state change (conflated, but still every commit once).

**Impact:** The "is the local account in this space/room or is its join pending?" rule is duplicated in two classes, so a future change to pending-join semantics (e.g. retry/expiry per §C.5 or H2 follow-up) requires editing both. Repeated `hasOutstandingJoin` calls decode and scan sender events per offer/room per pass.

**Recommendation:**
- Put one `LocalJoinState`/`spaceJoinStatus(roomId, local): LocalJoinStatus` (or `hasJoined(roomId, local)`) helper in the same `SpaceJoins` object as §H-1, encoding `ACTIVE` / `BANNED` / `OUTSTANDING` / `NONE` or `ACTIVE || OUTSTANDING`; use it from `DefaultSpaceService.hasJoined` and `DefaultSpaceReconciler.joinFromOffers`.
- In `joinFromOffers`, compute per-room state once per pass (or cache `Map<RoomId, Boolean>` per call) and reuse; in `refreshSpaces`, only query offers whose space is not already ACTIVE. This also reduces repeated event decodes without changing semantics.

#### M-4. Image-change import/publish pipeline is duplicated between `DefaultSpaceService.setSpaceMedia` and `DefaultAccountService.updateProfile`

**Evidence:**
- `DefaultSpaceService.kt:353-372` (`setSpaceMedia`):
  - validates media keys (`356`);
  - imports replacements via `imageImporter.import(replacements.toMap())` (`359-362`);
  - maps `ImageImport.Refused` through `refusalOf(result.reason)` (`360`);
  - builds `removed` `MediaEntry` list and publishes in try/catch; on exception `imageImporter.release(imported)` then rethrows; after success `imageImporter.confirm(imported)` (`363-371`).
- `DefaultAccountService.kt:139-169` (`updateProfile`):
  - flattens `avatar`/`background` into changes and replacement map (`145-148`);
  - calls `imageImporter.import(replacements.toMap())` (`149-152`);
  - maps refusal via `refusalOf` (`150`);
  - builds kept + imported `MediaEntry` list, try/catch releases on both `FrontierUnavailable` and general exception, confirms after (`153-168`).
- `refusalOf(ImageRefusal): ...` is a verbatim 3-branch copy:
  - `DefaultSpaceService.kt:374-378` → `SpaceEventRefusal.ImageTooLarge/ImageUnreadable/NoSpace`
  - `DefaultAccountService.kt:171-175` → `ProfileUpdateRefusal.ImageTooLarge/ImageUnreadable/NoSpace`
  - `SpaceServiceTypes.kt:145-152` and `AccountServiceTypes.kt:48-56` duplicate the three refusal values; `RefusalText.kt:108-110` vs `143-146` map them to separate strings (`refusal_space_image_*` vs `refusal_profile_image_*`) that are semantically identical.
- `ProfileImageImporter` (`ProfileImageImporter.kt:14-19`) already advertises itself as "the shared import of account profile images and space media", so the remaining duplication sits around it (caller-side import/publish/confirm orchestration).

**Impact:** Any change to image refusal handling (new `ImageRefusal` variant, retry behavior, logging) must be made in two services and two refusal vocabularies; the `release`/`confirm` ordering is subtle and duplicated (easy to get wrong if one call path changes).

**Recommendation:**
- Add one helper in `ProfileImageImporter` (or a small `ProfileMediaUpdate` type) that takes the change map, the callback that publishes the resulting `MediaEntry` list, and a mode/enum telling whether untouched keys are kept (account whole-state) or left as a diff (space diff); it performs `import` → map refusal to a supplied mapper → publish in try/catch → `release` on failure → `confirm` on success. Both services then call it with their own publish lambda and their refusal mapping (or one shared `ImageRefusal` UI mapping).
- Collapse `refusalOf` duplication by either letting both public refusal types wrap/share a small `ImageRefusal` value (e.g. `SpaceEventRefusal.Image(refusal)` or a shared sealed category) or at minimum map both via one function returning the common strings so the two resources stay in sync.

#### M-5. GUI multi-picker dialogs, person rows, and See-clearing logic still duplicate each other (adjacent)

**Evidence:**
- Account multi-pick search + list scaffolding repeated three times, almost line-for-line:
  - `composeApp/.../screens/shell/SpaceInviteDialog.kt:50-89` (query/selected/filtered/canConfirm + `YapTextField` + empty text + `LazyColumn(height(240.dp))` + `AccountPickRow`).
  - `composeApp/.../screens/createroom/CreateRoomDialog.kt:52-98` (same state, `others` filter, `filtered`, `LazyColumn(height(240.dp))`, `AccountPickRow`, differing only `subtitle = accountRoleText(account.role)` vs `invitedNote`).
  - `composeApp/.../screens/shell/RoomMemberDialogs.kt:93-170` (`AddMembersDialog`, same query/selected/filtered/`AccountPickRow` + per-row role dropdown).
- Person rows repeated: `composeApp/.../screens/managespace/MembersPane.kt:147-159` (`SimpleRow`), `composeApp/.../screens/managespace/RoleMembers.kt:53-69`, `composeApp/.../screens/shell/LeaveSpaceDialog.kt:99-117` (avatar + name + trailing actions, same paddings/alignment).
- See-gating logic duplicated between `CreateSpaceRoomDialog.kt:97-102` (`toggled` clears `AccessBit.GRANTABLE` when `READ` off) and `SpaceDraft.kt:100-114` (`withBit`/`clearedWhereUnseen` same rule for a map of roles); `CreateSpaceRoomDialog` also computes `enabled = column.bit == AccessBit.READ || AccessBit.READ in bits` (`91`) which mirrors `SpaceDraft.bitEnabled` (`92-97`) in a different data shape.
- Minor constants: `DIALOG_MAX_WIDTH = 420.dp` duplicated in `CreateSpaceDialog.kt:20`, `CreateSpaceRoomDialog.kt:39`, `SpaceRoomDialogs.kt:32`.

**Impact:** Dialog chrome was nicely unified with `YapFormDialog`, but the next layer up (account multi-select + list rows) is still copied three times; a change to search behavior, empty state, or row layout touches all three. See-gating logic exists in two shapes and could drift (the prior code-review I8 bug was exactly that drift).

**Recommendation:**
- Extract an `AccountMultiPicker`/`AccountSelectDialog` component used by `SpaceInviteDialog`, `CreateRoomDialog`, and optionally `AddMembersDialog` (with optional per-row trailing/role slot). Keep domain-specific candidate filtering/callbacks at call sites.
- Extract a shared `PersonRow` (avatar + name + optional role chip/label + trailing slot) for `MembersPane.SimpleRow`, `RoleMembers`, and `LeaveSpaceDialog`'s chosen-successor row.
- Extract a pure `seeToggles(bits, bit, on): Set<AccessBit>` (or reuse `SpaceDraft`/a shared helper) used by both `CreateSpaceRoomDialog` and `SpaceDraft`, and use shared `Spacing`/`DialogMaxWidth` tokens.
- Remove `SpaceRoles.ORDER = SpaceMetadataKeys.ORDER` alias and either re-export `SpaceRoles`'s keys through `SpaceMetadataKeys` or fold role keys (`COLOUR`, `HOIST`, `ORDER`) into `SpaceMetadataKeys` (keeping the core `MetadataBounds` internal as cleanup decided).

### Low

#### L-1. `DefaultSpaceOfferInbox.receive` reads the full offer list twice

`DefaultSpaceOfferInbox.kt:83-101`: `upsertOffer` writes, `evictOverflow()` calls `spaceRepository.offers()` at line 120, then `refresh()` calls `spaceRepository.offers()` again at line 137. Pass the post-upsert list from `evictOverflow` into `refresh` or have `evictOverflow` return the kept list. Trivial 2-line fix.

#### L-2. `SpaceViewReader.defaultRoleIds` is an unbounded cache guarded by a `Mutex`

`SpaceViewReader.kt:21-22,69-70`: `HashMap<SpaceId, RoleId>` keyed by every space ever read, plus a `Mutex` around a pure hash computation; `SpaceViewReader` has no lifecycle/clear. At 20–40 users bounded by spaces known, so low impact; either compute once per `ControlView` construction path or use a plain immutable memo in the reader (and document no eviction needed), or keep as-is with a comment that spaces are bounded. Not worth a refactor by itself.

#### L-3. `MessageNotifier` still joins `rooms` and `spaces` for the space-name prefix

`MessageNotifier.kt:87-88`: `room.details.spaceId?.let { id -> spaces.value.firstOrNull { it.spaceId == id }?.name }`. Prior H1's five merge sites are otherwise down to this display-name join and `MainShell`'s `selectedSpace`/space pane selection. Low: either add `spaceName` to `RoomDetails`/`ListItem` (keeps notifier consuming one list) or leave as a read-only lookup and note it as the remaining two-stream consumer.

#### L-4. Repeated `SpaceRoomMetadata.textFields` calls and redundant `nameOf` metadata read

`DefaultSpaceService.kt:180,185,198` calls `SpaceRoomMetadata.textFields(...)` three times over maps built from `entriesOfKind`; a small `fieldsBySubject(entriesOfKind(...))` helper or mapping once is cleaner. `nameOf` (`212-218`) re-reads metadata with `entriesOf`, only called from `sendOffer`; acceptable per-offer, but if `sendOffer` receives a `ControlView` it could accept the already-resolved space name/form an `entriesOfKind` result to avoid a fourth scope read. Low.

#### L-5. Small model duplications: `ControlView`/`RoomView` owner scan and `RoomCorrection` target mapping

`SpaceTypes.kt:26,35` both scan `members.values.firstOrNull { it.role == OWNER }`; a shared helper or `owner` field on retrieval is enough. `DefaultSpaceReconciler.kt:174-188` (`isStale`) and `234-264` (`execute`) each match all `RoomCorrection` subclasses to extract target/cause; adding `val target: AccountId?`/`val key` to `RoomCorrection` (`SpaceTypes.kt:65-119`) would remove a 12-branch duplication and make a new correction type fail in one place instead of two. Low.

#### L-6. Stale `docs/modules/gui-api.md` reference to removed `SpaceRoomView.accessBits`

`docs/modules/gui-api.md:94` still says: "Access follows the effective bits (`RoomDetails.accessBits`, `SpaceRoomView.accessBits`)". Cleanup Decision 4 removed all `SpaceRoomView` fields except `roomId` and `metadata` (`SpaceServiceTypes.kt:62-70`), and updated `docs/modules/gui-api.md:97` for `spaces`, but missed this line in the `messaging` row. Fix the doc line; also note `SpaceMetadataKeys` still duplicates core `MetadataBounds` key strings (`"name"`, and icon/banner keys) because core is internal (cleanup explains the arrangement, so this is only a consistency nit).

---

## 5. Developer Experience

**What improved and works well (keep):**
- **One room list for all consumers.** `RoomsController.items` is the single `RoomListItem` source; `TaskbarBadgeController` takes only `items` (`TaskbarBadgeController.kt:15-23`), `MessageNotifier` filters the unified list (`MessageNotifier.kt:79`), `SpacesController` only groups (`SpacesController.kt:102-108`). Adding a room-list feature no longer requires knowing five merge rules.
- **One capability helper.** `RoomPolicy` + `SpaceViewReader.policyOf` makes control/linked/standalone/`holdsCalls` questions answerable in one place; control-room content refusal is one `contentRefusal` check in messaging (`DefaultMessagingService.kt:632-645`), and `RoomService` mutators consistently refuse space rooms.
- **Fold provenance and pure desired state.** `RoomStateChange.MemberAdded.admission` + `previousRemovalNodeId` let `DefaultRoomHistoryPush` look at the change alone before loading room events; `SpaceDesiredState` is small, pure, and directly tested. `RoomFoldStore` remains one transaction.
- **Shared validation and UI chrome.** `MetadataText.kt` is a clear single rule set; `YapFormDialog`, `SpaceMetadataKeys`, `ProfileBanner` icon slot, `RoleAccessMatrix` columns reuse, and prepared-image disposal removed real copy-paste. `OrchestratorRuntime.start/stop` starts/stops space components in explicit order with no intrusive automation found.

**Friction points that remain:**
1. **The join footgun.** Every engineer touching room joins must know `publishMemberJoin` is special, must not call it directly, must route through `SpaceJoins.joinRoom`, and must pick the right candidate formula. It is documented in KDoc but not enforced by types; the KDoc at `RoomEventProjector.kt:188-194` is the only thing preventing the C1 regression from returning. This is the single largest DX drag left from the space work.
2. **Service helper ceremony.** `DefaultSpaceService` has four nested auth/result helpers and two manual `reconcile` calls; a new space mutation requires choosing between `authorized`/`act`/`actWriting` and knowing whether reconcile must run mid-body (`invite`). Compare `DefaultRoomService`'s simpler `checkAdmin` + `publish`, which is easier to follow but uses its own duplicated guard.
3. **Two space-room read implementations.** A change to room-display metadata behavior (name from control scope, room ordering) must be made in both `DefaultSpaceService.detailsOf` (batched `entriesOfKind`) and `DefaultRoomService.detailsOf` (per-room `SpaceRoomMetadata.of`); the former is performant, the latter is what `RoomService.rooms` (the actual GUI list) uses.
4. **Repeated read patterns still cost attention.** `roomRepository.controlRoomIds()` exists, yet `DefaultSpaceReconciler.start` scans all chat rooms with `roomOf`; `DefaultRoomService.refreshRooms` also maps all chat room ids through `roomOf`. These are small queries at current scale, but they are the exact "did we forget the helper?" pattern prior review M6 asked to guard with a test.

---

## 6. Requirements Alignment

- **Design alignment (R1–R21, Module C):** Strong. Spaces are control rooms folded by the one `RoomFold`; desired state is pure (`SpaceDesiredState`); reconciler writes only what the local account may author; stale-view cause wait and grace are bounded; offers are stored synchronously; history push is unified via fold admission; room catalog links, per-role access, archive intent, roles/assignments and former owners live in `SpaceCatalog` and `Space.sq`; local join gap rows are restored via `SpaceJoins.joinRoom` (`spaces.md` §C.4/§C.8 now matches the code path). No requirement inflation found: the elaborate GUI pieces remaining (draft diff/rebased save, role ordering, member picker) are tied to C2/C3 user-facing features, not speculative abstractions.
- **Documented cleanup decisions vs code:**
  - Decision 3 "no fold change" is explicit and workable given scoped storage keys (`6.sqm`), though note it relies on the scoped-storage invariant only; no mismatch observed in current read paths.
  - Decision 8 archive window residual is documented in `spaces.md` §C.6, `gui-api.md`, and `RoomAccess` KDoc; matches code.
  - Decision 9 See-gate is documented in `spaces.md` §C.7 (`623-628`) and implemented as GUI clearing; matches.
  - Decision 10 link rule/former-owner rationale is recorded; matches `SpaceDesiredState.linkedRooms:24-33` and `RoomFold.onHandover`.
  - Decision 11 forged causes: `requestCause` gone; reconciler no longer files sync rows for causes; matches.
  - **Mismatch:** `docs/modules/gui-api.md:94` still mentions removed `SpaceRoomView.accessBits` (see §L-6), and `cleanup.md` Decision 1's "one candidate rule" / Decision 7's "Not done: nothing" / read-fan-out claims describe more than the tree delivers (§3.4).
- **Threat model / admin authority (code-review H1 context):** scoped metadata PKs are in place; hot-media pull is entitlement-filtered (`FilePullCoordinator.kt:195-206`); `FilePullCoordinator` behavior aligns with `spaces.md` A5. No new requirement gaps found in this pragmatic pass.

---

## 7. Context Consistency

**Duplicated concepts in the current tree:**

| Concept | Copies | Current state / action |
|---|---|---|
| Join write + gap-row backup | `RoomEventProjector.publishMemberJoin` (390-406) + `SpaceJoins.joinRoom` (22-33) + three call sites (`DefaultSpaceService.kt:545`; `DefaultSpaceReconciler.kt:284,323`) | Still two-step convention; see H-1 |
| Join candidates | `acceptOffer` (`DefaultSpaceService.kt:545`) vs `joinCandidates` (`DefaultSpaceReconciler.kt:291-292`) | Two formulas; see §3.4.2/H-1 |
| Joined/outstanding predicate | `DefaultSpaceService.hasJoined` (167-170) vs inline in `joinFromOffers` (303-307) | Duplicate; see M-3 |
| Open-join scan | `hasOutstandingJoin` decodes sender events per call; called in refreshes and offer×room loops (279,306,317,324; refreshSpaces 163) | Repeated work per pass; see M-3 |
| Space-room metadata/name read | `DefaultSpaceService.detailsOf` (batched `entriesOfKind`, 177-204) vs `DefaultRoomService.detailsOf` (per-room `SpaceRoomMetadata.of`, 134) | Two implementations; see M-1 |
| Control-room discovery | `RoomRepository.controlRoomIds()` used in projector (`300-303`) and `DefaultRoomService.kt:102`; still `allChatRoomIds()+roomOf` in `DefaultSpaceReconciler.start` (100-104) | Finish rollout; see M-1 |
| Auth/result plumbing | `DefaultSpaceService` 4 helpers (690-737) + manual reconcile (302,477); `DefaultRoomService.publish` (255-268) duplicate | See M-2 / §3.4.3 |
| Outcome/refusal vocabulary | `SpaceEventOutcome`/`SpaceEventRefusal` vs `RoomEventOutcome`/`RoomEventRefusal` vs `ProfileUpdateResult`/`ProfileUpdateRefusal`; `RefusalText` maps overlaps | Partially prior H4; see §3.4.3 |
| Image-change import/publish/confirm | `DefaultSpaceService.setSpaceMedia` (353-372) vs `DefaultAccountService.updateProfile` (139-169); identical `refusalOf` (374-378 / 171-175) | See M-4 |
| GUI account pickers | `CreateRoomDialog` (52-98), `SpaceInviteDialog` (50-89), `AddMembersDialog` (93-170) | See M-5 |
| GUI person rows | `MembersPane.SimpleRow` (147-159), `RoleMembers` (53-69), `LeaveSpaceDialog` (99-117) | See M-5 |
| See-gating bit clearing | `CreateSpaceRoomDialog.toggled` (97-102) vs `SpaceDraft.withBit`/`clearedWhereUnseen` (100-114) | See M-5 |
| Metadata key constants | Core `MetadataBounds` (`MetadataEntries.kt:18-27`) vs GUI `SpaceMetadataKeys` (4-13) + `SpaceRoles` COLOUR/HOIST/ORDER alias (13-19) | Cleanup explicitly notes core is internal; low residual (remove alias/group keys) |
| Room owner lookup | `ControlView.owner`/`RoomView.owner` (`SpaceTypes.kt:26,35`); `RoomCorrection` mapping in reconciler `isStale`/`execute` (174-188, 234-264) | Low; see L-5 |
| Stale doc reference | `docs/modules/gui-api.md:94` `SpaceRoomView.accessBits` (field removed) | Fix doc; see L-6 |

**Dead / unused code check:**
- Prior M10 dead items are gone from production: no `spacesLinking`, `deleteOffersOf`, `boundariesOf` repository method, `defaultRoleBits`, `requestJoinSync`, `firstAttemptAt` parameter, `traceMembership`, `shareOffer` re-read, `SpaceRoomView.archived`.
- **Still present:** `DefaultSpaceReconciler.kt:340-341` forwarding wrapper (see §3.4.1). `SpaceRoomMetadata.of` is used once, `textFields` is used in two services — not dead, just a candidate for one shared helper.
- All `SpaceService` methods appear wired to the GUI (`SpacesController` uses create/roles/access/metadata/archive/invite/shareOffer/leave/member actions); no C3 unused-surface warning found.

---

## 8. Recommended Simplifications (Top 3)

### Priority 1 — Collapse the join special path into one place (High-1 + prior wrapper + candidate rule)

**Before (current):**
- `RoomEventProjector.publishMemberJoin(roomId, parents, candidates)` (interface + impl, the only non-`publishNode` publish).
- `SpaceJoins.kt`: free `joinRoom(projector, syncCoordinator, roomId, parents, candidates)` + free `hasOutstandingJoin(roomRepository, messageRepository, roomId, account)`.
- `DefaultSpaceService`: field `syncCoordinator` used once at line 545; candidates `offer.candidates.toSet() - local`.
- `DefaultSpaceReconciler`: field `syncCoordinator` used only via `joinRoom`; wrapper `hasOutstandingJoin` at 340-341; candidates via `joinCandidates` (292).
- Callers must remember: publishMemberJoin alone is not enough; call `joinRoom`; choose candidates; optional `hasOutstandingJoin` wrapper.

**After:**
- Add one narrow sync port (e.g. `FrontierSyncPort` implemented by `SyncCoordinator`) injected into `RoomEventProjector` (or fold the `requestFrontierSync` call into `publishMemberJoin` directly); `appendJoin` can return missing parents to `publishMemberJoin`, which always calls frontier sync with the explicit candidates. Then `RoomEventProjector.kt:390-406` is self-contained: one publish path per protocol invariant; no caller convention.
- Replace `SpaceJoins.kt` free functions with one small internal `SpaceJoins` object/class injected into `DefaultSpaceService` and `DefaultSpaceReconciler`, holding:
  ```kotlin
  suspend fun join(roomId: RoomId, parents: List<MessageId>, candidates: Set<AccountId>): MessageId
  suspend fun candidates(offer: StoredSpaceOffer?, roomId: RoomId, local: AccountId): Set<AccountId> =
      ((offer?.candidates.orEmpty()) + roomRepository.membersOfRoom(roomId)).toSet() - local
  suspend fun status(roomId: RoomId, local: AccountId): LocalJoinStatus // ACTIVE/OUTSTANDING/BANNED/NONE
  ```
  `DefaultSpaceService.acceptOffer`, `DefaultSpaceReconciler.joinHeldRoom` and `joinFromOffers` all call `joins.join(..., joins.candidates(offer, roomId, local))`. Delete the forwarding wrapper and both `syncCoordinator` constructor dependencies in `DefaultSpaceService`/`DefaultSpaceReconciler`.

**Impact estimate:** Removes `SpaceJoins.kt` free-function glue (~35 LOC), one wrapper (2 LOC), one duplicate candidate expression, two constructor deps, and the convention footgun that could re-create the C1 regression. Consolidates `hasOutstandingJoin` status for M-3. Effort: Small–Medium (touches projector wiring and tests).

### Priority 2 — One space-room metadata/name read path and one control-room scan (M-1 + prior M6)

**Before:**
- `DefaultRoomService.refreshRooms` (104-111) maps `allChatRoomIds()` via `roomOf` per room and calls `detailsOf`; `detailsOf` (134) calls `SpaceRoomMetadata.of` → one `metadata.entriesOf` per room.
- `DefaultSpaceService.detailsOf` (177-204) triple `entriesOfKind` + `SpaceRoomMetadata.textFields` inline.
- `DefaultSpaceReconciler.start` (100-104) scans `allChatRoomIds()` + `roomOf` to find control rooms.

**After:**
- In `DefaultRoomService.refreshRooms`, load `controls` once (already done) plus a per-space `Map<RoomId, Map<String, String>>` using `metadata.entriesOfKind(MetadataSubjectKind.ROOM, spaceId.roomId)` (one query per space with rooms) and pass the resolved field map/name into `detailsOf`; keep `SpaceRoomMetadata.of` only for the single-room `room(roomId)` call. Use the same helper (e.g. `SpaceRoomMetadata.fieldsByRoom(entriesOfKind)` or `nameOf(fields, room)`) in both services so only one text-field conversion exists.
- Replace `DefaultSpaceReconciler.start`'s loop with `roomRepository.controlRoomIds().forEach { enqueue(SpaceId(it)) }`.
- Add the read-count guard test around `refreshRooms`/`detailsOf` (the one prior M6 requested) asserting a fixed number of metadata/control reads per refresh; it will fail if an N+1 returns.

**Impact estimate:** Removes one metadata query per room per refresh and one `roomOf` scan on boot/reconcile; removes a duplicate name-resolution path (~15-25 LOC); makes cleanup's "batched metadata reads"/"`controlRoomIds()`" statements actually true. Effort: Small.

### Priority 3 — Collapse space-service helper layers and share the image-change pipeline (M-2 + M-4 + prior H4 residual)

**Before:**
- `DefaultSpaceService.kt:690-737`: `authorized<T>` → `writing<T>`; `act` → `authorized`; `actWriting` → `act` + conditional `reconcile`; `createLinkedRoom` and `invite` call `reconcile` manually inside their bodies.
- `DefaultRoomService.publish` (255-268) separately catches `FrontierUnavailable` and logs/refuses.
- `SpaceEventOutcome`/`CreateResult`, `RoomEventOutcome`/`CreateRoomResult`, `ProfileUpdateResult` each duplicate `Published/Refused` shapes; `RefusalText` maps overlaps.
- `DefaultSpaceService.setSpaceMedia` (353-378) and `DefaultAccountService.updateProfile` (139-175) each implement import → refusal mapping → try/catch release/confirm → publish, and duplicate `refusalOf(ImageRefusal)`.

**After:**
- Two helpers in `DefaultSpaceService`: `authorizedWriting<T>(spaceId, authority, reconcile: Boolean = true, body: suspend (Gate.Open) -> CreateResult<T>): CreateResult<T>` and `act` (delegating with `Unit`). Let `createRoom`/`createLinkedRoom` use the standard post-write reconcile; keep a single explicit `actWithMidReconcile`/parameter for `invite`'s documented "write invite → reconcile → send offer" order rather than calling `reconcile` from two arbitrary bodies.
- Extract `publishGuarded` (or `frontierGuard`) shared by `DefaultRoomService.publish` and `DefaultSpaceService.writing`: catches `DagException.FrontierUnavailable`, logs `APPEND_REFUSED`, returns the caller's refusal value. Optionally share `CreateResult<T>`/outcome wrapper in `runtime` (or record the no-share rationale in cleanup).
- Add one `ProfileImageImporter.update(changes, keepUntouched: Boolean, publish: suspend (List<MediaEntry>) -> Unit, mapRefusal: (ImageRefusal) -> R): R`-style orchestration helper (or a small `ProfileMediaUpdate` collaborator) that both `setSpaceMedia` and `updateProfile` call; it handles key validation/import/refusal, keep/remove entry construction, release on any exception, confirm on success. Then delete both `refusalOf` copies by using one shared `ImageRefusal` mapping in `RefusalText`/refusal types (or a small shared `imageRefusal` resource mapper).

**Impact estimate:** Removes ~60-100 LOC of wrapper/import/refusal duplication, eliminates the manual `reconcile` hidden in two bodies, and makes the single `FrontierUnavailable` publish policy testable once. Effort: Small–Medium.

---

## 9. Summary Statistics

| Metric | Current tree | After Priority 1–3 |
|---|---|---|
| `SpaceJoins.joinRoom` call sites | 3 (`acceptOffer`, `joinHeldRoom`, `joinFromOffers`) | 1 shared helper/path (still 3 call sites but one API + one candidate rule) |
| Join candidate formulas | 2 (`offer.candidates - local` vs `offer.candidates + room members - local`) | 1 (`joinCandidates`) |
| `SyncCoordinator` deps in space service/reconciler | 2 constructors (`DefaultSpaceService`, `DefaultSpaceReconciler`) | 0 (owned by projector/port) |
| Forwarding wrapper | 1 (`DefaultSpaceReconciler.hasOutstandingJoin:340-341`) | 0 |
| Space auth/result helpers | 5 (`authorize`, `authorized`, `writing`, `act`, `actWriting`) | 2 (`authorizedWriting`, `act`) |
| Manual mid-body `reconcile()` launches | 2 (`createLinkedRoom:302`, `invite:477`) | 1 (invite's documented two-phase order) or 0 with explicit helper |
| Space-room metadata queries per `refreshRooms` | 1 per listed room (`SpaceRoomMetadata.of`) + triple `entriesOfKind` per space in SpaceDetails | 1 per space for both paths |
| Control-room scan via `allChatRoomIds()+roomOf` | 2 (`DefaultRoomService.refreshRooms`, `DefaultSpaceReconciler.start`) | 0 |
| Duplicated image-change orchestration | 2 services + 2 identical `refusalOf` mappers + duplicate refusal values/strings | 1 helper + 1 refusal mapping |
| Prior finding silent omissions | 1 wrapper + 2 unexplained partials (H4 cross-service, M11 acceptOffer) | 0 (each fixed or rationale recorded) |
| Prior findings fully addressed | 16 of 22 | 22 of 22 (or explicitly decided) |

**Effort summary:** Priority 1 ~0.5–1 day incl. wiring/tests; Priority 2 ~0.5 day incl. read-count guard; Priority 3 ~0.5–1 day incl. focused tests. Quick wins (remove wrapper, fix `acceptOffer` candidate expression if not folded into Priority 1, fix `DefaultSpaceReconciler.start` loop, fix `docs/modules/gui-api.md:94`) each under 30 minutes.

---

## 10. Conclusion

The spaces cleanup was substantive and mostly successful: the critical join backup path exists again, the room model is unified, capabilities are centralized, metadata identity is scoped, and most prior findings are closed or explicitly decided. The remaining work is not a redesign; it is finishing the generalizations the cleanup started:

1. **Remove the last convention-only special path** by making join publication own its frontier-sync backup and candidate rule (`RoomEventProjector.publishMemberJoin` + one `SpaceJoins` object), and delete the remaining forwarding wrapper (`DefaultSpaceReconciler.kt:340-341`) that the previous review flagged twice but `cleanup.md` never mentions.
2. **Finish the read/name generalization** so `DefaultSpaceService` and `DefaultRoomService` share one space-room metadata helper, `DefaultSpaceReconciler.start` uses `controlRoomIds()`, and add the read-count guard test the prior M6 asked for (or record why it is deferred).
3. **Collapse the remaining duplicated orchestration** (auth/result helpers + `DefaultRoomService.publish` guard; image import/publish/refuse mapping between `SpaceService.setSpaceMedia` and `AccountService.updateProfile`; GUI account pickers/person rows/See-clearing) and reconcile the two small documentation/cleanup-claim gaps (`docs/modules/gui-api.md:94` `SpaceRoomView.accessBits`; `cleanup.md`'s "one candidate rule"/"Not done: nothing" wording).

No correctness-critical issue was found in this pragmatic pass beyond the pre-existing compaction risks the cleanup addressed; the priorities above are about removing the remaining "glued-on" paths and making the cleanup claims true in the tree.
