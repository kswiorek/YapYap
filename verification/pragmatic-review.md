# Pragmatic Code Review — Duplication & Cleanliness (whole worktree)

**Date:** 2026-12-21 **Repository:** `/run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap` (branch `mobile`, HEAD
`941c8084 "Merge branch 'master' into mobile"`)
**Scope:** whole production tree (`core/src/commonMain`, `core` platform sources, `composeApp/src/commonMain`,
`composeApp` android/jvm/ios sources, `androidApp/src`), with a deeper read of the newest work (push notifications
P0–P9 + cleanup, WebRTC answer matching, invite QR compression) and the areas the earlier reviews touched (spaces/rooms,
GUI controllers, services/result types). Tests were skimmed for usage only. **Inputs read:**
`.maister/docs/project/vision.md`, `architecture.md`, `std` guides
(`.maister/docs/standards/global/minimal-implementation.md`), `docs/mobile/plan.md`,
`docs/mobile/push-notifications.md`, `docs/spaces/review/cleanup.md`, `docs/spaces/review/pragmatic-review.md`,
`docs/spaces/review/code-review-report.md`, `docs/spaces/review/spaces-review-reconciled.md`. **Analysis only.** No
source, test or configuration was modified. This report is the deliverable.

---

## 1. Executive Summary

**Overall assessment: ⚠️ Over-Engineered (localized duplication; the architecture itself is appropriate for the project
scale).**

The previous cleanup rounds did real work and their fixes are still in the tree: the space `CreateResult`/`Outcome`
consolidation, the single room list, `RoomPolicy`/`SpaceViewReader.policyOf`, the single `AccessBit.GRANTABLE` set,
`AccessToggles`, merged twin types (`LocalTransportStatus`, `SourceKind`, `MessageAttachment`, …), `SpaceJoins` as one
object (no forwarding wrapper), `AccountMultiPicker`/`PersonRow`/`AccountPickList` shared GUI controls. I found no
regression of those decisions except where noted below.

What remains is a specific, smaller set of **copies of the same logic/type living in two places**, split roughly into
two groups:

1. **New push-notifications code (P0–P9 + cleanup)**
    - One configuration model (Firebase project: `projectId`, `applicationId`, `apiKey`, `gcmSenderId`) is restated as
      two public/internal data classes, a GUI form, an import variant and a persisted DTO, and is unpacked into four
      separate `String` parameters across six function signatures.
    - The wake-marker format and its `PushWakeUrgency` enum are defined twice — written in core `PushWakeMarker`, parsed
      again in `androidMain` `PushWakeUrgency.fromMarker`.
    - Push gateway plumbing is split between `DefaultPushService` and `DefaultPushGatewaySetup` (device-service lookup
      ×4, onboarding/provisional checks split, `DagException` catch ×3 in the setup, `APPEND_REFUSED` log in two
      classes).
    - Push send-result interpretation (`PushSendResult`) is duplicated between the dispatcher and the gateway, and the
      HTTP-status → result table exists in both FCM and WebPush senders; the public `PushGatewayFailure` is a 1:1 copy
      of `PushSendResult`'s non-success cases.
2. **Older GUI/core code not reached by the earlier reviews**
    - `ChatController` and `ThreadsController` are two copies of the same `RoomMessageWindow` lifecycle/paging
      controller (~130 matching lines each, already subtly diverged), and `ChatView`/`ThreadsPanel` repeat the same
      scroll/paging `LaunchedEffect` blocks.
    - `PublishResult`, `JoinResult` and `MarkResult` were missed by the `Outcome`/`CreateResult` consolidation;
      `MarkResult.Refused` even uses a different field name (`refusal`) than `Outcome.Refused` (`reason`).
    - GUI controllers repeat the same "exclusive scope + runGuarded + Outcome → toast" wrapper in three places
      (`SpacesController`, `RoomMembersController`, `PushGatewayController`).

**Counts for issues in this review:**

| Severity | Count |
|----------|------:|
| Critical |     0 |
| High     |     2 |
| Medium   |     5 |
| Low      |     7 |

**Previous-finding sanity check (verified in current tree, not reopened):**

| Prior decision / finding                                                    | Current-tree check                                                                                                                                                               |
|-----------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| One outcome shape (`Outcome`/`CreateResult`), separate refusal vocabularies | `OutcomeTypes.kt`; old `RoomEventOutcome`/`SpaceEventOutcome`/`CreateRoomResult`/`ProfileUpdateResult` gone. Residual twins are `PublishResult`/`JoinResult`/`MarkResult` (M-2). |
| `SpaceJoins` object + no forwarding wrapper                                 | `SpaceJoins.kt:38-77` is a class with `status`/`candidates`; `DefaultSpaceReconciler` and `DefaultSpaceService` inject it. No wrapper.                                           |
| `RoomPolicy` / one room list / effective archive                            | `RoomPolicy.kt:15-23`; `SpaceViewReader.kt:53-80`; `RoomDetails.spaceId/archived` (`RoomServiceTypes.kt:26-44`); `RoomsController.kt` is the one list.                           |
| One `AccessBit.GRANTABLE`, `AccessToggles`                                  | `AccessToggles.kt:5-23`, used by `SpaceDraft.kt:94-118` and `CreateSpaceRoomDialog.kt:85-86`.                                                                                    |
| Twin types merged in the 2026-12-17 audit                                   | No reappearance of `LocalTransportStatus`, `SourceKind`, `TransportStatusMapping`, etc.                                                                                          |
| Mobile whole-work review (2026-12-18) fixes                                 | `FileSources.android`, `ChatHeaderAction`, `YapTouchTarget`, `YapActionMenuArea`, `AndroidNotifications`, `SpaceRoomTree.moveTargets`, `InviteQr` etc. present.                  |

---

## 2. Complexity Assessment

**Project scale (`.maister/docs/project/vision.md:5-18`):** pre-release v0.0.6, a trusted network of 20–40 people, no
servers, every device runs the same Kotlin core. `.maister/docs/standards/global/minimal-implementation.md` says: create
only what is called, no speculative abstractions, unused code is debt.

**Complexity indicators in the current tree:**

- The new features are well-bounded in size: the whole push system is ~2,100 lines across `transport/push`,
  `routing/push`, `orchestrator/push`, `orchestrator/runtime/push` and the Android push files, with clear layer
  separation and deliberately strict KDoc/decisions (see `docs/mobile/push-notifications.md`). No over-engineered
  infrastructure (no queues/daemons beyond what push needs).
- The cost is in **re-stating the same knowledge** at each layer boundary: a 4-field Firebase config becomes 2 model
  classes + 3 other shapes; a 2-value urgency becomes 2 enums + 2 parsers; a 6-case send result becomes 2 enums + 3
  status→result tables; a window-paging controller becomes 2 controllers + 2 view effect blocks.
- No dead code was found by the function-reference scan (only platform/interface overrides showed zero internal
  references). No unused private wrappers were found in the reviewed surface. Leftover compatibility paths are
  deliberate and documented (`InviteCodec.decode` legacy base64 fallback, `AccountRecoveryKeyCodec` `YYR1`, `DagPayload`
  V1 read; `UnifiedPushFailure` is the one accidental 1:1 copy — L-3).
- No intrusive automation or configuration sprawl was found.

**Appropriateness judgement:** The architecture (layers, vocabulary separation, governance tests) fits the project. The
issues below are all about *maintenance surface*, not about the design being wrong: they multiply the places to edit
when a push field/result/status or a message-window behaviour changes. Fixing H-1, H-2 and M-2 removes roughly 200 lines
of duplicated code and three redundant public types without changing behaviour.

---

## 3. Key Issues Found

Severity reflects pragmatic impact (duplication, drift risk, developer experience), not security correctness. All line
numbers are from HEAD `941c8084`.

### High

#### H-1. `ChatController` and `ThreadsController` are two copies of the same `RoomMessageWindow` controller;
`ChatView` and `ThreadsPanel` repeat the same scroll/paging effects

**Evidence:**

- `composeApp/src/commonMain/kotlin/org/yapyap/gui/state/ChatController.kt:110-171` (`start()` opens
  `messaging.openRoom(roomId)`, collects `w.displayItems`, `w.hasMoreOlder`, `w.hasMoreNewer`, `awaitCancellation()`,
  closes in `finally`) vs `ThreadsController.kt:95-138` (`openThread` opens
  `messaging.openThread(roomId, rootId, anchor)`, same collection/closing shape).
- Identical methods with different state accessors:
    - `loadOlder`: `ChatController.kt:173-181` vs `ThreadsController.kt:147-156` (same guard, same `50`, same strings).
    - `loadNewer`: `ChatController.kt:183-191` vs `ThreadsController.kt:158-167`.
    - `jumpTo` / `scrolled` / `jumpToPresent`: `ChatController.kt:198-225` vs `ThreadsController.kt:173-198`.
    - `ChatController.kt:108` and `ThreadsController.kt:80` both create the same `JumpFlash`.
- Duplicate view effects:
    - `ChatView.kt:193-207` (scroll to end, `LaunchedEffect(listState)` `snapshotFlow` with `loadOlder`/`loadNewer`,
      `KeepEndOnResize`) vs `ThreadsPanel.kt:250-287` (same three blocks, with `LOAD_MORE_THRESHOLD`, `pinnedToEnd`,
      `KeepEndOnResize`).
    - Target scroll: `ChatView.kt:235-243` vs `ThreadsPanel.kt:257-268`.
- The copies have **already diverged**: `ChatController` has `pendingJump` for a jump before the window opens
  (`ChatController.kt:199-202`) that `ThreadsController` lacks; `ChatView` computes pinned state differently
  (`first + visible.size >= total - 1`, `ChatView.kt:202`) than `ThreadsPanel` (`!canScrollForward`,
  `ThreadsPanel.kt:283-286`); `ThreadsController.dispose()` (`246-249`) only cancels `threadJob`, while
  `ChatController.dispose()` also sends the typing-off signal (`420-424`).

**Problem:** Two implementations of "own a paginated message window: open, collect older/newer flags, page, jump,
highlight, close". Any fix to window lifecycle, jump-to-message, pinned-at-end detection or load thresholds must be made
twice, in slightly different shapes (one with a root header row, one with pending sends/typing). Existing differences
show drift is real, not hypothetical.

**Impact:** ~130–150 duplicated lines in controllers plus ~40 in views; a paging/jump bug fix or feature (e.g.
jump-to-message inside thread before start, consistent pinned detection) is a two-place edit with different code paths;
a new paged surface (search is already separate) would copy a third time.

**Recommendation:**

- Extract a small `MessageWindowSession` (or `WindowPagingController`) in `gui/state` that owns the `RoomMessageWindow`
  lifecycle and the five operations (`open`, `loadOlder`, `loadNewer`, `jumpTo`, `jumpToPresent`, `close`), taking:
    - an `openWindow` lambda returning `RoomMessageWindow`,
    - a `WindowPagingState` read/update pair (or state holder with `items`, `hasMoreOlder/Newer`, `loadingOlder/Newer`,
      `scrollTarget`, `highlighted`, `openFailed`),
    - an `onError: (String) -> Unit`,
    - optionally a `pendingJump` (which `ChatController` needs and `ThreadsController` can share).
- Make `ChatController` and `ThreadsController` delegate to it and keep only their domain state (`pending`/`sends`/
  `tray`/typing vs thread list/name/root).
- Extract the two repeated scroll `LaunchedEffect` blocks into a
  `MessageWindowScrollEffects(listState, atPresent, scrollTarget, rootRowOffset, onLoadOlder, onLoadNewer, onScrolled)`
  composable helper (or a custom `rememberPagedMessageListState`) used by both `ChatView` and `ThreadsPanel`; unify
  pinned-at-end detection on one formula.
- Behaviour to preserve/decide: `ThreadsController` gets pending jumps for free; `ChatController`'s extra `calls`
  collection stays in `ChatController`.

**Estimated effort:** Medium (half a day to a day including tests: `ChatControllerTest`/`ThreadsControllerTest` exist
and should stay green; add one test for shared pager).

---

#### H-2. The Firebase project configuration is one 4-field value copied into five shapes and unpacked into four
`String`s at every boundary

**Evidence:**

- Protocol model: `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/PushTypes.kt:35-64` —
  `internal data class FcmClientConfig(projectId, applicationId, apiKey, gcmSenderId)` with codec, bounds and
  validation.
- Runtime/GUI model: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/push/PushTypes.kt:15-20` —
  `public data class FcmGatewayPublicConfig(projectId, applicationId, apiKey, gcmSenderId)` with the same KDoc sentence.
- Conversion: `DefaultPushService.kt:209-210` (`publicConfigOf` field-by-field copy); `DefaultPushGatewaySetup.kt:71-75`
  constructs `FcmClientConfig` from 4 strings.
- Import shape: `orchestrator/push/PushGatewayImportTypes.kt:8-16` — `PushGatewayImport.Fcm` with the same 4 fields +
  `serviceAccountJson`; read from TOML at `wiring/DefaultPushGatewayImportSource.kt:65-98` (4 more key constants).
- GUI form: `composeApp/.../settings/PushGatewayTypes.kt:25-32` — `GatewayForm` with the same 4 fields +
  `serviceAccountJson`; filled from `google-services.json` via `FirebaseFiles.kt:30-43` which builds
  `FcmGatewayPublicConfig`, then unpacked again in `PushGatewayController.kt:76-82`.
- Persisted DTO: `composeApp/src/androidMain/.../PushRegistrationFile.kt:38-85` —
  `StoredFcmConfig(projectId, applicationId, apiKey, gcmSenderId)` with field-by-field conversions at `45` and `62`.
- Unpacked 4-string signatures repeated in: `PushService.configureFcmGateway` (`PushService.kt:60-66`),
  `PushGatewaySetup.configureFcm` (`PushGatewaySetup.kt:19-25`), `DefaultPushService.configureFcmGateway`
  (`DefaultPushService.kt:98-107`), `DefaultPushGatewaySetup.configureFcm`/`configureFcmLocked`
  (`DefaultPushGatewaySetup.kt:45-69`), `PushGatewayImport.Fcm` (`PushGatewayImportTypes.kt:8-14`),
  `FcmBridge.initialize` (`composeApp/src/androidMain/.../FcmBridge.kt:17`), `AndroidPushManager.initialize`
  (`AndroidPushManager.kt:281-288`).

**Problem:** One value has two authoritative model definitions (`FcmClientConfig` vs `FcmGatewayPublicConfig`) plus
three other field lists. Adding/renaming a Firebase identifier or validating it differently requires editing 7+ places
and manually keeping every copy in sync; the compiler only helps at the 4-string call sites.

**Impact:** Twin type + ~4 manual field-by-field mappings; the next Firebase config field (or a field validation rule)
is a multi-file hunt; `PushService.configureFcmGateway` call sites are easy to reorder (all four are strings, so a
swapped `apiKey`/`gcmSenderId` compiles). This is the same class of issue the 2026-12-17 "twin types" audit fixed for
`MediaSize`/`MessageAttachment` by making the lower-layer type public.

**Recommendation (concrete):**

- Make `protocol/envelopes.FcmClientConfig` a public data class (keep `encode`/`decode`, bounds checks and constants
  internal; its fields stay the public API), or move it to a boundary-approved package and whitelist it in
  `PublicApiSurfaceTest` / `GuiApiBoundaryTest` the same way `PeerId`, `AccessBit`, `MessageAttachment` are whitelisted.
- Delete `FcmGatewayPublicConfig` (typealias only if a deprecation window is wanted) and use `FcmClientConfig`
  everywhere:
    - `PushService.configureFcmGateway(config: FcmClientConfig, serviceAccountJson: String)`,
    - `PushGatewaySetup.configureFcm(config: FcmClientConfig, serviceAccountJson: String)`,
    - `PushGatewayImport.Fcm(val config: FcmClientConfig, val serviceAccountJson: String)`,
    - `FcmBridge.initialize(config: FcmClientConfig)` (or keep four parameters only if `:androidApp` cannot see core —
      it can't, so pass a small Android-side `FcmConfig` in `androidMain`, not five strings at the `FcmBridge`
      interface; the `composeApp`/`:androidApp` seam already needs a type).
- Give `GatewayForm` a `fun toConfig(): FcmClientConfig?` (or keep the form fields for editing and build one
  `FcmClientConfig` on submit) instead of unpacking in `PushGatewayController`.
- Either annotate `FcmClientConfig` `@Serializable` (if the serialization plugin can be applied to a core protocol file
  cleanly) and store it directly in `PushRegistrationFile`, or keep one `StoredFcmConfig` with a single `toConfig()`/
  `of(config)` pair (no per-field copies outside those functions).

**Estimated effort:** Medium (a few hours); touches ~10 files mechanically. No wire change (codec bytes unchanged); test
`DefaultPushGatewaySetupTest`, `DefaultPushServiceTest`, `PushGatewayControllerTest`, `PushRegistrationFileTest` cover
it.

---

### Medium

#### M-1. `PushWakeUrgency` and the wake-marker wire format are defined twice (core writer vs Android reader)

**Evidence:**

- Core wire enum: `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/PushTypes.kt:229-238` —
  `internal enum class PushWakeUrgency { MESSAGE(1), CALL(2) }`; used by `SystemPayload.PushWake`, senders and
  dispatcher.
- Core writer: `core/src/commonMain/kotlin/org/yapyap/transport/push/PushWakeMarker.kt:11-21` — `VERSION = "1"`,
  `data(urgency) = mapOf("v" to VERSION, "u" to urgencyCode(urgency))`, `urgencyCode` maps `MESSAGE -> "m"`,
  `CALL -> "c"`.
- Android copy + reader: `composeApp/src/androidMain/kotlin/org/yapyap/AndroidPushTypes.kt:14-34` — an independent
  `enum class PushWakeUrgency { MESSAGE, CALL }` (same name, different module) with
  `fromMarker(data) = if (data["u"] == "c") CALL else MESSAGE` and `fromMarker(body: ByteArray)` parsing the JSON again.
- Consumers: `YapFirebaseMessagingService.kt:20-23` and `YapUnifiedPushService.kt:46-48` parse with the Android enum;
  FCM/WebPush senders write with `PushWakeMarker.json(urgency)` (`DefaultFcmClient.kt:168`,
  `DefaultWebPushClient.kt:52`).

**Problem:** The marker contract (`{"v":"1","u":"m"|"c"}`) and the two urgency values exist separately on the two sides
of the wire. A third urgency, a renamed code or a marker version bump (the doc already reserves Stage 2 that adds a
field, `docs/mobile/push-notifications.md:618`) requires editing both modules and both enums with nothing linking them.
The Android parser also silently treats *any* non-`"c"` value (including malformed/unknown markers) as a message wake,
so a writer/reader mismatch is invisible.

**Impact:** Low runtime risk today (two values only), but a cross-module wire contract maintained in two
languages-of-code by convention; next change is a two-place edit with silent fallback on mismatch.

**Recommendation:**

- Have one definition of the marker. Either make a small public `PushWakeMarker`/`PushWakeUrgency` in a boundary-allowed
  package (e.g. `protocol.envelopes` with internal codec, public `fun parse(Map<String,String>): PushWakeUrgency?`) and
  let `YapFirebaseMessagingService`/`YapUnifiedPushService` call it; or move the Android parsing into a core public
  function `PushWakeMarker.urgencyOf(data: Map<String, String>)`/`urgencyOf(body: ByteArray)` and keep only the Android
  status enums where needed.
- If the Android enum must stay (it is only used for a log line at `YapFirebaseMessagingService.kt:21-26` and
  `YapUnifiedPushService.kt:46-48`), at least let the core expose the codes (`"c"`/`"m"`) as public constants and use
  them in both parsers, and assert unknown values explicitly instead of defaulting to `MESSAGE`.

**Estimated effort:** Small (1–2 hours + tests in `PushWakeMarkerTest`/Android push test).

---

#### M-2. Three `Outcome`-shaped result types were missed by the `Outcome`/
`CreateResult` consolidation; one uses a different field name

**Evidence:**

- Shared shape: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/OutcomeTypes.kt:7-20` —
  `Outcome.Published` / `Outcome.Refused(reason)` and `CreateResult.Created(value)` / `CreateResult.Refused(reason)`.
- Call result twins: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/call/CallServiceTypes.kt:75-80` —
  `PublishResult { Published; Refused(reason: PublishRefusal) }` (literally `Outcome<PublishRefusal>`) and
  `CallServiceTypes.kt:92-97` — `JoinResult { Joined; Refused(reason: JoinRefusal) }` (same shape with `Joined` instead
  of `Published`).
- Messaging twin: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/message/MessagingTypes.kt:353-359` —
  `MarkResult { Done; Refused(refusal: SendRefusal) }` (same shape, `Done`, and payload named `refusal` instead of
  `reason`).
- Consumers: `CallController.kt:259-260, 293, 368, 393` (`JoinResult.Joined`, `is PublishResult.Refused`),
  `MarkController.kt:111-112, 129`, `DefaultCallService.kt:294-330, 419-442`, `DefaultMessagingService.kt:606-629`, plus
  tests (`DefaultCallServiceTest.kt:1415-1562`, `DefaultCallServiceSpaceTest.kt:165-200`,
  `DefaultMessagingServiceTest.kt:2166-2636`, `DefaultRouterLiveIntegrationTest.kt:337`).

**Problem:** The prior cleanup replaced `RoomEventOutcome`, `SpaceEventOutcome`, `CreateRoomResult`, the space
`CreateResult`, `ProfileUpdateResult` and `GlobalEventOutcome` with the shared `Outcome`/`CreateResult` (see
`docs/spaces/review/cleanup.md` "Second review", decision 2 and "GlobalEventOutcome"). These three were not converted,
so the codebase still has four `Published`/`Done`/`Joined` + `Refused` shapes and three payload field names (`reason`,
`refusal`). Every new small `when` over an operation result has to know which shape it is, and the GUI's shared outcome
runner cannot be used for them.

**Impact:** ~30 lines of redundant type declarations; inconsistent naming is a real readability tax (`result.refusal` vs
`outcome.reason`); any tooling/helper built on `Outcome` (see M-5) misses call/mark paths.

**Recommendation:**

- Replace `PublishResult` with `Outcome<PublishRefusal>` in `CallServiceTypes.kt` and `CallService.publish`/
  `DefaultCallService`/`CallController`/tests (direct substitution: `Published` → `Outcome.Published`, `Refused` →
  `Outcome.Refused`). Keep `PublishRefusal` as the domain vocabulary.
- Replace `JoinResult` with `Outcome<JoinRefusal>` in the same way (`Joined` → `Outcome.Published`); if the domain wants
  the word "Joined", rename at the service KDoc, not in a second type, or add an extension
  `val Outcome<JoinRefusal>.joined: Boolean` if call sites read better (only `CallController.kt:259` and tests check
  `Joined`).
- Replace `MarkResult` with `Outcome<SendRefusal>` (`Done` → `Outcome.Published`), fixing `refusal` → `reason`
  (`MarkController.kt:112`). `SendMessageResult` stays separate because it has `Sent(fanout)` and `Preparing(sendId)`.
- Update `PublicApiSurfaceTest` whitelist if it enumerates these types (check
  `core/src/commonTest/.../PublicApiSurfaceTest.kt`); update `docs/gui-api.md` if it names them.

**Estimated effort:** Small–Medium (~1–2 hours, mostly mechanical, tests updated).

---

#### M-3. Push-gateway plumbing is duplicated across `DefaultPushService` and
`DefaultPushGatewaySetup` (lookup, preconditions, publish catch)

**Evidence:**

- Same device-service lookup written four times:
    - `DefaultPushService.kt:133-135` (`gatewayRefusal`:
      `.filterIsInstance<DeviceService.PushGateway>().firstOrNull()`),
    - `DefaultPushService.kt:169` (`refresh`: same),
    - `DefaultPushService.kt:185` (`localEntry`: same),
    - `DefaultPushGatewaySetup.kt:214-215` (`gatewayOf(services)`).
- Precondition split across two layers with different refusal values for the same state:
    - `DefaultPushService.kt:105, 110` (`onboardingState.value.inProgress` → `PushGatewayConfigRefusal.NotOnboarded`),
      `:115` (→ `GlobalEventRefusal.OnboardingActive`), `:120-126` (`notReady`: onboarding → `OnboardingActive`,
      provisional → `NotReady`).
    - `DefaultPushGatewaySetup.kt:70, 90` (`!isConfirmed()` → `NotOnboarded`), `:103` (`!isConfirmed()` → `NotReady`),
      `:209` (`isConfirmed` = `!identityReader.isDeviceProvisional(...)`).
    - So "this device is not onboarded/confirmed" is checked in two classes, via two different sources
      (`OnboardingState.inProgress` vs `isDeviceProvisional`), and maps to three refusals.
      `docs/mobile/push-notifications.md:963-964` documents the three-method rule; the split verification is not
      documented.
- Same `DagException` publish guard, log and refusal mapping in multiple classes/places:
    - `DefaultPushService.kt:146-159` (`publishTarget`: catch `DagException` → `APPEND_REFUSED` "Push target not
      published while syncing" → `Outcome.Refused(GlobalEventRefusal.NotReady)`).
    - `DefaultPushGatewaySetup.kt:105-111`, `:149-154`, `:185-193` (three separate
      `try { publishServices(...) } catch (e: DagException)` blocks; `refused(e)` at `:262-269` logs `APPEND_REFUSED`
      "Push gateway change not published while syncing"; callers map to `GlobalEventRefusal.NotReady` or
      `PublishFailed(NotReady)`).
    - Same pattern exists in `DefaultRoomService.kt:348-360`, `DefaultSpaceService.kt:695-715`,
      `DefaultAccountService.kt:146-158`, `DefaultFriendService.kt:194-205`, `CallLogWriter.kt:40-51`,
      `DefaultMessagingService.kt:527-534` / `:612-616` / `:624-629`, `DefaultRecoveryResponder.kt:58-68`.
    - Prior review decision 2 (`docs/spaces/review/cleanup.md:284-289`) deliberately kept one catch per service, but
      `DefaultPushGatewaySetup` has three (the single write path `publishServices` is caught at every caller), and push
      adds two more services to the list.

**Problem:** The "push gateway entry of this device / of a device" lookup has four copies; the onboarding/confirmed gate
is split across `DefaultPushService` and `DefaultPushGatewaySetup` and can answer differently depending on which method
is called; the `DagException` → log → refusal mapping is copied everywhere and can drift in log message/fields/refusal.
In push this is already visible: `register*` returns `NotReady` for provisional, `configureFcm` returns `NotOnboarded`,
`disable` returns `NotReady`; the same underlying condition is described as three different things.

**Impact:** Medium. Any change to what "ready to publish" means (e.g. provisional vs onboarding rules, or a new refusal)
touches both classes; new push methods can easily pick the wrong refusal or forget the lookup. Log fields differ between
the two push classes for the same event.

**Recommendation:**

- Add one small helper (internal, e.g. in `orchestrator/identity` or `orchestrator/push`)
  `fun List<DeviceService>.pushGateway(): DeviceService.PushGateway?` or `IdentityReader.pushGatewayOf(deviceId)` and
  use it in all four sites.
- Decide one gate owner: keep `DefaultPushService` as the API gate (onboarding/provisional → its `Outcome` refusal) and
  let `DefaultPushGatewaySetup` only enforce "confirmed" once at entry (`withConfirmed`) or, better, expose a single
  `PushGatewayGate` that returns a typed refusal which both `Outcome` types wrap; document the chosen mapping in
  `PushService`/`PushGatewayConfigRefusal` KDoc (the current doc at `push-notifications.md:963` covers `PushService` but
  not why setup repeats it).
- Give `DefaultPushGatewaySetup.publishServices` a single catch: make it return `Outcome<...>`/boolean (logging once in
  that function with caller-supplied refusal) or have the three callers go through one
  `publishGuarded(services, entry, onRefused)` helper; removes two of the three catch blocks.
- Optionally, if the standing "one catch per service" decision is revisited, extract
  `publishGuarded(component, event, message, fields, refusal)` into `orchestrator/runtime` and use it for
  `DefaultRoomService`, `DefaultSpaceService`, `DefaultAccountService`, `DefaultFriendService`, `DefaultPushService`,
  `DefaultPushGatewaySetup` (and `CallLogWriter` returning Unit). This is a bigger step than the push fix but removes ~8
  near-identical catch blocks; if kept per service, at least make the push ones identical in log fields (`roomId`/
  `spaceId` vs none).

**Estimated effort:** Small for push-only (1–2 hours); Medium if the shared catch is extracted across services (~half a
day + tests).

---

#### M-4. Push send-result interpretation is duplicated in the dispatcher and gateway; HTTP status mapping is duplicated in the two senders;
`PushGatewayFailure` mirrors `PushSendResult`

**Evidence:**

- `PushSendResult` (`core/src/commonMain/kotlin/org/yapyap/transport/push/PushTransportTypes.kt:12-38`): `Delivered`,
  `TokenUnregistered`, `AuthFailed`, `QuotaExceeded`, `Rejected(statusCode, detail)`,
  `TransientFailure(statusCode, detail)`.
- Twice-mapped to logs/stale state:
    - `DefaultPushWakeDispatcher.kt:129-159` (`when (result)`: `Delivered` → debug log; `TokenUnregistered` →
      `stale.markStale(device, route.target)` + info log; `AuthFailed`, `QuotaExceeded`, `Rejected`,
      `TransientFailure` → warn log).
    - `DefaultPushGatewayService.kt:138-180` (`record`: `Delivered` → increment stats + debug; `TokenUnregistered` →
      `stale.markStale(...)` + info + `PushGatewayFailure.TOKEN_UNREGISTERED`; others → `notAccepted` warn + mapped
      failure).
    - Both classes own their own `WakeCoalescer`/`StalePushTargets` (shared classes — good), but the interpretation of a
      `PushSendResult` is not shared.
- `PushGatewayFailure` (`core/src/commonMain/kotlin/org/yapyap/routing/router/PushGatewayTypes.kt:11-26`) is a public
  5-case enum that is a 1:1 copy of `PushSendResult` without `Delivered` (`TOKEN_UNREGISTERED`, `AUTH_FAILED`,
  `QUOTA_EXCEEDED`, `REJECTED`, `TRANSIENT_FAILURE`). The mapping is hand-written in `DefaultPushGatewayService.record`
  (`:140-167`). The doc (`docs/mobile/push-notifications.md:985-986`) notes it is public and reused by the GUI like
  `TransportProblemKind`; the 2026-12-17 twin-type audit made `TransportProblemKind` itself the transport's public type,
  which this does not follow.
- HTTP status → `PushSendResult` mapping repeated:
    - `DefaultFcmClient.kt:172-183` (`sendResult`: 2xx `Delivered`, 404 `TokenUnregistered`, 403 + `SENDER_ID_MISMATCH`
      `TokenUnregistered`, other 403 `AuthFailed`, 429 `QuotaExceeded`, 4xx `Rejected`, else `TransientFailure`).
    - `DefaultWebPushClient.kt:84-91` (`result`: 2xx `Delivered`, 404/410 `TokenUnregistered`, 401/403 `AuthFailed`, 429
      `QuotaExceeded`, 4xx `Rejected`, else `TransientFailure`).
- `DefaultFcmClient` and `DefaultWebPushClient` also both define JWT header JSON and sign via `PushJwt` (that part is
  already shared correctly).

**Problem:** A new `PushSendResult` case is a compile error in the mapper (good), but the *interpretation* (logging,
stale marking, stats, GUI failure mapping) is written twice; the two senders have separate status tables that must be
kept semantically aligned; and the GUI-visible failure enum is a second copy of the transport result. The
`PushGatewayFailure` public boundary is real (`GuiApiBoundaryTest` whitelist), so the duplication is not free to remove
without deciding where the public type lives.

**Recommendation:**

- Extract one `PushSendOutcome`/`PushSendRecord` mapper (in `routing/push` or `transport/push`) that takes a
  `PushSendResult` plus target/urgency and returns `(gatewayFailure?, stale?, logLevel/logMessage)`; let the dispatcher
  and gateway log/update stats from it (they still have different stats vs no stats). This removes the duplicated `when`
  and keeps `markStale` in one branch.
- For the twin enum: either follow the twin-type audit and make the transport result type public (with GUI whitelist
  pointing at `org.yapyap.transport.push.PushSendResult`, adding a `Delivered` case the gateway ignores) then delete
  `PushGatewayFailure`, or keep `PushGatewayFailure` and add a single
  `fun PushSendResult.failureOrNull(): PushGatewayFailure?` next to it so the mapping has one home. The first matches
  the cleanup precedent; the second is smaller and preserves the current `LocalPushGatewayStatus` API.
- For HTTP statuses, keep one shared helper in `transport/push`, e.g.
  `fun pushSendResultFor(status: Int, detail: String?, notFound: Set<Int> = setOf(404), gone: Set<Int> = emptySet(), senderMismatch: Boolean = false): PushSendResult`
  (or an overloaded `httpResult(status, detail, policy)` with per-sender sets); FCM's `SENDER_ID_MISMATCH` and WebPush's
  `410` become parameters. Removes ~15 lines of parallel branches and makes 401/403/429 semantics visibly identical.

**Estimated effort:** Small–Medium (2–3 hours including tests; `DefaultFcmClientTest`/`DefaultWebPushClientTest`/
`DefaultPushGatewayServiceTest`/`DefaultPushWakeDispatcherTest` exist).

---

#### M-5. GUI controllers duplicate the same outcome/toast wrapper (`notifyFailure`, exclusive scope, `publish`/
`problemOf`/`run`)

**Evidence:**

- `composeApp/src/commonMain/kotlin/org/yapyap/gui/state/SpacesController.kt:297-311`
  (`publish(failure, call): Boolean`), `:313-326` (`create<T>`), `:439-449` (`exclusive` busy guard), `:450`
  (`notifyFailure`).
- `RoomMembersController.kt:137-150`: `problemOf(op): String?`, `runOp(success, op)`, and an identical
  `private suspend fun notifyFailure(message: StringResource) = notify(getString(message), ToastKind.Error)`.
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/settings/PushGatewayController.kt:144-156`:
  `run(call, handle)` with the same
  `if (busy) return; busy = true; scope.launch { try { runGuarded { call() }.onSuccess(handle).onFailure { onNotice(Failed(it.message)) } } finally { busy = false } }`
  shape and its own notice type (`GatewayNotice`) instead of a toast callback.
- `PushGatewayPane.kt:428-445` (`toast(session, notice)`) vs `RoomMembersController`/`SpacesController` `notify(...)`
  callbacks: same `ToastKind.Error/Success` pattern, different plumbing.
- `CallController`/`ProfileEditorController`/other controllers also use `runGuarded` + error callback, but with
  domain-specific error handling (not necessarily the same wrapper — only the three above are full copies).

**Problem:** Four controllers implement the same small state machine ("one action at a time; run guarded; map
`Outcome.Published`/`Refused(reason)` or `CreateResult` to a success toast/refusal toast/infrastructure toast; clear
busy in `finally`") with private helpers named differently (`publish`, `create`, `problemOf`, `runOp`, `run`,
`notifyFailure`). A change to busy semantics, error copy fallback (`toast_op_failed` vs `getString(message)`) or logging
must be applied to each copy.

**Impact:** Low–Medium: ~60 lines duplicated; more importantly, inconsistent failure behaviour already exists
(`PushGatewayController` passes `it.message` to `GatewayNotice.Failed` and shows `toast_op_failed` fallback in
`PushGatewayPane.kt:440-443`; `RoomMembersController`/`SpacesController` show fixed strings on failure). New controllers
will copy whichever they find first.

**Recommendation:**

- Extract a small `ActionRunner`/outcome helper in `gui/state` (or a `ControllerOutcome` extension):
    -
    `suspend fun <R> outcomeOf(call: suspend () -> Outcome<R>, onRefusal: suspend (R) -> String, failure: StringResource): Boolean`
    (guarded, refusal toast, failure toast),
    - `suspend fun <T, R> createOf(call: suspend () -> CreateResult<T, R>, ...): T?`,
    - and one `fun CoroutineScope.exclusive(busy: MutableStateFlow<Boolean>, block: suspend () -> Unit)` (or a
      `BusyGuard` class) used by `SpacesController`, `RoomMembersController` (its `_creating` is the one-shot variant),
      `PushGatewayController`, and the push/other controllers.
- Keep each controller's `notify`/`onNotice` callback type; delete the private duplicates (`notifyFailure` ×2,
  `problemOf`/`runOp` can live in the helper).
- Unify failure toast text (either always `toast_op_failed` fallback or always `it.message` fallback) so three panes
  don't differ.

**Estimated effort:** Small–Medium (2–3 hours plus `SpacesControllerTest`/`PushGatewayControllerTest`/`RoomMembers`
tests).

---

### Low

#### L-1. Android push status is turned into settings fields by two exhaustive `when`s plus a third for copy

**Evidence:** `composeApp/src/androidMain/kotlin/org/yapyap/gui/screens/settings/PushWakeSettings.kt:89-96`
(`gatewayInUse`) and `:98-106` (`distributorInUse`) both enumerate all 10 `AndroidPushStatus` variants;
`PushWakeRows.android.kt:281-320` (`statusText`) enumerates them again for copy. `AndroidPushStatus` is
`AndroidPushTypes.kt:117-149`. **Problem:** The same status→meaning projection is written three times. Because `when` is
exhaustive on a sealed interface, a new status at least fails to compile in all three (so drift is caught), but every
new status needs three edits. **Recommendation:** Put `val gatewayDeviceId: PeerId?` and `val distributor: String?` (or
a `val inUse: PushInUse?`) as computed properties/accessors on `AndroidPushStatus` (in `AndroidPushTypes.kt`) and have
`PushWakeSettings` read them; `statusText` then uses the same properties. Drops two switches to one definition (the copy
`when` stays). **Effort:** Small.

#### L-2. `PushGatewayBootstrap.applyImport` collapses two refusal types with `Outcome<Any>`

**Evidence:** `core/src/commonMain/kotlin/org/yapyap/orchestrator/push/PushGatewayBootstrap.kt:69-80` —
`val outcome: Outcome<Any> = when (import) { ... configureFcm(...) / enableVapidOnly() / disable() }`;
`failed(message, problem: Any)` at `:96-103` logs the `Any` reason. **Problem:** `PushGatewayImport.Fcm`/`VapidOnly`
outcomes are `Outcome<PushGatewayConfigRefusal>`, `Off` is `Outcome<GlobalEventRefusal>`; the shared retry/log path
erases both to `Outcome<Any>`. It works, but it is the kind of special case that makes the type system stop helping and
hides that the refusal vocabularies differ (see M-3). **Recommendation:** Either introduce a tiny private
`ImportOutcome` (`Applied` / `Refused(problem: Any)` or `RefusedConfig`/`RefusedPublish`) mapped per branch, or match
`Outcome<PushGatewayConfigRefusal>`/`Outcome<GlobalEventRefusal>` in their own branches and pass `problem: String`/a
common `PushGatewayImportProblem` to `failed`. Keep `PushGatewayBootstrapTest` (9 cases) green. **Effort:** Small.

#### L-3. `UnifiedPushFailure` is a verbatim 1:1 copy of the connector's `FailedReason`

**Evidence:** `composeApp/src/androidMain/kotlin/org/yapyap/AndroidPushTypes.kt:79-89` (four enum constants, KDoc says
"the connector's `FailedReason`") and `YapUnifiedPushService.kt:51-61` mapping each `FailedReason` constant to the
same-named `UnifiedPushFailure` constant. The connector library is already a dependency of `composeApp` androidMain
(`ConnectorUnifiedPushBridge.kt:4-5`). **Problem:** An extra enum and a hand-written 4-branch conversion for a 1:1
rename. `UnifiedPushFailure` is used by `AndroidPushTypes`, `AndroidPushManager`, `PushRegistrationFile`,
`PushWakeSettings` and `PushWakeRows.android` (all androidMain), so the connector type could be used directly (or the
enum moved to a shared vocabulary type if the connector type must not leak — it is already imported only in
`ConnectorUnifiedPushBridge` and `YapUnifiedPushService`). **Recommendation:** Use
`org.unifiedpush.android.connector.FailedReason` in `AndroidPushTypes`/settings (or keep a typealias) and delete the
mapping; if a boundary is desired for tests, expose a `fun FailedReason.toFailure()` in one place.
`AndroidPushManagerTest`/`PushWakeSettingsTest` update is mechanical. **Effort:** Small.

#### L-4. Base64-url helpers configured in four places (three different padding policies); Android package name duplicated in the GUI

**Evidence:**

- `Base64.UrlSafe.withPadding(ABSENT)`: `PushJwt.kt:11`, `AccountRecoveryKeyCodec.kt:21`, `DefaultPushService.kt:217`.
- `Base64.UrlSafe.withPadding(ABSENT_OPTIONAL)`: `YapUnifiedPushService.kt:69` (connector keys).
- Default padded `Base64.UrlSafe`: `PushRegistrationFile.kt:51,69`.
- `FirebaseFiles.ANDROID_PACKAGE = "org.yapyap"` (`composeApp/.../FirebaseFiles.kt:18`) duplicates
  `applicationId = "org.yapyap"` (`androidApp/build.gradle.kts:35`, also `namespace` at `:31`). If either changes, the
  `google-services.json` client match (and the setup help text) silently picks the wrong app/no app. **Problem:** Four
  declarations of the same encoding choice (some inconsistent padding), and a build identity duplicated in Kotlin
  source. Low risk today; easy to miss on change. **Recommendation:** Add one `internal val Base64Url`/
  `Base64UrlNoPadding` in `org.yapyap.protocol` (or use `PushJwt.base64Url` for the core ones) and one for the
  optional-padding Android connector case; use `BuildConfig.APPLICATION_ID`/a generated constant or the manifest value
  for `ANDROID_PACKAGE` (the GUI build has access to `androidApp`'s id only via a build-config/generated field; a small
  note/constant with a test asserting equality with `applicationId` is enough if cross-module config isn't wired).
  **Effort:** Small.

#### L-5. `PendingInviteOverlay` repeats its entire action-button row for Compact vs others

**Evidence:** `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/PendingInviteOverlay.kt:136-193` — the same
three actions (`invite_cancel_onboarding` conditionally, `invite_copy`/`invite_copied`, `common_done`) are declared
twice, once in a `Column` with `fillMaxWidth()` and once in a `Row` with an end spacer. **Problem:** Two copies of the
button labels/callbacks/icons; a new action or copy change edits both branches. **Recommendation:** Build one
`inviteActions` list of action lambdas/composables and lay it out in `if (compact) Column(...) else Row(...)` (or a
small private `InviteActions(compact: Boolean, ...)`), as other dialogs do. **Effort:** Small.

#### L-6. `isCallChatRoom` (GUI) duplicates `DefaultCallService.RINGING_ROOM_TYPES` (core)

**Evidence:** `composeApp/.../gui/state/RoomPlacement.kt:46` —
`fun isCallChatRoom(type) = type == TEXT_CHANNEL || type == DIRECT`; `core/.../runtime/call/DefaultCallService.kt:878` —
`val RINGING_ROOM_TYPES = setOf(RoomType.TEXT_CHANNEL, RoomType.DIRECT)`; used at `DefaultCallService.kt:324,711` for
ringing, and `MainShell.kt:849` for whether the chat header shows call controls/call lines. `SpaceViewReader.kt:87` has
a third set `CALL_ROOM_TYPES = {TEXT_CHANNEL, VOICE_CHANNEL, DIRECT}` for `holdsCalls` (a different rule: voice rooms
hold calls but do not ring, and linked text channels do not hold calls). **Problem:** The rule "a conversation that
rings / shows call lines: text channel or DM" is written in two modules; if a room type changes, the GUI's call UI and
core's ringing disagree silently. (The `holdsCalls` rule is different and correctly separate in `RoomPolicy`.)
**Recommendation:** Let `RoomDetails` (or a small `RoomCapabilities` on `RoomDetails`/`RoomListItem`) carry `rings`/
`callChat`, computed in core from the same predicate as `RINGING_ROOM_TYPES` (e.g. expose `isCallChatRoom`/`rings` on
`RoomDetails` by type; `RoomPolicy` already computes `holdsCalls` for services). At minimum share the predicate
name/KDoc. Note this is cross-boundary model info, so adding a boolean to `RoomDetails` is the smallest GUI-visible way.
**Effort:** Small.

#### L-7. Small push model duplications: registration DTOs hand-mirror runtime models; `PushTarget` has no shared
`gatewayDeviceId`

**Evidence:**

- `composeApp/src/androidMain/kotlin/org/yapyap/PushRegistrationFile.kt:38-97`: `StoredRegistration`, `StoredFcmConfig`,
  `StoredUnifiedPush`, `StoredEndpoint` repeat `PushRegistration`, `FcmGatewayPublicConfig`, `UnifiedPushRegistration`,
  `UnifiedPushEndpoint` (`AndroidPushTypes.kt:69-114`) field by field with manual `toRegistration()`/`of()` at `:44-75`.
- `PushTarget` (`protocol/envelopes/PushTypes.kt:85-205`) has `Fcm.gatewayDeviceId` (non-null) and
  `UnifiedPush.gatewayDeviceId` (nullable), but the interface exposes neither; `DefaultPushGatewayService.gatewayOf`
  (`:218-222`) and `DefaultPushWakeDispatcher.routeOf` (`:93-102`) each write their own three-branch `when` to extract
  it. **Problem:** Another field added to the registration models or target types must be copied into the stored
  DTOs/switch statements. The `Target` `when`s are small and compile-checked, but `gatewayOf` is a pure duplicate of a
  property the model could have. **Recommendation:** Add `val gatewayDeviceId: PeerId?` to `PushTarget` (default `null`
  in `Unknown`, overridden in `Fcm` as non-null) and delete `gatewayOf`/simplify `routeOf`. For the persisted DTOs,
  either mark runtime models `@Serializable` (if dependency/layering allows) or keep the DTO boundary but reduce
  conversion to `StoredRegistration.of(registration)`/`toRegistration()` only (already mostly true) and note it as
  intentional persistence schema isolation; add a round-trip test if not already covered (`PushRegistrationFileTest`
  exists). **Effort:** Small.

---

## 4. Developer Experience

**What works well (keep):**

- **Push KDoc and docs are unusually clear.** Each push type/class says which layer owns it, what is secret (`toString`
  omits tokens/endpoints/keys), which bounds are format constants, and which decisions are deliberate
  (`docs/mobile/push-notifications.md`, P0–P9 status notes; `PushTarget.toString`, `FcmServiceAccount`, `VapidKeyPair`,
  `PushGatewayImport.Fcm.toString`, `StoredEndpoint`).
- **Governance tests enforce the architecture:** `ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest` (and
  `checkComposeStringValues`, `checkFossDependencies`). The push additions went through the allow-list discipline.
- **Push error handling is value-based and never logs secrets:** `PushSendResult` returns values, `pushHttpExchange`
  strips URL-bearing messages, `FcmServiceAccount.parse` messages name fields only.
- **Small focused classes where they matter:** `WakeCoalescer` and `StalePushTargets` are shared by both push sides;
  `Color`/`AccessToggles`/`AccountMultiPicker` avoid the earlier GUI copy-paste; `RoomPolicy` +
  `SpaceViewReader.policyOf` give one capability answer.
- **Build/test loop:** the Gradle commands are documented and tests are fast host tests (`:core:testAndroidHostTest`,
  `:composeApp:testAndroidHostTest`).

**Friction points that remain:**

1. **Two message-window implementations (H-1).** Anyone touching jump-to-message, paging or pinned-to-bottom in chat vs
   threads must read both controllers/views and notice their differences. This is the largest daily-development
   duplication.
2. **Unpacking the Firebase config at every boundary (H-2).**
   `configureFcmGateway(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson)` gives no compiler protection
   against argument order and forces readers to check which of the five copies they are looking at. Adding a Firebase
   field is a scavenger hunt.
3. **Push "why was this refused?" is split over two classes (M-3).** A developer reading `PushService` sees onboarding
   checks; the real provisional check and keyring checks are in `DefaultPushGatewaySetup`, with a different refusal
   value. `docs/mobile/push-notifications.md:963-964` explains the mapping in prose, but code does not point from one to
   the other.
4. **Result vocabulary still has four shapes (M-2).** New code must choose between `Outcome`, `CreateResult`,
   `SendMessageResult`, `PublishResult`/`JoinResult`/`MarkResult`; `MarkResult.Refused(refusal)` vs
   `Outcome.Refused(reason)` is a small paper cut every time.
5. **Android push settings status switch (L-1)** and the three GUI controller runners (M-5) are copy-paste-heavy for
   anyone adding a status or an action.

---

## 5. Requirements Alignment

- **Spec:** none specific beyond `docs/mobile/plan.md` and `docs/mobile/push-notifications.md` (P0–P9) and the spaces
  docs (`docs/spaces/spaces.md` / review notes).
- **Implementation vs spec:** the push implementation matches the documented outcomes, including the deliberate
  deviations recorded under each P phase ("What landed, and where it differs from the plan below"): no `online`/
  `hasVapid` on `PushGatewayView`, no `tokenPrefix`, `PushGatewayFailure` instead of `PushGatewayErrorKind`, no headless
  launcher, token flow (not FID), no Stage 2 payload, wake window 3 min / message coalesce 30 s, etc. I found no
  requirement inflation: no speculative infrastructure, no server component, no new data store beyond the planned
  `device_services`/`device_push_targets`. The invite QR compression (`InviteCodec.kt`) is self-contained and keeps
  legacy base64 decoding where the migration needs it.
- **Mismatches that are implementation artifacts, not requirements:**
    - The FCM config twin/4-string signature (H-2) and wake-marker duplicate (M-1) are not required by any spec; they
      arose from layer-internal visibility choices.
    - `PushWakeMarker`/Android `fromMarker` silently defaulting unknown urgency to `MESSAGE` is a small robustness gap
      against the documented "Stage 1 marker only; Stage 2 may add fields" plan (`push-notifications.md:618`): a Stage 2
      unknown urgency should be treated explicitly, not as a message.
- **Previous follow-ups:** the "Left on purpose" items in `docs/spaces/review/cleanup.md` (reconciler `spaceOf` per
  change, `defaultRoleIds` cache, `allChatRoomIds` beside `allChatRooms`, `MessageNotifier` space-name lookup, etc.) are
  still present as described and are not re-flagged. The push docs remain accurate against the code I read.

---

## 6. Context Consistency

**Contradictory or awkward decisions / duplication signals found:**

| Where                                                                                       | Signal                                                                      | Evidence                                                                                                                                       |
|---------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| `MarkResult.Refused` vs `Outcome.Refused`                                                   | Same concept, two payload names (`refusal` vs `reason`)                     | `MessagingTypes.kt:358` vs `OutcomeTypes.kt:12`                                                                                                |
| `PublishResult`/`JoinResult` vs `Outcome`                                                   | Same shape, `Published`/`Joined`/`Done` names; missed by cleanup decision 2 | `CallServiceTypes.kt:75-97`, `OutcomeTypes.kt:7-20`                                                                                            |
| `PushGatewayConfigRefusal.NotOnboarded` vs `GlobalEventRefusal.OnboardingActive`/`NotReady` | Same precondition, three refusal values depending on method/layer           | `DefaultPushService.kt:105,110,115,120-126`; `DefaultPushGatewaySetup.kt:70,90,103,209`                                                        |
| `PushWakeUrgency` (two modules, same name)                                                  | Name collision + marker format split                                        | `protocol/envelopes/PushTypes.kt:229`; `composeApp/src/androidMain/.../AndroidPushTypes.kt:14,23-32`; `transport/push/PushWakeMarker.kt:14-21` |
| `PushGatewayFailure` vs `PushSendResult`                                                    | 1:1 case copy (minus `Delivered`) with manual mapping                       | `routing/router/PushGatewayTypes.kt:11-26`; `transport/push/PushTransportTypes.kt:12-38`; `DefaultPushGatewayService.kt:138-170`               |
| `UnifiedPushFailure` vs connector `FailedReason`                                            | 1:1 copy + 4-branch mapping                                                 | `AndroidPushTypes.kt:79-89`; `YapUnifiedPushService.kt:51-61`                                                                                  |
| Android package name                                                                        | Source constant vs Gradle `applicationId`                                   | `FirebaseFiles.kt:18`; `androidApp/build.gradle.kts:35`                                                                                        |
| Two message-window controllers                                                              | Already diverged (`pendingJump`, pinned formula, dispose)                   | H-1 evidence                                                                                                                                   |

**Unused / dead / leftover code check:**

- No production function with zero references was found beyond platform/interface overrides (reference scan across
  `core`, `composeApp`, `androidApp`); no unused private wrappers in the reviewed surface.
- No leftover compatibility shims in the mobile/push code except deliberate documented ones (`InviteCodec.decode` base64
  fallback, `AccountRecoveryKeyCodec` `YYR1`, `DagPayload` V1, `PushTarget.Unknown`/`DeviceService.Unknown` wire
  preservation). `UnifiedPushFailure` is the only accidental copy.
- `DefaultPushService`/`DefaultPushGatewaySetup` both check `isDeviceProvisional`/onboarding (M-3); no actual dead
  branch was found there, but the split invites one.
- `RoomPolicy`, `AccessBit.GRANTABLE`, `AccessToggles`, `SpaceJoins`, `MetadataText`, `AccountMultiPicker` are all
  present and used; the prior cleanup's "deliberately left" items are still consistent with their notes.

---

## 7. Recommended Simplifications (top 3)

### 1. One message-window controller and one scroll-effect helper (H-1)

**Before:**

```kotlin
// ChatController.kt (426 lines) and ThreadsController.kt (258 lines), duplicated:
fun start() { scope.launch { collect displayItems, hasMoreOlder, hasMoreNewer; awaitCancellation(); finally close() } }
fun loadOlder() { ... w.loadOlder(50) ... }
fun loadNewer() { ... w.loadNewer(50) ... }
fun jumpTo(id) { ... w.jumpTo(id) ... flash.show(id) }
fun jumpToPresent() { ... w.jumpTo(null) ... }
fun scrolled() { ... scrollTarget = null ... }
// ChatView.kt and ThreadsPanel.kt: same 3 LaunchedEffect blocks each
```

**After (sketch):**

```kotlin
class MessageWindowSession(
    private val scope: CoroutineScope,
    private val state: WindowPagingState,         // generic read/update adapter
    private val onError: (String) -> Unit,
    private val open: suspend () -> RoomMessageWindow,
) {
    var window: RoomMessageWindow? = null; private set
    fun openIn(jobOwner: (Job) -> Unit, onOpened: suspend (RoomMessageWindow) -> Unit = {}) { ... }
    fun loadOlder(); fun loadNewer(); fun jumpTo(id); fun jumpToPresent(); fun scrolled(); fun close()
}
// ChatController delegates window ops + keeps pending/sends/tray/typing
// ThreadsController delegates window ops + keeps thread list/name/root
@Composable
fun MessageWindowScrollEffects(..., rootOffset: Int = 0) { /* shared scroll/paging/KeepEndOnResize */ }
```

**Impact:** removes ~130–150 controller lines + ~40 view lines; makes jump/pin/load behaviour identical in chat and
threads; `ChatControllerTest`/`ThreadsControllerTest` can share a `MessageWindowSessionTest`.

### 2. One Firebase config type, one parameter (H-2)

**Before:**

```kotlin
// 5 copies of the same 4 fields + validate + encode
internal data class FcmClientConfig(projectId, applicationId, apiKey, gcmSenderId)
public data class FcmGatewayPublicConfig(projectId, applicationId, apiKey, gcmSenderId)
class PushGatewayImport.Fcm(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson)
data class GatewayForm(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson, ...)
private data class StoredFcmConfig(projectId, applicationId, apiKey, gcmSenderId)

suspend fun configureFcmGateway(projectId: String, applicationId: String, apiKey: String,
                                gcmSenderId: String, serviceAccountJson: String): Outcome<...>
// same 4+1 params in PushGatewaySetup, DefaultPushService, DefaultPushGatewaySetup,
// PushGatewayImport.Fcm, FcmBridge.initialize, AndroidPushManager.initialize
```

**After:**

```kotlin
// protocol/envelopes/PushTypes.kt: one public data class, codec stays internal
public data class FcmClientConfig(val projectId: String, val applicationId: String,
                                  val apiKey: String, val gcmSenderId: String) {
    // internal encode/decode, bounds validation as now
}
// PushService / PushGatewaySetup:
suspend fun configureFcmGateway(config: FcmClientConfig, serviceAccountJson: String): Outcome<...>
// PushGatewayImport.Fcm(val config: FcmClientConfig, val serviceAccountJson: String)
// GatewayForm keeps editable strings, converts once: fun toConfig(): FcmClientConfig
// FcmBridge.initialize(config: FcmConfig) (small Android-side DTO, or pass FcmClientConfig
// via composeApp; :androidApp cannot see core, so keep one Android FCM config type there)
```

**Impact:** deletes 1 public type + 1 stored twin + 4 field-by-field mappings; makes field order/type errors
compile-time; one validation site; ~30 lines shorter and one fewer thing to update when Firebase adds/changes an
identifier.

### 3. Finish the `Outcome` consolidation (M-2) — then share the GUI outcome runner (M-5)

**Before:**

```kotlin
sealed interface PublishResult { object Published; class Refused(val reason: PublishRefusal) }
sealed interface JoinResult    { object Joined;    class Refused(val reason: JoinRefusal) }
sealed interface MarkResult     { object Done;      class Refused(val refusal: SendRefusal) }
sealed interface Outcome<out R> { object Published; class Refused(val reason: R) }
// + SpacesController.publish/create/notifyFailure, RoomMembersController.problemOf/runOp/notifyFailure,
//   PushGatewayController.run — three copies of the same runner
```

**After:**

```kotlin
suspend fun publish(...): Outcome<PublishRefusal>       // was PublishResult
suspend fun join(...): Outcome<JoinRefusal>            // was JoinResult (Joined -> Published)
suspend fun react(...)/pin(...): Outcome<SendRefusal>  // was MarkResult (Done -> Published, refusal -> reason)

// one shared runner:
suspend fun <R> runOutcome(call: suspend () -> Outcome<R>, refusalText: suspend (R) -> String,
                           failure: StringResource, notify: (String, ToastKind) -> Unit): Boolean
suspend fun <T, R> runCreate(call: suspend () -> CreateResult<T, R>, ...): T?
```

**Impact:** removes 3 sealed interfaces and their parallel `when` branches; one field name (`reason`); removes two
`notifyFailure` copies and the `publish`/`problemOf`/`runOp`/`run` duplication (~50 lines); enables one consistent
failure toast policy. Test updates are mechanical (`DefaultCallServiceTest`, `DefaultCallServiceSpaceTest`,
`DefaultMessagingServiceTest`, `DefaultRouterLiveIntegrationTest`, `CallController`/`MarkController`/fakes).

---

## 8. Summary Statistics

| Metric                                               |                                                                                                           Current |             After top-3 simplifications (estimated) |
|------------------------------------------------------|------------------------------------------------------------------------------------------------------------------:|----------------------------------------------------:|
| Push config models (same 4 fields)                   | 5 shapes (`FcmClientConfig`, `FcmGatewayPublicConfig`, `PushGatewayImport.Fcm`, `GatewayForm`, `StoredFcmConfig`) |                       1 core type + 1 editable form |
| Functions taking 4–5 unpacked FCM strings            |                                                                                                                 6 |                           0–1 (Android bridge type) |
| Urgency enums / marker codecs                        |                                                                                                             2 / 2 |                                               1 / 1 |
| `Published`/`Done`/`Joined` + `Refused` result types |                   4 (`Outcome`, `PublishResult`, `JoinResult`, `MarkResult`) + `SendMessageResult`/`CreateResult` | 2 (`Outcome`, `CreateResult`) + `SendMessageResult` |
| Message-window controller implementations            |                                                                                               2 (426 + 258 lines) |                       1 helper + 2 thin controllers |
| Duplicated controller lines (chat vs threads)        |                                                                                                          ~130–150 |                                                  ~0 |
| GUI `notifyFailure`/outcome-runner copies            |                                                                                                               3–4 |                                                   1 |
| Duplicated send-result `when` (dispatcher/gateway)   |                                                                                                                 2 |                                                   1 |
| Duplicated HTTP status→result tables                 |                                                                                                                 2 |                                                   1 |
| Duplicated device-service lookup in push             |                                                                                                                 4 |                                                   1 |
| Duplicated `DagException` catch blocks in push       |                                                                                           4 (1 service + 3 setup) |                                                 1–2 |
| Dead production functions found (reference scan)     |                                                                                                                 0 |                                                   0 |
| Files expected to change                             |                                                                                                                 — |                          ~25–30 (mostly mechanical) |

---

## 9. Conclusion

The codebase is in good shape for its scale: the earlier space/cleanup rounds are intact, no dead-code or
leftover-compatibility problem was found, and the push feature is well documented and carefully layered. The remaining
pragmatic debt is **duplication of knowledge across boundaries** rather than wrong architecture. In priority order:

1. **Unify the chat/thread message-window controller and view scroll effects** (High, ~half a day–1 day) — stops the two
   copies from drifting further; the current divergence already exists.
2. **Collapse the Firebase project config to one public type and one parameter object** (High, ~2–4 hours) — removes the
   largest set of twin fields/signatures in the newest feature.
3. **Finish the `Outcome` consolidation for calls/marks and then share the GUI outcome runner** (Medium, ~2–4 hours) —
   removes three redundant public result types and the inconsistent `refusal`/`reason` field.
4. **Push hygiene pass** (Medium/Low, ~1 day total): one urgency/marker definition (M-1), one push gateway
   lookup/gate/guard (M-3), one send-result mapper + one public failure type (M-4), then the Low items
   (`PushGatewayBootstrap` `Outcome<Any>`, `UnifiedPushFailure`, base64/package constants, invite overlay buttons,
   `isCallChatRoom`, `PushTarget.gatewayDeviceId`/registration DTOs).

None of the High/Medium items changes wire formats, storage or user-visible behaviour except the intended unifying of
already-slightly-different chat/thread paging behaviour (decide `pendingJump` and the pinned formula once). All have
existing tests to keep green (`ChatControllerTest`, `ThreadsControllerTest`, `DefaultCallServiceTest`,
`DefaultMessagingServiceTest`, `DefaultPushGatewaySetupTest`, `DefaultPushServiceTest`, `PushGatewayControllerTest`,
`PushRegistrationFileTest`, `DefaultFcmClientTest`, `DefaultWebPushClientTest`, `DefaultPushWakeDispatcherTest`,
`DefaultPushGatewayServiceTest`).

**No Critical issues; no blocking risk found.** Start with H-1 and H-2, which are the two areas where the user is most
likely to hit the duplication when making the next change.
