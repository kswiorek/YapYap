# Pragmatic Review — Spaces Implementation (duplication, wrappers, special cases)

**Date:** 2026-12-15  
**Repository:** `C:\prog\git\YapYap`  
**Scope:** Spaces implementation across the repository (core protocols, folds, stores, sync, runtime, GUI), with primary focus on:
- duplicated code between space and non-space paths
- unnecessary wrapper/adapter layers around existing structures
- special-case exceptions that bypass unified code paths
- documentation/design decisions that cause glue code or drift
- adjacent issues found while tracing space code

**Analysis only.** No source, test, or configuration files were modified. This report is the deliverable.

**Baseline context:** Existing review at `docs/modules/spaces/code-review-report.md` (2026-12-12) and designs in `docs/modules/spaces/spaces.md` / `docs/history/spaces/plan-C.md`. Many findings from that review have since been fixed or generalized (offer intake is synchronous, render CTE walks distinct roots, offer eviction exists, genesis ban bounds exist, `SpaceHistoryPush` was generalized into `RoomHistoryPush`). This review checks the current tree for what remains messy and for residue/regressions introduced by the generalizations.

---

## 1. Executive Summary

**Overall assessment: ⚠️ Mostly well-architected, but still contains significant "glued-on" surface and duplicate policy logic.**

The core decision to make spaces ordinary rooms and put judgment in the existing room fold (`R1–R13`) is sound and is reflected well in the code: the fold is unified, `SpaceDesiredState` is pure, `RoomFoldStore` commits in one transaction, and the former `SpaceHistoryPush`/`requestJoinSync` special cases were mostly generalized nicely.

However, the implementation still has several places where spaces are **a parallel layer** rather than a first-class part of the existing structures:

- **Critical correctness regression from a removed special case:** local `MemberJoin` no longer creates pending-sync rows for its missing parents, and `appendJoin` bypasses the ingest pipeline. The new `RoomHistoryPush` is the only delivery path; the documented "gap rows as backup" do not exist. The old `requestJoinSync` special case was removed, but its job was not replaced by the general orphan path.
- **Five consumers independently stitch standalone rooms and space rooms together** because `RoomService` and `SpaceService` expose two overlapping room models (`RoomDetails` vs `SpaceRoomView`). This produces duplicated room-list construction, duplicated titles/filtering, and a notification path that misses unlisted rooms.
- **Room capabilities and access policy are scattered as ad-hoc predicates** (`isControlRoom`, `holdsCalls`, `isStandalone`, `isLinked`, GUI archive masking, etc.) instead of one room policy/capability and one action-permission helper.
- **`DefaultRoomHistoryPush` re-implements room-fold membership semantics** by replaying raw events, instead of reading provenance from the fold. It already has edge-case drift.
- **`SpaceService` duplicates `RoomService` authorization/result/refusal plumbing** and adds three near-identical `Create*Result` wrapper types.
- **Duplicate policy constants and validation** exist across fold, desired state, GUI draft, metadata service, and room creation.

Counts by severity:

| Severity | Count |
|---|---:|
| Critical | 1 |
| High | 4 |
| Medium | 11 |
| Low | 6 |

---

## 2. Complexity Assessment

**Project scale (from `.maister/docs/project/`):**
- Pre-release v0.0.6, small trusted network of **20–40 people**, no servers, every device runs the same Kotlin core, framework-light core (`vision.md`, `roadmap.md`, `tech-stack.md`).
- Standards explicitly favor: **minimal implementation / no speculative abstractions**, **DRY**, **no unnecessary wrappers**, interface + `Default*` pairs, sealed vocabularies, and no extensions on owned types.

**Complexity introduced by spaces:**
- The base spaces commit (`8dc82dd0`) touched **175 files** (+19,407 / −1,387).
- The follow-up server-roles commit (`7f6d8df2`) touched **89 files** (+5,457 / −850).
- Measured new space core/runtime files alone are roughly **1.3k LOC**, plus **~3k LOC** of new GUI space/role files (`runtime/space`, `orchestrator/space`, `SpaceRepository`, `RoomFoldStore`, `DefaultRoomHistoryPush`, `MediaPush`, `SpacesController`, `SpaceDraft`, `managespace/*`, `createspace/*`).
- This is a large feature by any measure. The underlying model is sound, but the layer around it has accumulated wrapper surfaces and duplicate policy.

**Appropriateness judgement:** The **center** (room fold, desired state, reconciler, one store transaction) is appropriately simple. The **periphery** (room catalog views, capability checks, publish API, service result types, GUI cross-cutting glue) is more complex than the 20–40 user/trusted-network project needs and creates real duplication. This matches the user's concern: some "improvements"/fixes were implemented as special cases or parallel structures where a general room-level solution would be cleaner.

---

## 3. Key Issues Found

### Critical

#### C1. Join-history backup was lost when the join-sync special case was removed

**Locations:**
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/dag/DefaultDagEngine.kt:274-290` (`appendJoin` calls `store(...)` and discards its result)
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/dag/DefaultDagEngine.kt:308-390` (`store` builds orphan holds/`BecameOrphan` but does not emit anything itself)
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/sync/DefaultSyncCoordinator.kt:75-80` (`processBecameOrphan` only observes `pipeline.ingestResults`)
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/room/RoomEventProjector.kt:387-414` (`publishMemberJoin`/`publishControlJoin` no longer call `SyncCoordinator`; `appendJoin` only appends/folds/broadcasts)
- Stale comments: `RoomEventProjector.kt:180-181` ("Nobody pushes a room's history to its joiner, so the missing parents are asked of [candidates] at once"), `DefaultSyncCoordinator.kt:266-274` ("at once for a join's history nobody pushes")
- Design claim: `docs/modules/spaces/spaces.md:606-610` ("the joins' own gap rows keep the usual sync grace and are only the backup") and `docs/modules/spaces/spaces.md:483-490`.

**What changed:** In `8dc82dd0`, `RoomEventProjector.publishMemberJoin` called `syncCoordinator.requestJoinSync(...)` and `publishControlJoin` called `requestFrontierSync(...)`. The "Server roles" commit removed both calls and removed `requestJoinSync`, relying on the generalized `RoomHistoryPush` push path.

**Why this is a bug, not just cleanup:**
1. `publishMemberJoin` calls `dagEngine.appendJoin`, which stores the local join directly via `store`, **not** via `DefaultInboundMessagePipeline`. Therefore `DefaultSyncCoordinator` never sees an `IngestResult.BecameOrphan` for the local join and **mints no pending-sync rows** for its missing `parents`.
2. `RoomHistoryPush` only pushes when an *authorising* account's device folds the joiner `ACTIVE`. If that account (the inviter, or the owner for an open-space join) is offline/unreachable and never delivers the push, the joiner has **no backup** to pull the history from any other candidate.
3. The `firstAttemptAt` parameter added in `DefaultSyncCoordinator.kt:266-274,317` exists to distinguish "after grace" vs "at once for a join's history nobody pushes", but **all current callers** pass `clock.now() + orchestratorConfig.value.syncGracePeriod` (`DefaultSyncCoordinator.kt:140,239`). There is no immediate caller left.
4. The comments and docs now contradict the code: they say joiner gap rows exist as backup, and say "at once", but neither is true.

This is exactly the class of issue the user called out: removing a special-case fix without replacing it with a general path left both a correctness hole and contradictory comments.

**Impact:** A new space member can be stuck waiting for or never receiving control/room history if the authoriser's push does not arrive, even when other candidates hold the full history. This defeats the documented "backup" guarantee and reduces resilience compared with the earlier implementation.

**Recommendation:**
- Make local join storage flow through the same orphan-gap machinery as network ingest. E.g. have `DefaultDagEngine.appendJoin` return/emit its `IngestResult` (or add a small shared `storeAndReport` path) and have `DefaultSyncCoordinator` consume local join ingest results like any `IngestResult.BecameOrphan`; then `requestJoinSync` is genuinely unnecessary and the comments/docs become true.
- Alternatively, keep one generic `SyncCoordinator.requestFrontierSync(roomId, parents, candidates, immediate = true)` call from `appendJoin` (not a join-specific verb), preserving the backup.
- Remove the dead `firstAttemptAt` parameter/comments if no caller ever needs immediate start; otherwise give it an actual caller and test it.
- Add a regression test: join while the inviter is offline; assert pending-sync rows exist for missing parents and a non-inviter candidate can serve the history.

---

### High

#### H1. Two overlapping room models, stitched together in five places

**Locations:**
- Core DTO overlap:
  - `RoomDetails` — `core/.../runtime/room/RoomServiceTypes.kt:19-30` (`roomId`, `name`, `type`, `members`, `accessBits`, `hasNewerContent`)
  - `SpaceRoomView` — `core/.../runtime/space/SpaceServiceTypes.kt:54-66` (`roomId`, `name`, `type`, `accessBits`, `defaultRoleBits`, `archived`, `metadata`)
  - `DefaultSpaceService.detailsOf` — `core/.../runtime/space/DefaultSpaceService.kt:130-161` (populates `SpaceRoomView`, including `defaultRoleBits` at 142 and `archived = view.room.settings.archived` at 143)
- GUI merge points:
  - `composeApp/.../gui/state/SpacesController.kt:152-181` — calls `runtime.rooms.room(view.roomId)` for every space room and merges it into `SpaceRoomItem`
  - `composeApp/.../gui/screens/shell/MainShell.kt:264-293` — builds `spaceRooms`, `allItems`, `selectedSpaceRoom`, `selectedSpace`, `access` from two streams
  - `composeApp/.../gui/state/MessageNotifier.kt:76-90` — rebuilds its own `spaceRooms` map and title map
  - `composeApp/.../gui/state/TaskbarBadgeController.kt:16-17,36` — separately merges `items` + `spaces`
  - `composeApp/.../gui/screens/shell/ShellSelection.kt:14-26` + `SpacePane.kt` — operate on the merged `SpaceRoomItem` shape
- Dead/duplicated field: `SpaceRoomView.defaultRoleBits` is documented in `docs/modules/gui-api.md` and populated at `DefaultSpaceService.kt:142`, but production GUI never reads it (only `DefaultSpaceServiceTest.kt:1259` asserts it).
- Doc/code drift: `SpaceRoomView.archived` KDoc says "its own archive or the space's" (`SpaceServiceTypes.kt:62-63`), but core sets only the room's own setting (`DefaultSpaceService.kt:143`); the GUI repairs this in `SpacesController.kt:176` with `view.archived || details.archived`.

**Impact:**
- Every consumer of room lists must know the implicit merge rule (title from `SpaceRoomView.name`, type/access/members from `RoomDetails`, archive OR from two places, hidden/muted prefs) and they implement it slightly differently.
- This is why notification rules and taskbar rules are duplicated; it also caused the `archived` drift and makes `defaultRoleBits` a misleading dead public field.
- `docs/modules/gui-api.md` I17 decision ("`RoomService.rooms` keeps standalone rooms only; a space room is listed only where the member is ACTIVE in it") is the source of this fragmentation. The documentation could be changed to expose one room catalogue (with space context) instead of forcing every consumer to join two APIs.

**Recommendation:**
- Unify the room view at the core/GUI boundary. Two workable shapes:
  1. Extend `RoomDetails` (and `RoomService.rooms`) with `spaceId`, effective `archived`, and a `spaceName`/metadata projection, or provide one `RoomCatalog`/`RoomSummary` query that returns standalone + linked rooms with their scope; `SpaceService` then returns only space-level policy/members/roles and room ids/metadata.
  2. Keep services separate but make the GUI expose one derived `RoomListItem` stream (one controller that already resolves title, `RoomAccess`, hidden/muted, space suffix), and have `MainShell`, `MessageNotifier`, `TaskbarBadgeController`, and `ShellSelection` consume that single derived stream.
- Compute `SpaceRoomView.archived` as effective archive (`view.room.settings.archived || control.settings.archived`) in core, or remove the field and let the unified room view carry it once.
- Delete `defaultRoleBits` if no consumer needs it (likely remove it; role details already expose `roomBits` on `SpaceRoleView`).

#### H2. Room capabilities and action permissions are scattered as special cases; control-room typing still passes

**Locations:**
- `DefaultMessagingService.kt:245-265` (`setTyping` uses `canWrite`, which checks only ACTIVE + `WRITE`; no control-room/content check)
- `DefaultMessagingService.kt:267-268` (`isControlRoom` helper)
- `DefaultMessagingService.kt:341-380` (`sendMessage` has three separate refusal blocks: ACTIVE, `WRITE`, control room; logs/returns each inline)
- `DefaultMessagingService.kt:298-307` (`onTypingIndicatorReceived` checks ACTIVE + `WRITE` only)
- `DefaultMessagingService.kt:636-675` (`react`/`pin` use `markRefusal`, which checks ACTIVE, bit, `isControlRoom` at 672)
- `DefaultCallService.kt:842-843` (`holdsCalls` special-cases linked `TEXT_CHANNEL` via `spaceViews.isLinked`)
- `DefaultRoomService.kt:102-105` (`isStandalone` combines `spaceViews.control` + `spaceViews.isLinked`), `DefaultRoomService.kt:190-193` (`leaveRoom` calls `isLinked`), `DefaultRoomService.kt:140-187` (other membership mutators do not check the link rule at all)
- `RoomFold.kt:656-662` (`effectiveBits` gives admins/owner all `GRANTABLE_BITS`; control room archive masks nothing)
- `SpaceViewReader.kt:42-46` (`isLinked` builds a full `ControlView` + room member list per call)

**Problem:** "A control room carries no content" and "a linked text room holds no calls" are expressed by ad-hoc type/link checks at each call site instead of being part of one room capability/permission model. Because the fold grants owner/admins all content bits even in a control room (`RoomFold.kt:658-661`), `sendMessage` needs a separate `isControlRoom` check; `markRefusal` copies it; `setTyping`/`canWrite` **forgot it**, so an owner/admin can still broadcast typing indicators in a control room (and receivers accept them, since `onTypingIndicatorReceived` also lacks the control check). This is a concrete divergence caused by distributed checks.

**Impact:** Behavioral inconsistency (typing in a room that "carries no content"), repeated link-rule work in hot paths (`DefaultRoomService.refreshRooms`, call presence, leave), and high risk that a future room type/bit forgets one of the checks. It also makes tests for one path pass while another path violates the same rule.

**Recommendation:**
- Model room capabilities once, e.g. `RoomCapabilities` / `RoomPolicy` derived from `Room` + link rule: `hasContent`, `holdsCalls`, `isControl`, `isLinked`, `effectiveAccess(member)`.
- For the content rule, the cleanest general fix is in the fold: make `effectiveBits` for `SPACE_CONTROL` exclude content bits (only `READ`), while `effectiveAdmin` continues to govern structural control-room events. Then ACTIVE + bit checks naturally refuse send/react/pin/typing in control rooms for everyone (including admins).
- Replace the four ad-hoc checks with one `contentRefusal(roomId, bit): SendRefusal?` (and use it in `sendMessage`, `react`, `pin`, `setTyping`, and the receiver-side typing check). Keep the guard in one file.
- Add tests: control-room `setTyping`, control-room send/react/pin for owner/admin/member, and typing receiver drop.

#### H3. `DefaultRoomHistoryPush` duplicates fold membership semantics and already drifts

**Locations:**
- `core/.../sync/DefaultRoomHistoryPush.kt:74-99` (`onMemberAdded` loads and decodes the whole room before checking pusher)
- `DefaultRoomHistoryPush.kt:112-153` (`traceMembership` replays raw `RoomEventPayload` events to compute activator, authorisers, last removal)
- `DefaultRoomHistoryPush.kt:156-166` (`closureOf` re-implements ancestry closure using `StoredMessage.payload.prevIds`)
- Fold rules being duplicated/drifted:
  - `RoomFold.kt:324-338` (`onMemberInvite` ignores invites when target is ACTIVE/BANNED/non-member states; writer path)
  - `DefaultRoomHistoryPush.kt:132-133` (`MemberInvite` unconditionally records the author as an inviter, even if the target is already ACTIVE/BANNED)
  - `DefaultRoomHistoryPush.kt:144-150` (`MemberRemove`/`MemberBan` handling for active/inviter state is simplified and does not model `INVITED` withdrawal, `MemberUnban`, or invite invalidation exactly like the fold)
  - `DefaultRoomHistoryPush.kt:81-85` → `traceMembership` decodes every room event on every device for every `MemberAdded`, before `isPusher` rejects non-pusher devices.

**Problem:** The fold already knows who became ACTIVE and why. Instead of keeping that provenance (or exposing it through a small pure projection), the sync layer walks and decodes the entire room again with a second implementation of membership rules. That is both duplicated domain logic and a correctness hazard when new event kinds/statuses are added (the roles/ban/invite features already changed this area). The doc says "the fold keeps neither" (`DefaultRoomHistoryPush.kt:33-36`); that is a design choice that forces duplication and should be reconsidered.

**Impact:** Subtle wrong-pusher cases (stale inviter set after invite-while-active / ban / unban), expensive full-room scan on every device per membership change, and future event kinds will silently make the push path wrong unless this replay is updated in lockstep with the fold.

**Recommendation:**
- Have the fold output a small `MembershipProvision` (activator node, authoriser account(s), last removal node) per member whose status changed, and put it on `RoomStateChange.MemberAdded` / a projector map. Keep the heavy scan out of the common path; only the authorising account's device should push.
- While migrating, at minimum refactor `traceMembership` to call a shared pure helper used by the fold or document/test it as a mirror; fix the `MemberInvite`-while-active and ban/unban edge cases.
- Reuse the existing graph closure/organization helpers instead of a private `closureOf` if possible.

#### H4. `SpaceService` duplicates `RoomService` plumbing and adds unnecessary result wrappers

**Locations:**
- `core/.../runtime/space/SpaceServiceTypes.kt:79-104`:
  - `SpaceEventOutcome` (`Published` / `Refused`)
  - `CreateSpaceResult` (`Created(spaceId)` / `Refused`)
  - `CreateRoleResult` (`Created(roleId)` / `Refused`)
  - `CreateSpaceRoomResult` (`Created(roomId)` / `Refused`)
- `core/.../runtime/space/DefaultSpaceService.kt`:
  - `Gate`/`authorize`/`act`/`actWriting` at `576-631`
  - `createRoom` at `204-224` bypasses `act` and duplicates `authorize` + `FrontierUnavailable` handling
  - `createSpace` at `181-202` and `createRole` at `333-347` manually convert refusals into the separate `Create*Result` wrappers
  - `shareOffer` at `426-433` re-reads `views.control(spaceId) ?: gate.control` even though `gate.control` was just authorized and nothing wrote in between (`431`)
- `core/.../runtime/room/DefaultRoomService.kt:205-240` duplicates the same authorization pattern (`checkAdmin`/`localActiveRow`/`publish` with `DagException.FrontierUnavailable`)
- `composeApp/.../gui/copy/RefusalText.kt:80-110,131-154` maps both `RoomEventRefusal` and `SpaceEventRefusal`, with overlapping values (`NotMember`, `NotAdmin`, `OwnerIrrevocable`, `InvalidSuccessor`, `RoomNotFound`, `UnknownAccount`/`UnknownMember`, `HistoryIncomplete`/`NotReady`)
- `composeApp/.../gui/state/SpacesController.kt:185-218,289-305` repeats three near-identical `when` blocks for `CreateSpaceResult`, `CreateSpaceRoomResult`, `CreateRoleResult`

**Problem:** Every create method invents a new sealed result wrapper with the same `Created(id) / Refused(reason)` shape, and the GUI repeats the same switch/handling. `DefaultSpaceService` also duplicates `RoomService`'s authorization/exception-to-refusal plumbing. These wrappers are not adding readability; they are boilerplate around a single outcome shape.

**Recommendation:**
- Replace the three create result types with one generic public result, e.g. `SpaceResult<out T>` / `SpaceOutcome<Created>` where `Created(val value: T)` (or reuse `SpaceEventOutcome` with a `Created` payload), or keep `CreateResult<T>` once. This removes ~30 lines of duplicate vocab/types and three GUI switch blocks, and keeps `RefusalText` mapping in one place.
- Generalize `DefaultSpaceService.act` to a result-returning helper (`actResult<Result>(..., map)`), and have `createRoom`/`createSpace`/`createRole` flow through it so `authorize` + `FrontierUnavailable` + refresh handling exist once. `createLinkedRoom` should not catch its own `FrontierUnavailable` separately (`DefaultSpaceService.kt:219-223`).
- Remove the redundant `views.control(spaceId)` re-read in `shareOffer`.

---

### Medium

#### M1. Duplicated bit-set constants and duplicated room-creation policy

**Locations:**
- `GRANTABLE_BITS` / same semantic set defined independently:
  - `core/.../fold/room/RoomFold.kt:30`
  - `core/.../orchestrator/space/SpaceDesiredState.kt:17`
  - `composeApp/.../gui/state/SpaceDraft.kt:15` (`SEE_DEPENDENT`)
  - `composeApp/.../gui/screens/createspace/CreateSpaceRoomDialog.kt:66-67` (hard-coded removal of `REACT`/`PIN` for voice rooms)
- Room creation policy duplicated:
  - `SpaceDesiredState.desiredRoom` at `core/.../orchestrator/space/SpaceDesiredState.kt:45-91` computes member status/admin/extra bits, `defaultBits`, `joinPolicy`, `archived`
  - `DefaultSpaceService.createLinkedRoom` at `core/.../runtime/space/DefaultSpaceService.kt:232-268` recomputes `genesisMembers`, `bans`, `defaultBits`, `joinPolicy`, `archived` manually (`236-249`)
  - `DefaultRoomService.createRoom` at `core/.../runtime/room/DefaultRoomService.kt:125-138` has another genesis construction path

**Problem:** The genesis for a new space room does not simply come from the desired-state rules. For example, `genesisMembers` includes only owner/author/admins (plus everyone if the default role reads), so non-admin members who read only through a custom role are **not** in the genesis and are added later by the reconciler. Settings and bans are duplicated formulas that currently agree but must be kept in sync by hand. On create-with-many-members, the declarative desired state and the imperative creation path encode the same rules twice.

**Recommendation:**
- Extract one shared `AccessBits.grantable`/`RoomAccessBits` concept in core (public if GUI needs it) and use it in fold, desired state, GUI draft, and creation dialog.
- Make `createLinkedRoom` ask `SpaceDesiredState` for the initial member set/settings. Since room id derives from genesis, split `desiredRoom` into a pure part that takes a `RoomId`-agnostic `roomAccess` input (or compute desired state for a virtual room with the requested `bits`) and reuse it for genesis members/bans/settings. Test that a freshly created room's genesis equals the desired state.
- Consider a shared `RoomCreation`/`RoomGenesisDraft` factory used by both `DefaultRoomService` and `DefaultSpaceService` (owner/space/settings/bans/members all optional defaults).

#### M2. Metadata validation and budget logic duplicated three ways

**Locations:**
- `DefaultSpaceService.metadataRefusal` (`core/.../runtime/space/DefaultSpaceService.kt:395-403`) and `nameProblem` (`405-406`)
- `DefaultAccountService.validateText` (`core/.../runtime/account/DefaultAccountService.kt:189-197`)
- Fold/projector commit logic:
  - `RoomEventProjector.metadataReplacement` (`core/.../fold/room/RoomEventProjector.kt:806-820`)
  - `DefaultGlobalEventProjector.accountMetadataOf` (`core/.../fold/global/GlobalEventProjector.kt:661-676`)
  - `RoomFold.entriesHaveShapeProblems`/`hasShapeProblems` (`core/.../fold/room/RoomFold.kt:758-762`)

**Problem:** "Check shape, name separately, exclude name from budget, admit within budget, refuse if any field dropped" is implemented with slightly different null/name semantics in every writer. `hasEntryShapeProblems(allowNullValues = ...)` is reused, which is good, but the surrounding "name first + budget" rules are copied. The fold also applies the same rules for commit.

**Recommendation:** Add one metadata-validation/budget helper (e.g. `validateTextDiff(entries, requireName: Boolean, allowNullValues: Boolean)` returning a typed problem, and `commitEntries(name, others, budget)`) and have both services and both projectors call it. Keep the fold's own shape check as the authoritative one but share the rule functions.

#### M3. Role metadata subject is not scoped by space

**Locations:**
- `Metadata.sq:8-16` `metadata_entries` PK `(subject_kind, subject_id, entry_key)` and `Metadata.sq:17-28` `media_refs` PK `(subject_kind, subject_id, media_key)` — `scope_room_id` is not part of the key
- `core/.../orchestrator/metadata/MetadataTypes.kt:37-40` `MetadataSubject.Role(roleId)` carries only the role id
- `RoomEventProjector.spaceCommit` writes role metadata scoped to the control room (`RoomEventProjector.kt:778-781`) via `replaceNow`, which deletes by `(subject_kind, subject_id)` (`MetadataRepository.kt:82-97`)

**Problem:** `RoleId` is client-generated random (`DefaultSpaceService.kt:338`) and only guaranteed "never reused" by honest clients. Two spaces can create roles with the same UUID (collusion, copied client, or a malicious admin); both control rooms then write `MetadataSubject.Role(roleId)`, and `replaceNow` deletes/replaces the other space's rows. The doc says role metadata is "scoped to the control room" (`docs/modules/spaces/spaces.md:997-999`), but the storage key ignores `scope_room_id`, so the scope is only a column, not identity.

**Recommendation:** Make the role subject space-scoped: either include `scope_room_id` in the primary key for entries/media, or encode the subject id as `spaceId + roleId` (or add a `SpaceRole(spaceId, roleId)` subject kind). Do the same for any future subject whose id is not globally unique. This also makes `metadataReplacement` self-describing.

#### M4. `AccessBits` extensibility promise does not match its writer

**Locations:**
- `core/.../protocol/AccessBits.kt:44-46`: `of(bits)` returns `normalized(byteArrayOf(AccessBit.maskOf(bits).toByte()))` — **one byte only**
- `core/.../protocol/ProtocolTypes.kt:54-66`: `AccessBit.mask` is `1 shl index` (`Int`), `maskOf` folds into `Int` (32 bits max)
- `core/.../protocol/ByteReaderWriter.kt:281`: `MAX_ACCESS_BIT_BYTES` = 32 (up to 256 bit indices)
- `docs/modules/spaces/spaces.md` R15 (`lines 353-361`): a new bit is added "by assigning the next index"; decoding accepts up to `MAX_ACCESS_BIT_BYTES` and unknown bits; storage keeps known bits as integer masks

**Problem:** The decoder preserves arbitrary bit strings, but the encoder can never write a bit beyond index 7: `maskOf({index 8})` is `256`, `.toByte()` is `0`; likewise `AccessBits.of` collapses every multi-byte value to one byte. Storage uses `Int` masks (`RoomRepository.kt:272,286,287`, `SpaceRepository.kt:105`) so indices >31 would also break. Adding the next bit (per R15) silently loses it when encoded. `RoomRepository.accessBitOf` (`RoomRepository.kt:346`) throws on any unknown bit row, which conflicts with "unknown bits are kept" if a DB ever contains a future boundary.

**Recommendation:** Implement `AccessBits.of` by computing `byteCount = (maxIndex / 8) + 1` and setting bits into a `ByteArray`, not `.toByte()`. Either widen the storage/mask helpers to `Long`/array or document and test the practical limit. Add tests for bit 8 and bit 200 encode/decode/re-encode. This turns R15 from an aspiration into a real rule.

#### M5. Archive masking and effective access are duplicated across core and GUI

**Locations:**
- `RoomFold.effectiveBits` masks content bits on archived ordinary rooms (`RoomFold.kt:656-662`)
- GUI `RoomAccess` re-masks again (`composeApp/.../gui/state/RoomAccess.kt:20-24`)
- `SpacesController.kt:176` passes `archived = view.archived || details.archived` because `SpaceRoomView.archived` (`SpaceServiceTypes.kt:62-63`, `DefaultSpaceService.kt:143`) omits the space archive
- `DefaultMessagingService` send/react/pin only inspect `own.accessBits` (`DefaultMessagingService.kt:357,672`); space archive reaches room settings only after a reconciler pass

**Problem:** Archive policy is implemented in the fold (room archive), in `SpaceDesiredState` (space archive → desired room archive), and in GUI `roomAccess` (OR of both). That duplication is why `SpaceRoomView.archived` is half-correct and why there is a transient window where core may still allow `WRITE` while GUI shows the room read-only after archiving a space (until the reconciler applies the room archive). Two places also means a future masking rule can diverge.

**Recommendation:** Choose one owner of effective archive: either (a) store/apply desired archive synchronously enough for core checks or expose `RoomAccess`/effective bits from core that already includes space archive from the control view, or (b) make `SpaceRoomView.archived` effective and have GUI use `RoomAccess.from(bits, archived)` once. Remove the double masking in `roomAccess`/`SpacesController` and the compensating OR.

#### M6. Link-rule evaluation performs repeated full reads; `isLinked` recomputes control twice in `DefaultRoomService`

**Locations:**
- `SpaceViewReader.kt:19-29` (`control` reads room, members, full catalog, computes defaultRoleId via suspend crypto hash every call)
- `SpaceViewReader.kt:42-46` (`isLinked(room)` loads `control(spaceId)` and full room member rows, then calls `SpaceDesiredState.linkedRooms` on a list of one)
- `DefaultRoomService.kt:91-105` (`refreshRooms` calls `isStandalone` for every chat room; `isStandalone` calls `spaceViews.control(spaceId)` and then `spaceViews.isLinked(room)`, which calls `control(spaceId)` **again**)
- `DefaultRoomService.kt:190-193` (`leaveRoom` calls `isLinked`)
- `DefaultCallService.kt:842-843` (`holdsCalls` calls `isLinked` on join/presence checks)
- `DefaultRoomService.kt:189-193`: link check exists only in `leaveRoom`; `addMember`/`removeMember`/`grantAdmin`/`revokeAdmin` (`140-187`) do not apply the same guard.
- `RoomEventProjector.kt:296-300` (`chatRoomsControlFirst`) does `roomOf` per room on every boot/global commit; minor adjacent.

**Impact:** On every room/state refresh, for each room claiming a space the device performs multiple `control` reads (member list + catalog + linked rooms + members of every room of that space). For a space with M rooms, `refreshRooms` is effectively O(M²) DB reads; call presence and leave add more. This is developer-hostile and waste in a small-network device that should stay lightweight. Also the inconsistent `RoomService` guard is a special-case exception (see separate M7).

**Recommendation:**
- Give `SpaceViewReader` an overload `isLinked(control: ControlView, room: Room)` and pass/cache the already-loaded control view; `DefaultRoomService.isStandalone` should load control once, not twice.
- Cache or compute `defaultRoleId` without re-hashing on every read (e.g. a pure/in-memory map by `SpaceId`, or store it in `ControlView` and compute once per space).
- Consider a single `RoomLinkIndex` derived per projector change (or a stored link projection) used by room service, call service, and messaging capability checks, instead of repeated `linkedRooms` scans.
- Add an integration/repository read-count guard or at least a unit test around `isStandalone`/`refreshRooms` to prevent regression.

#### M7. `RoomService` membership ops bypass space policy (only `leaveRoom` checks the link rule)

**Locations:**
- `DefaultRoomService.kt:140-187` (`addMember`, `removeMember`, `grantAdmin`, `revokeAdmin`: check `roomOf != null`, `checkAdmin`, account existence, then publish — no link/control check)
- `DefaultRoomService.kt:189-193` (`leaveRoom` refuses linked rooms with `RoomEventRefusal.SpaceRoom`)
- `DefaultRoomService.kt:125-138` (`createRoom` creates standalone; fine)
- `DefaultSpaceService.kt` has parallel `invite`, `kick`, `ban`, `unban`, `grantAdmin`, `revokeAdmin` for the space control room.

**Problem:** R9 ("no single-room leave") is enforced only in `leaveRoom`; a caller can use `RoomService.addMember/removeMember/grantAdmin/revokeAdmin` on a linked space room or on a control room. For linked rooms this writes an event contrary to the space policy (the reconciler may undo it on its next pass); for a control room it can alter space adminship through a different service path with different immediate behavior. GUI currently hides these actions for space rooms, but the public API boundary is inconsistent.

**Recommendation:** Apply one policy guard to all `RoomService` membership mutators: either refuse any linked room / `SPACE_CONTROL` room consistently (`RoomEventRefusal.SpaceRoom` or a dedicated refusal), or route space-room member operations through the same space-policy/reconciler path. Add API tests that `addMember`, `removeMember`, `grantAdmin`, `revokeAdmin` on a linked room behave like `leaveRoom` (or are explicitly documented as allowed/ignored).

#### M8. GUI room list/notification/taskbar duplicate merging and miss unlisted rooms

**Locations:**
- `SpacesController.kt:124-147,152-181` rebuilds `buildItems` by sequentially calling `runtime.rooms.room` + `readPreview` for every space room on every `previewTick` (it uses `collectLatest`, which prevents queued rebuilds but not full rebuild per message)
- `RoomsController.kt:57-86` extracts shared `roomListItem`/`readPreview` (good), but `SpacesController` still has its own loop/merge
- `MessageNotifier.kt:67-90`: `audible` checks `rooms.value` only for type `UNSUPPORTED` (`74`); `roomTitles` combines `rooms` and `spaceRooms` (`76-78`); space suffix (`86-90`)
- `TaskbarBadgeController.kt:16-17,36` separately composes standalone `items` and space rooms
- `MainShell.kt:264-293` separately composes `allItems`, `spaceRooms`, selected space, access
- `DefaultRoomService.kt:102-105` hides a room claiming a space whose control room is not committed (`isStandalone` returns false); `MessageNotifier` has no equivalent filter, so a message in such an unlisted/broken room can still notify with an empty title (the old review W6 class).

**Problem:** There are at least four independent places that answer "what rooms exist, what are their titles, are they muted/hidden". They can disagree, and in the unlisted-room case the notifier intentionally/accidentally doesn't know the room yet still raises a notification (blank title, no space suffix). The controller rebuild cost is also repeated on every incoming message.

**Recommendation:**
- Make one derived room-list/state layer (e.g. `RoomCatalogState` in `gui/state`) that merges `rooms.rooms` and `spaces.spaces`, resolves titles/access/hidden, and exposes a flat `rooms` + `spaces` view. `MessageNotifier`/`TaskbarBadgeController`/`MainShell` consume that, not raw core flows.
- In `MessageNotifier`, only notify for rooms present in the catalog (or resolve the link rule/room existence) so unlisted/broken-link/control rooms cannot notify with empty titles; check hidden/muted through the same derived selector.
- Make `SpacesController` refresh only changed rooms (per-room flow / `combine`/`collectLatest` keyed by room id, or reuse `RoomsController`'s item builder over a combined room flow).

#### M9. Dialog/form and profile modules duplicate existing chrome/constants

**Locations:**
- Duplicated dialog skeleton (`ScrimOverlay` + `YapDialogCard` + header/close + footer cancel/create): `CreateSpaceDialog.kt:42-95`, `CreateSpaceRoomDialog.kt:58-155`, `SpaceInviteDialog.kt:53-137`, existing `CreateRoomDialog.kt:56-...`
- Duplicated `DESCRIPTION_KEY`/`NAME_KEY` constants: `SpaceDraft.kt:11-12`, `SpaceProfileModal.kt:56`, `SpaceRoles.kt:13-28`
- `SpaceProfileModal.kt:75-170` duplicates banner/icon/ring layout constants from account profile components (`ProfileCard.kt:29-...` `ProfileBanner`), instead of reusing a generalized icon/banner component
- `CreateSpaceRoomDialog.kt:80-130` re-declares bit toggles/options that also exist in `RoleAccessMatrix.kt:35-50`

**Impact:** UI drift risk and added LOC for no product gain; future dialog styling changes need 4 edits. Low-to-medium DX cost.

**Recommendation:** Add one `YapFormDialog`/dialog header+footer helper or compose existing primitives, centralize space metadata keys in one GUI object (or reuse core metadata key constants), and generalize `ProfileBanner` to accept an arbitrary icon slot (account avatar or space icon).

#### M10. Dead code and test-only production APIs

**Locations:**
- `SpaceRepository.spacesLinking` — `core/.../store/SpaceRepository.kt:61,136-139`; SQL `Space.sq:116-117`; only `FakeSpaceRepository`/`SpaceRepositoryJvmTest` call it.
- `SpaceRepository.deleteOffersOf` — `SpaceRepository.kt:74,169-171`; SQL `Space.sq:133-134`; only tests.
- `SpaceRoomView.defaultRoleBits` — `SpaceServiceTypes.kt:61`; populated at `DefaultSpaceService.kt:142`; only test assertion (`DefaultSpaceServiceTest.kt:1259`).
- `RoomRepository.boundariesOf` — `RoomRepository.kt:132,303-307`; SQL `Room.sq:156`; only tests/fixtures call it.
- `DefaultSpaceReconciler.hasOutstandingJoin` wrapper — `DefaultSpaceReconciler.kt:346-347` only forwards to top-level helper; a private method with repos captured or direct calls would suffice.
- `DefaultSpaceService.shareOffer` redundant `views.control(spaceId) ?: gate.control` — `DefaultSpaceService.kt:431` (no write between authorize and body).

**Impact:** Violates `minimal-implementation.md` ("Unused Code Is Debt"), creates dead public/shared API, and makes future readers think these paths are used.

**Recommendation:** Delete methods/queries/field or add the real caller; if a test-only query is needed, move it to the fixture-level query set or explicitly mark/limit it. Remove the redundant wrapper/re-read.

#### M11. Two `publish*Join` methods and divergent join candidate computation

**Locations:**
- `RoomEventProjector.publishMemberJoin` (`core/.../fold/room/RoomEventProjector.kt:387-395`) and `publishControlJoin` (`397-406`) are identical except for wrapping `SpaceId.roomId`; both delegate to `appendJoin` + `logJoin`.
- `DefaultSpaceReconciler.joinHeldRoom` builds candidates as `offer.candidates + view.members(ACTIVE)` (`DefaultSpaceReconciler.kt:294-296`) while `joinFromOffers` uses only `offer.candidates - local` (`329`); two join paths in one class compute candidates differently.
- `DefaultSpaceReconciler` uses a private forwarding wrapper `hasOutstandingJoin` (`346-347`).

**Recommendation:** Collapse `publishControlJoin` into `publishMemberJoin(spaceId.roomId, ...)` (or make one delegate to the other and keep only one implementation), extract one `joinCandidates(offer, roomView)` helper used by both join paths, and remove the forwarding wrapper.

---

### Low

#### L1. Stale comments and docs after generalizing history push / sync

- `RoomEventProjector.kt:180-181` still says no one pushes room history, and missing parents are asked "at once"; contradicted by `DefaultRoomHistoryPush` and by the fact sync rows wait grace.
- `DefaultSyncCoordinator.kt:266-274` says "at once for a join's history nobody pushes", but no caller passes an immediate `firstAttemptAt` (all callers compute `now + syncGracePeriod` at 140/239).
- `DefaultSpaceService.kt:57-58` says "genesis, access entry and link are written here, the rest is the reconciler's", but `createLinkedRoom` also writes extra `MemberAdd`s (261) and `MemberBan`s (264).
- `docs/modules/spaces/spaces.md:606-610` claims join gap rows keep usual grace as backup; code currently has no join gap rows (see C1).
- `SpaceRoomView.archived` KDoc says own or space archive (`SpaceServiceTypes.kt:62-63`), but core populates only room archive (`DefaultSpaceService.kt:143`).

**Recommendation:** Update comments/docs in the same change as the code fix; prefer one comment near the unified path instead of duplicated explanations.

#### L2. Doc/design-induced "See gates everything" GUI rule is not in core policy

**Locations:** `SpaceDraft.kt:21-25,78-92` (GUI clears `WRITE/REACT/PIN` when `READ` is turned off; `bitEnabled` uses `role.sees || defaultRole.sees`), while `SpaceDesiredState.desiredRoom` (`SpaceDesiredState.kt:45-91`) simply unions role bits and `RoomFold` accepts arbitrary `SetAccess`/`SpaceRoomAccessSet`. `docs/modules/spaces/spaces.md` C.7/C2 as-built only says union, no deny/ordering; the See-gate is not stated there.

**Impact:** A modified client/API can create a role with `WRITE` but no `READ` (or a default role with bits under no `READ`), and core will grant those bits to anyone who reads through another role; GUI hides this state. The UI rule is sensible but currently a GUI-only policy that is not documented or enforced by the fold/service. It also duplicates bit dependency knowledge in the GUI.

**Recommendation:** Decide where the rule belongs: either enforce in `RoomFold`/`SpaceDesiredState` (e.g., intersect role bits with `READ` presence per room) and document in `spaces.md`, or document it as a GUI editing convention and test core behavior explicitly. In either case, derive the dependent-bit set from one shared core constant, not a GUI-local `SEE_DEPENDENT`.

#### L3. `RoomEventProjector` publish surface mirrors every wire kind

**Locations:** `RoomEventProjector.kt:151-221` declares ~20 publish methods; implementations `435-499` are mostly one-line `publishEvent(...)` wrappers (role kinds `456-481`, space kinds `435-454`, member kinds `332-381`). Good centralization exists in `publishEvent`/`publishNode`, but the interface is now almost a 1:1 mirror of `RoomEventPayload` kinds.

**Recommendation (optional):** Keep typed methods that carry side effects (courtesy push, media push, cause), but consider a generic `publishSpaceEvent(spaceId, event)` for pure control-room role/space events, or group role methods behind a small `publishRole(event)` to reduce interface surface and test doubles (`NoopRoomEventProjector` grew many methods). Low priority; standard may prefer explicit methods.

#### L4. Minor repeated reads / wrappers

- `DefaultSpaceReconciler.hasOutstandingJoin` forwarding wrapper (`346-347`) and `SpaceViewReader.defaultRoleId` re-hashing per call (`SpaceViewReader.kt:24`) — see M6.
- `DefaultSpaceService.detailsOf` reads room metadata and each linked room's members for every space refresh (`DefaultSpaceService.kt:130-161`); `RoomEventProjector.spaceCommit` rebuilds metadata replacements for every linked room and role on every control commit (`RoomEventProjector.kt:763-800`) even when unchanged; `MessageNotifier`/`SpacesController` rebuild loops — performance nits for 20–40 users, worth noting but below critical.
- `DefaultRoomService.refreshRooms` and `RoomEventProjector.chatRoomsControlFirst` both iterate all rooms calling `roomOf` one by one (`DefaultRoomService.kt:91-95`, `RoomEventProjector.kt:296-300`); could select control room ids directly (repository already has `controlRoomIds()`).

#### L5. Logging vocabulary and `SpaceReconciled` reuse

- `DefaultSpaceService.start` logs refresh failures under `LogEvent.SPACE_RECONCILED` (`DefaultSpaceService.kt:88-96`), and `reconcile` uses the same event (`634-640`); `DefaultSpaceService.invite`/history push semantics are not reflected in event names. Minor observability/DX issue; add `SPACE_LIST_REFRESHED`/reuse appropriate event or document.

#### L6. `RoomAccess.READ_ONLY` and `RoomAccess.archived` semantics

- `RoomAccess.READ_ONLY` has `archived = false` (`RoomAccess.kt:16`); callers use it as fallback when no room selected (`MainShell.kt:290-293`), which is fine for UI, but name suggests archived may be meaningful. Not a bug; just easy to misread. More important is M5's duplicate masking.

---

## 4. Developer Experience

### What works well (keep)
- **Unified room fold** (`RoomFold.kt`) for all rooms, with pure `RoomWalk` and `SpaceState`; `RoomFoldStore` writes the fold in one transaction (`RoomFoldStore.kt:70-92`), fixing I4.
- **Pure desired state and corrections** (`SpaceDesiredState.kt`) makes convergence tests and reasoning straightforward; `DefaultSpaceReconciler` uses it consistently.
- **Shared codecs/constants:** `MetadataEntries.kt` for entries/media encoding and shape checks; `AccessBits.kt`; `RoomSettingEntries.kt` centralizes setting encoding; `MediaPush.kt` shared by global and room projectors; `DefaultRoomHistoryPush` replaced the space-specific history push and removed the sync special-case verb.
- **Offer intake** is synchronous with `Processed`/`NotReady` verdict (`SpaceOfferIntake.kt`, `DefaultSpaceOfferInbox.kt:67-98`); avoids the earlier ACK-before-store bug.
- **GUI extraction** `roomListItem`/`readPreview` in `RoomsController.kt:57-86` is a good pattern; extended to space rooms it would remove more duplication.

### Friction points
1. **Two room models + five merge sites** (H1/M8): an engineer adding a new room surface has to know which service to call, how to merge titles/access/archive, and where notifier/taskbar/shell differ. That is the largest DX drag.
2. **Room capability checks are folklore** (H2/M7/M6): `isControlRoom`, `holdsCalls`, `isStandalone`, `isLinked`, `spaceViews.control` each encode part of a room's nature. A new developer must find all of them and remember e.g. typing misses one.
3. **Publish/service wrapper boilerplate** (H4/L3): adding a new room event requires a projector method (~1 line), a repo/service method, a refusal value, a `Create*Result`-style wrapper, a GUI switch, and a `RefusalText` mapping. Some ceremony is project standard (sealed vocabularies, interface + Default), but the `Create*Result` triple and duplicated `when` blocks are pure ceremony.
4. **Duplicate validation/budget rules** (M1/M2): small-message metadata changes touch account service, space service, both projectors, and fold shape rules; easy to miss one.
5. **Dead APIs and stale comments** (C1/M10/L1): historically grown from superseded designs (`spacesLinking`, `deleteOffersOf`, `defaultRoleBits`, `firstAttemptAt`); they make readers spend time deciding if they are load-bearing.
6. **No intrusive automation found:** background reconciler/offer inbox/history push follow the composition-root pattern (`OrchestratorRuntime.kt:285-301`) and are cancelled on stop. Good. The dynamic wakeups are bounded by `passMutex`/`stop`; no developer-control problem.

---

## 5. Requirements Alignment

### Alignment with design
- **R1–R13 / plan C:** Strong alignment:
  - Spaces are `SPACE_CONTROL` rooms, space rooms are ordinary rooms with genesis `spaceId`; the link rule lives in `SpaceDesiredState.linkedRooms` and is reused by `SpaceViewReader`/reconciler/service.
  - One fold handles every room; control vocabulary and roles are folded in `RoomFold` (no second evaluator).
  - Desired state is pure; reconciler writes only authoritative corrections; stale-cause and grace handling are implemented.
  - Offers are stored synchronously; history push was generalized to `DefaultRoomHistoryPush`.
  - Actions follow control-first order in `DefaultSpaceService` (`actWriting` calls reconcile after publish); room creation is the inverse order as specified.
- **Metadata A2/A4/I2:** Shared `metadata_entries`/`media_refs` tables and `MediaPush`/`FilePullCoordinator` reuse are aligned. The role subject scope gap (M3) and duplicated validation (M2) are implementation challenges, not a rejection of the design.

### Mismatches / requirement inflation
1. **Join backup promise not met** (C1): `spaces.md` R10/history sections promise joiner gap rows as backup; code has no local-join pending sync rows. Either implement the general ingest path or correct the documentation and accept the reduced resilience.
2. **`SpaceRoomView` contract vs code** (H1/M5): `archived` and `defaultRoleBits` fields promise things the core doesn't actually provide/consume. The I17 decision to split `rooms` vs `spaces` APIs causes GUI-level re-composition; changing the GUI API docs to expose one room view would simplify both core DTOs and GUI.
3. **R15 extensible bits vs 1-byte writer** (M4): the docs promise arbitrary next bit index; `AccessBits.of` and `Int` masks only handle bits 0–7/31. Either implement general bit arrays or narrow/document the practical limit (but then the design's "new bit needs no schema change" becomes misleading for codec/storage).
4. **R19/role metadata scope** (M3): "scoped to the control room" is only a column; not part of identity. Needs a schema/key correction or a documented global uniqueness requirement for RoleId.
5. **See-gate** (L2): GUI policy constrains edits in a way core/design doesn't describe; either document as UI convention or implement in core.

### Requirement inflation / over-engineering assessment
- `SpaceDraft` (255 LOC) + `SpacesController.saveSpace/writeDiff/SaveProgress` (~100 LOC) implements partial-failure retry/rebased diff, role ordering with fractional keys (`RoleOrder`, 97 LOC), and role member picker (206 LOC). This is substantial for a 20–40 user trusted network, but the UI/role requirements are genuinely elaborate (C2/C3); the complexity is localized and testable. The only concern is that this adds another source of truth for role metadata keys/shape vs core; centralize constants and consider simplifying `SaveProgress` only if partial save is not a user-facing requirement.
- `MemberPicker` (206 LOC) and `RoleAccessMatrix`/`RolePane` are feature-rich but not over-engineered per se. `SpaceProfileModal` duplicating `ProfileBanner` is avoidable.

---

## 6. Context Consistency

**Duplicated concepts / contradictory duplicates:**
| Concept | Copies | Notes |
|---|---|---|
| `GRANTABLE_BITS` (WRITE/REACT/PIN) | `RoomFold.kt:30`, `SpaceDesiredState.kt:17`, `SpaceDraft.kt:15`, `CreateSpaceRoomDialog.kt:66-67` | One core helper; see M1 |
| Room name/title resolution | `RoomsController` (`roomTitle`/`roomListItem`), `SpacesController.buildItems`, `MessageNotifier.roomTitles`, `MainShell.allItems` | Merge into one room catalog; see H1/M8 |
| Room archive/access masking | `RoomFold.effectiveBits`, `SpaceDesiredState`, GUI `roomAccess`, `SpacesController` OR, `MessageNotifier` hidden/muted | One owner; see M5 |
| Room membership rules | `RoomFold` handlers, `DefaultRoomHistoryPush.traceMembership`, `DefaultSpaceService` authorization, `DefaultRoomService` checks | Important one is fold vs history push; see H3 |
| `Space*Result` wrapper types | `CreateSpaceResult`, `CreateRoleResult`, `CreateSpaceRoomResult`, `SpaceEventOutcome` | Collapse to one generic outcome; see H4 |
| Metadata validation/budget | `DefaultSpaceService`, `DefaultAccountService`, `RoomFold`, `RoomEventProjector`, `GlobalEventProjector` | Share rule helpers; see M2 |
| Metadata keys (`name`, `description`, `order`, `colour`, `hoist`) | `MetadataBounds.NAME_KEY` (core), `SpaceDraft.NAME_KEY/DESCRIPTION_KEY`, `SpaceProfileModal.DESCRIPTION_KEY`, `SpaceRoles.NAME/ORDER/COLOUR/HOIST` | One constants object; see M9 |
| Dialog chrome | 4 dialogs with copied `ScrimOverlay`/header/footer | Shared dialog helper; see M9 |
| Control-room/content gating | `isControlRoom` in send & mark + missing in typing; bit/status checks in send/mark/typing/call | Unified capability/permission helper; see H2 |

**Dead/unused code (existing standards: "Unused Code Is Debt"):**
- `SpaceRepository.spacesLinking`, `SpaceRepository.deleteOffersOf`
- `SpaceRoomView.defaultRoleBits`
- `RoomRepository.boundariesOf` (tests only)
- `DefaultSpaceReconciler.hasOutstandingJoin` forwarding wrapper
- stale `firstAttemptAt` API surface / comments after removing `requestJoinSync`
- `RoomEventPayload`/`SpaceOffer` duplicate join publish methods (`publishMemberJoin`/`publishControlJoin`)

**Contradictory comments/docs (context loss indicators):**
- `RoomEventProjector.kt:180-181` vs `DefaultRoomHistoryPush` existence and C1 behavior.
- `DefaultSyncCoordinator.kt:266-274` vs all callers use grace.
- `DefaultSpaceService.kt:57-58` vs actual extra MemberAdd/MemberBan writes.
- `SpaceRoomView.kt` `archived` KDoc vs `DefaultSpaceService.kt:143`.
- `docs/modules/spaces/spaces.md:606-610` vs missing join gap rows.

These are exactly the "two copies that will drift" symptoms: some are already drifted in behavior, not only prose.

---

## 7. Recommended Simplifications (Top 3 Priority Actions)

### Priority 1 — Restore the local-join gap backup by unifying local append with ingest (fixes C1)
**Before:**
```kotlin
// DefaultDagEngine.appendJoin
val payload = unsigned.withSignature(...)
store(payload, VerificationState.VERIFIED)   // result discarded; no pipeline emission
payload
// RoomEventProjector.appendJoin
val node = dagEngine.appendJoin(roomId, parents)
foldAndCommit(...)
broadcast(...)
// DefaultSyncCoordinator has no row for join parents; only RoomHistoryPush delivers.
```
**After (conceptually):**
```kotlin
// DefaultDagEngine: one shared store-emit path
suspend fun appendJoin(...): DagPayload.RoomEvent = mutex.withLock {
    val result = store(payload, VerificationState.VERIFIED)
    result?.let { emitIngestResult(it) } // or return it to the projector/sync coordinator
    payload
}
// DefaultSyncCoordinator consumes local join BecameOrphan via processBecameOrphan:
// pending sync rows for missing parents, with candidates, under normal grace.
```
Alternatively, call the existing `SyncCoordinator.requestFrontierSync(roomId, parents, candidates = candidates)` from `appendJoin` (one generic API), and delete the now-dead `firstAttemptAt` parameter if immediate-start is not used anywhere.

**Impact:** restores documented backup; one ingest path for local and network appends; removes misleading `requestJoinSync` history; removes dead parameter/comments; lets any candidate serve history when the inviter is offline. **Estimated effort:** small–medium (engine/sync test additions).

### Priority 2 — One room view, one room capability/permission rule (fixes H1, H2, M5, M6, M7, M8)
**Before:** `RoomDetails` + `SpaceRoomView` + `MainShell`/`SpacesController`/`MessageNotifier`/`TaskbarBadge`/`ShellSelection` each merge; `RoomFold` grants content bits to admins in control rooms so `DefaultMessagingService` special-cases `isControlRoom` in 2 of 4 action paths; `RoomService` checks `isLinked` only in `leaveRoom`; `SpaceViewReader` reloads control twice.

**After (conceptual):**
```kotlin
// core: one derived room view/policy
data class RoomDetails(..., val spaceId: SpaceId?, val archived: Boolean, ...)
// or RoomCatalog returning RoomDetails with space fields
class RoomCapabilities(val room: Room, val linked: Boolean) {
    val hasContent: Boolean get() = !isControl
    val holdsCalls: Boolean get() = type in CALL_ROOM_TYPES && !(type == TEXT_CHANNEL && linked)
}
// fold: effectiveBits for SPACE_CONTROL = {READ} (content bits absent)
fun contentRefusal(roomId: RoomId, bit: AccessBit): SendRefusal? // one helper
```
Use `contentRefusal` in `sendMessage`, `react`, `pin`, `setTyping`, and receiver typing drop; use `RoomCapabilities` in `DefaultRoomService`/`DefaultCallService`/`SpaceViewReader`; cache `ControlView`/`defaultRoleId`; GUI consumes one derived room list, computes `RoomAccess` once from effective bits/archived.

**Impact:** removes double control reads and O(M²) `refreshRooms`; fixes control-room typing; fixes unlisted-room notification inconsistency; removes GUI archive OR compensation; makes new room types/capabilities additive in one place. **Estimated effort:** medium (core view types + GUI wiring), high value.

### Priority 3 — Collapse `SpaceService` wrappers, duplicated policy, and dead surfaces (fixes H4, M1, M2, M10, M11, L1)
**Before:** 4 result/outcome types + 3 GUI switch blocks; `createRoom`/`createSpace`/`createRole` duplicate authorize/Refusal mapping; `createLinkedRoom` duplicates desired-state formulas; `GRANTABLE_BITS` exists in 4 places; `metadataRefusal`/`validateText`/projectors repeat budget logic; `spacesLinking`/`deleteOffersOf`/`defaultRoleBits`/`boundariesOf` unused; `publishMemberJoin`/`publishControlJoin` duplicate.

**After (conceptual):**
```kotlin
sealed interface SpaceResult<out T> {
    data class Created<T>(val value: T) : SpaceResult<T>
    data class Refused(val reason: SpaceEventRefusal) : SpaceResult<Nothing>
}
// public methods return SpaceResult<SpaceId>, SpaceResult<RoomId>, SpaceResult<RoleId>;
// actResult helper owns authorize + FrontierUnavailable + refresh + outcome mapping.
// one SpaceDesiredState helper produces genesis members/settings/bans for createLinkedRoom.
// one AccessBits.grantable set; one metadata validation/budget helper; one publishJoin method.
```
Delete the dead repository methods/field/queries and fix stale docs/comments in the same change.

**Impact:** removes ~150–300 LOC of ceremonial code/duplicates, shrinks public API surface (`PublicApiSurfaceTest` whitelist), makes create paths behave identically, and keeps policy in one place. **Estimated effort:** medium, mostly mechanical with tests.

---

## 8. Summary Statistics

| Metric (review-time observation) | Current | After top simplifications (estimate) |
|---|---:|---:|
| New space/role modules measured | ~4.4k LOC across 29 core/GUI new files (plus edits to existing files; base commit 175 files +19.4k/−1.4k) | −200–400 LOC, fewer public types |
| Public result/outcome types for space mutations | 4 (`SpaceEventOutcome` + 3 `Create*Result`) | 1–2 generic |
| Independent room-list/title merge sites in GUI | 5 (`SpacesController`, `MainShell`, `MessageNotifier`, `TaskbarBadgeController`, `ShellSelection`/`SpacePane`) | 1 derived catalog + consumers |
| Definitions of `WRITE|REACT|PIN` bit set | 4 (`RoomFold`, `SpaceDesiredState`, `SpaceDraft`, `CreateSpaceRoomDialog`) | 1 core constant |
| Duplicate join-publish methods | 2 (`publishMemberJoin`, `publishControlJoin`) | 1 |
| Dead/test-only production APIs | 4+ (`spacesLinking`, `deleteOffersOf`, `defaultRoleBits`, `boundariesOf`; plus forwarding wrapper) | 0 |
| Link-rule control reads per refresh room with space claim | 2+ (`isStandalone` calls `control` + `isLinked` → `control` again) | 1 per space (cached) |
| Known correctness/behavior discrepancies | C1 (join backup), control-room typing, unlisted-room notification, `SpaceRoomView.archived` mismatch, R15 bit writer | 0 targeted |
| KEEP IN SYNC SQL copies | 10 render/mark queries (existing pattern) | unchanged (not a spaces-specific regression) |

---

## 9. Conclusion

The spaces core design is good and the implementation mostly follows it. The main pragmatic problem is not the space model itself; it is **the glue around it**:

1. **Fix C1 first** — the `RoomHistoryPush` generalization is the right direction, but removing `requestJoinSync` dropped the backup path and left dead API/comments. Make local join storage emit/feed the same orphan sync path as ingested nodes.
2. **Unify the room view and room capability/permission model** — this eliminates the largest bundle of duplicated glue (five merge sites, scattered link/control/archive checks, notification mismatch, double control reads).
3. **Flatten `SpaceService`/publish wrappers and remove dead code** — one generic create outcome, one authorization pipeline, one bit-set/metadata-rule helper, and delete the unused repository methods/fields and stale comments/docs.

Estimated effort for the three priority actions: **medium (a focused cleanup PR series)**, with meaningful reductions in LOC and public surface, and elimination of one real resilience regression and several behavioral inconsistencies. No code was changed in this review; all findings are left for the implementation owner.
