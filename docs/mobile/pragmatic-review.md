# Pragmatic Review — Mobile (Android) implementation

**Scope:** `/run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap` (branch `mobile`, reviewed against local `master`)
**Spec:** none provided; compared against `.maister/docs/mobile/plan.md`, `.maister/docs/mobile/android-finish.md`,
`.maister/docs/project/*`, and the frontend standards in `.maister/docs/standards/frontend/`.
**Review date:** 2026-12-16 (before master was merged in: line numbers are `mobile` at 746ad641; the plan files are
`docs/mobile/`). What is done about it is tracked in `docs/mobile/follow-ups.md`.

## Executive Summary

**Overall assessment: ✅ Appropriate overall — well scoped, with targeted duplication and path-inconsistency issues.**

The Android implementation is disciplined about the project's stated platform seams (`Platform` primitives or
`expect fun` in its own package), avoids enterprise-style over-engineering, and keeps mobile code in `androidMain`
plus a small `androidApp` shell. Background modes, file pickers, notifications, calls, and the Compact shell are
implemented with a reasonable amount of platform code. The main pragmatic debt is not architectural overreach; it is
**duplicated Android plumbing and a few places where a mobile-specific path bypasses or diverges from the shared path**.

| Severity | Count | Summary |
|----------|-------|---------|
| Critical | 0 | — |
| High | 0 | — |
| Medium | 3 | Duplicated Android `FileSource` opening; duplicated `ChatHeader` action definitions; split Android call-audio ownership |
| Low | 7 | JVM header-reading duplication; notification helper special path; permission-flow special case; action-menu/long-press plumbing; `ChatComposer` sizing inconsistency; duplicated no-op config watcher; desktop device-listing side effect from phone-only output control; plus one early-return maintainability note |

**Top 3 priority simplifications:** (1) one Android `FileSource` open/size helper, (2) one `ChatHeader` action
model rendered in two layouts, (3) one shared action-menu (popup/sheet) + touch-long-press helper.

## Complexity Assessment

- **Project scale:** Pre-release messenger (`v0.0.6` in vision docs; Gradle `appVersion` 0.2.2), Kotlin Multiplatform
  with `:core` (1,796 JVM tests), `:composeApp` (464 JVM tests), Android host tests, 18 device tests. Production
  quality expectations: E2EE, Tor, SQLCipher, signing, R8, F-Droid constraints, documented owner decisions.
- **Mobile footprint:** 13 Kotlin files in `core/src/androidMain`, 30 in `composeApp/src/androidMain`, 1 in
  `androidApp`; 58 `composeApp/src/commonMain` Kotlin files changed; full branch diff `263 files, +11,351 / -2,095`.
- **Complexity judgement:** **Medium–High, proportionate to the feature set.** `BackgroundRunner`, `NodeService`,
  `AndroidCallSink`, `AndroidMediaNative`, and `DocumentRequests` are genuinely stateful Android work, not speculative
  abstraction. `Platform` remains seven small primitives; `androidApp` is kept to `MainActivity`, manifest, resources
  and packaging. No Redis/Kafka-style infrastructure overkill or premature abstraction was found.
- **Appropriate patterns:** `expect/actual` for input/capability/platform entry points (`touchInput()`,
  `platformCapabilities()`, `LocalFiles`); `Platform` members for things needing `Context` or test replacement
  (`AndroidPlatform`); `LocalWidthClass` for size/layout and `touchInput()` for input behaviour; `DocumentRequests`
  and `PermissionRequests` as activity-result bridges kept in the GUI layer; shared `jvmCommonMain` for
  `NioFileAccess`, `FileAppLogger`, and network keys; `PollingNetworkMonitor` shared by both JVMs.
- **Where complexity leaked:** a few duplicated openers/action builders and a couple of mobile-only branches written
  as special cases instead of joining the existing general helper.

## Key Issues Found

### Medium

#### M1 — Duplicate Android `FileSource` opening/size logic in three places (plus one duplicate size helper)

**Evidence:**
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/LocalFiles.android.kt:106-112` — `descriptorSize`
  opens a `ParcelFileDescriptor` and reads `statSize`; `openInput(source)` switches on `LocalPath` (`FileInputStream`)
  vs `ContentUri` (`openInputStream`).
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/media/SourceBytes.kt:25-28` — `open(source)` switches on
  `LocalPath` (`ParcelFileDescriptor.open`) vs `ContentUri` (`resolver.openFileDescriptor`).
- `core/src/androidMain/kotlin/org/yapyap/orchestrator/file/io/AndroidFileAccess.kt:20-43` — `size(source)` and
  `openReader(source)` switch on `LocalPath` vs `ContentUri`, opening a descriptor and `statSize` for size.

**Problem:** Four places decide how a `FileSource` becomes a file/descriptor/stream on Android. `descriptorSize` and
`AndroidFileAccess.size` are the same `openFileDescriptor(...).statSize` logic with slightly different error
handling. Any future `FileSource` variant or content-URI policy change must be made in all of them; `SourceBytes` and
`AndroidFileAccess` already both use `AutoCloseInputStream(descriptor).channel` separately.

**Impact:** Maintenance hazard, inconsistent null/throw behaviour (e.g. missing URI: `null` vs `IOException`), and
unnecessary duplicated code (≈35 LOC across four functions). Cross-module visibility (`core` internal vs
`composeApp`) is a real constraint, so the simplest win is within `composeApp` first.

**Recommendation:** Add one internal Android helper in `composeApp` (e.g. `gui/platform/FileSources.android.kt` or
in `LocalFiles.android.kt`) with `FileSource.openDescriptor(resolver)`, `FileSource.size(resolver)`, and
`FileSource.uri(context, name, type)`; have `LocalFiles.android` and `SourceBytes` use it. Keep `AndroidFileAccess`
as the core-side implementation (or later lift a tiny shared platform helper into a public core utility only if a
third consumer appears).

**Estimated effort:** ~30 minutes.

---

#### M2 — `ChatHeader` and `CompactChatHeader` duplicate the header's action set and More-sheet items

**Evidence:**
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/ChatHeader.kt:85-168` (general header: call, threads,
  pinned, members, search, leave, close)
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/ChatHeader.kt:194-273` (`CompactChatHeader`: back,
  call, search, members, `EllipsisV` More sheet with threads/pinned/leave)
- `ChatHeader.kt:248-268` rebuilds `ContextMenuItem` entries for threads/pinned/leave separately from the general row.

**Problem:** The Compact branch is a second implementation of the same action surface. Adding or renaming a header
action requires editing both composables and the More-sheet list; capabilities already have to be checked twice
(`LocalCapabilities.current.search` in both). This is a "special path" that should share the action definitions with
the general path even though the layout differs.

**Impact:** Drift risk (e.g. a new panel/action appears in one header only), duplicated labels/icons, and extra code
to maintain across every mobile layout change.

**Recommendation:** Define the header actions once (for example a small list of `HeaderAction`/`ContextMenuItem`
entries with icon, label, selected state, and callback, or a `ChatHeaderActions` value), then render them:
`CompactChatHeader` consumes the same action list (primary actions inline, the rest as the More sheet), and the
general `ChatHeader` consumes it inline. Keep only one place that knows the available actions.

**Estimated effort:** ~1–1.5 hours including a phone/tablet manual check.

---

#### M3 — Android call audio has two independent owners (`AndroidCallSink` and `AndroidMediaNative`) and one ignored contract parameter

**Evidence:**
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/session/AndroidCallSink.kt:132-165` — sets
  `audioManager.mode = MODE_IN_COMMUNICATION`, requests/abandons audio focus, listens to the communication device for
  proximity, holds the wake lock.
- `core/src/androidMain/kotlin/org/yapyap/media/AndroidMediaNative.kt:131-167` — sets/clears the communication device
  (`setCommunicationDevice`/`clearCommunicationDevice`) or pre-Android-12 speakerphone/Bluetooth SCO; routes in
  `PlayoutRoute` on WebRTC track start/stop (`:191-207`).
- `AndroidMediaNative.kt:131-133` — `setPlayoutDevice(device, active)` ignores `active`, while the JVM actual restarts
  recording/playout conditionally; `MediaNative` documents `active` as meaningful.

**Problem:** Call audio setup is split across the GUI session layer (`CallSink.inCall` driven by `CallNotifier`) and
the core media layer (`DefaultMedia.setPlayoutDevice` driven by `CallController`). Both objects hold
`AudioManager`, both react to call/route state, and correctness depends on the ordering of two unrelated flows. The
Android implementation also silently drops the `active` argument required by the shared `MediaNative` interface.

**Impact:** Future audio-routing changes (Bluetooth/Telecom, speaker selection, mode changes) need knowledge of two
modules and can race or disagree; the ignored `active` parameter is a contract smell that hides Android's
start/callback-driven routing model.

**Recommendation:** Either (a) move call-audio mode/focus/proximity and route handling into one Android owner (for
example `AndroidMediaNative` or a shared `AndroidCallAudio` used by `AndroidCallSink`), or (b) if the split is
intentional, document the owner boundary explicitly and at minimum make `setPlayoutDevice`'s `active` parameter
meaningful or clearly `@Suppress`-documented as Android-route-on-playout rather than silently unused. Prefer (a) for
fewer moving parts.

**Estimated effort:** 2–4 hours (higher if Telecom integration is planned soon).

### Low

#### L1 — JVM `readImageSize`/`readVideoShape` duplicate the header-reading block that Android already factored into `readHeader`

**Evidence:**
- `composeApp/src/jvmMain/kotlin/org/yapyap/gui/media/ImageSize.jvm.kt:10-18`
- `composeApp/src/jvmMain/kotlin/org/yapyap/gui/media/VideoShape.jvm.kt:9-18`
- Android counterpart: `composeApp/src/androidMain/kotlin/org/yapyap/gui/media/SourceBytes.kt:18-23` (`readHeader`) and
  thin actuals `ImageSize.android.kt` / `VideoShape.android.kt`.

**Problem:** Both JVM actuals repeat the same `when (LocalPath -> runGuarded { withContext(Dispatchers.IO) {
RandomAccessFile(...).use { ... } } }` block, including the same `ContentUri -> null` special case. Android solved this
with `readHeader`; the desktop path did not.

**Impact:** Small duplication, but a real inconsistency: a future change to error handling or opening policy would
need both JVM files updated.

**Recommendation:** Add a `readHeader(source, read)` helper in `jvmMain` mirroring `SourceBytes.kt`, or move the shared
shape into a small `jvmCommon`/`jvmMain` opener if it later diverges less. Both actuals become one-liners like the
Android ones.

**Estimated effort:** ~15 minutes.

---

#### L2 — Notification channel / launch-intent helpers are duplicated and `NodeService` takes a special PendingIntent path

**Evidence:**
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/session/NotificationSink.android.kt:36-42` and `:68-76`
  (`NotificationChannelCompat` creation; `launcherIntent(action, roomId)` helper)
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/session/AndroidCallSink.kt:63-82` (second channel creation) and
  `:109` (uses `launcherIntent`)
- `composeApp/src/androidMain/kotlin/org/yapyap/NodeService.kt:110-123` — creates its own `NODE_CHANNEL` channel and
  builds `PendingIntent.getActivity` directly from `getLaunchIntentForPackage`, bypassing the shared
  `launcherIntent`/`openRoomIntent` helpers; its notification id `NODE_NOTIFICATION_ID = 1` also shares the numeric
  value with `MESSAGE_NOTIFICATION_ID = 1` (different tags, so no collision today, but easy to misread).

**Problem:** Three notification surfaces each recreate channel boilerplate and two of them share launch-intent
construction, while `NodeService` is a special path that builds its own intent/flags. The numeric id coincidence is
fragile if tags ever change.

**Impact:** Low, but channel metadata and launcher-intent flags can drift; a developer changing how the app is opened
must remember the NodeService exception.

**Recommendation:** Extract a small internal `AndroidNotifications` helper (channel creation, `launchIntent`/`openRoomIntent`
and id constants), use it in `AndroidNotificationSink`, `AndroidCallSink`, and `NodeService`. Keep notification ids in
one place (e.g. `NODE_NOTIFICATION_ID = 3` or named tag use) so tagged vs untagged notifications are obviously
distinct.

**Estimated effort:** ~45 minutes.

---

#### L3 — Notification permission uses a one-off ActivityResult launcher while other runtime permissions use `PermissionRequests`; the two activity-result bridges share the same mechanics

**Evidence:**
- `androidApp/src/main/kotlin/org/yapyap/MainActivity.kt:37-38` (`registerForActivityResult(RequestPermission())`
  for `POST_NOTIFICATIONS`, chaining to `askBatteryExemption`)
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/PermissionRequests.kt:20-56` (shared
  `PermissionRequests.request` path used by `CallPermissions.android.kt`)
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/DocumentRequests.kt:32-96` — same registration-on-create,
  lifecycle observer, main-thread continuation, cancel-previous-waiter pattern as `PermissionRequests`.

**Problem:** `POST_NOTIFICATIONS` is a special exception to the shared permission path; it duplicates the
`PermissionRequest` launch/result plumbing in `MainActivity`. Separately, `DocumentRequests` and `PermissionRequests`
are two hand-written implementations of the same "register launcher in `onCreate`, hold current waiter, resume on
main thread, clear on destroy" mechanic.

**Impact:** Small maintenance cost; permission-request behaviour (e.g. cancellation/activity recreation semantics)
can diverge between the notification permission and the rest. Do not abstract the two bridges prematurely, but the
duplicate lifecycle/continuation mechanics are easy to keep aligned.

**Recommendation:** Let `PermissionRequests` handle the notification permission too (e.g. add a single-permission
helper or a callback-aware request), with `MainActivity` only chaining the battery exemption on completion. If a third
ActivityResult bridge is ever added, extract the registration/continuation boilerplate.

**Estimated effort:** ~30 minutes.

---

#### L4 — Popup/sheet action-menu and touch long-press plumbing is repeated across components, with two different gesture implementations

**Evidence:**
- `MessageRow.kt:181-213` — builds `openActionSheet()` + `LocalOpenSheet` sheet; desktop path via
  `onMessageSecondaryPress { menuAt = ... }`; custom `onTouchLongPress` (`MessageRow.kt:467-483`) with
  `PressedTarget` clearing/consumption rules.
- `CallStrip.kt:831-873` — builds the same `ContextMenuItem` list once for `YapContextMenu` and `YapActionList` sheet,
  but uses a second gesture implementation (`detectTapGestures(onLongPress = ...)` at `:858-866`).
- `ChatHeader.kt:244-268` and `AudioOutputControl.kt:39-58` — each repeats `openSheet { dismiss ->
  YapActionList(items, dismiss) }` with their own item construction.
- Standard: `.maister/docs/standards/frontend/components.md` §"Action menus: a popup for a pointer, a sheet for
  touch" and `.maister/docs/standards/frontend/responsive.md` ("Behaviour follows the input, size the width class").

**Problem:** The standard already defines the one-list/two-renderings model, but each call site re-implements the
popup-vs-sheet branch and the sheet-opening ceremony. The two touch gesture implementations also differ subtly
(`MessageRow` deliberately does not consume the initial press so taps still reach links/names; `CallStrip` uses
`detectTapGestures`), which is easy to get wrong when a new touch surface is added.

**Impact:** Duplicated branching and gesture semantics; adding a new action menu means copying the pattern and
remembering which gesture behaviour it needs.

**Recommendation:** Add one small component/modifier in `gui/components` (for example a `YapActionMenu` that takes
`items`, optional `header`, and an anchor/trigger, and selects popup vs sheet based on `touchInput()`), plus one
reusable `Modifier.onTouchLongPress` helper (with documented consume/child-click semantics) used by both `MessageRow`
and `CallStrip`. Keep `LocalOpenSheet`/`YapActionList` as the host implementation; do not over-generalize beyond the
existing `ContextMenuItem` model.

**Estimated effort:** ~1–2 hours plus phone/desktop smoke check.

---

#### L5 — `ChatComposer` sizes controls from `touchInput()` while the rest of the mobile UI sizes from `LocalWidthClass`; the written standard says not to branch size on input

**Evidence:**
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/ChatComposer.kt:131-135` — `val touch = touchInput()`,
  `val compact = LocalWidthClass.current == WidthClass.Compact`; `buttonSize = if (touch) TouchTarget else LineHeight`
  and the same choice at `:201-216`, `:283-297`.
- Width-class sizing elsewhere: `CallBar.kt:70`, `CallStrip.kt:222`, `ChatHeader.kt:85,194-205`, `RoomList.kt:93`,
  `SettingsModal.kt:248,270-271` (`compact` for height/padding).
- Standard: `.maister/docs/standards/frontend/responsive.md` §"Behaviour follows the input, size the width class" says
  "Never branch an input behaviour on the width class ... or a size on `touchInput()`", but its own evidence list says
  `ChatComposer` (send button, 48 dp buttons) is gated on `touchInput()`.

**Problem:** The rule and implementation disagree, and the sizing model is inconsistent across components: a touch
tablet at Medium/Wide gets 48 dp composer buttons but a small-padded general `ChatHeader` / 44 dp call-strip controls
(and `ChatHeader`'s Compact branch is gated on `Compact && onBack != null`, so Medium touch gets the desktop header).
The intent ("behavior follows input; size follows width class") is sound, but currently neither rule nor code is
uniform.

**Impact:** Inconsistent touch ergonomics on tablets and confusion for future contributors about which rule to follow.

**Recommendation:** Pick the documented rule or explicitly update the standard and comment. Preferred pragmatic fix:
use width class for `buttonSize`/`iconSize`/padding in `ChatComposer` (as `CallBar`/`CallStrip` do), keep
`touchInput()` only for the send-button/long-press behaviours, and update the standard's evidence line. If touch-based
sizing is intentional for the composer, document why it differs and update the standard rule accordingly.

**Estimated effort:** ~30 minutes + a quick phone/tablet/preview check.

---

#### L6 — No-op `ConfigFileWatcher` is duplicated as anonymous objects in Android platform and test platform

**Evidence:**
- `core/src/androidMain/kotlin/org/yapyap/wiring/OrchestratorFactory.android.kt:66-69`
- `core/src/jvmTest/kotlin/org/yapyap/orchestrator/TestPlatform.kt:41-43`

**Problem:** Both write the same anonymous `object : ConfigFileWatcher { override fun changes(): Flow<Unit> =
emptyFlow() }`. This is the "no watcher on a phone / in tests" special path; the implementation detail is duplicated.

**Impact:** Trivial; still an easy consistency drift if the interface grows.

**Recommendation:** Add `ConfigFileWatcher.None` (or `NoOpConfigFileWatcher`) in `core/src/commonMain/kotlin/org/yapyap/config/ConfigFileWatcher.kt`
and reuse it in both places.

**Estimated effort:** ~5 minutes.

---

#### L7 — `AudioOutputControl` causes desktop calls to collect `Media.devices` even though it renders nothing without phone routes

**Evidence:**
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/MainShell.kt:210-214` — the `outputControl` lambda
  executes `val devices by runtime.media.devices.collectAsState()` unconditionally inside `CallBar`/`CallStrip`.
- `AudioOutputControl.kt:35-38` — filters `devices` for `kind == SPEAKER && route != null` and returns early;
  desktop devices have no `AudioRoute` (`MediaTypes.kt:39-51`).
- `DefaultMedia` (`core/.../media/DefaultMedia.kt`) defines `devices` as `native.devices().stateIn(scope,
  SharingStarted.WhileSubscribed(), emptyList())`; JVM `JvmMediaNative.devices()` opens a `callbackFlow` and lists
  media devices on collection.

**Problem:** The mobile-only output picker is passed as a lambda to both call surfaces; invoking the composable on
desktop starts collecting `runtime.media.devices` before `AudioOutputControl` can filter out the desktop devices, so
every desktop call now touches/registers the audio device subsystem for a control that renders nothing. This is the
kind of "mobile path leaks into the general path" side effect worth avoiding.

**Impact:** Small unnecessary work and coupling on desktop; contradicts the `DefaultMedia` contract comment that
devices are listed only while someone watches them.

**Recommendation:** Gate collection behind a capability/flag before collecting (for example a `callOutputRoutes`
capability on `Capabilities` false on desktop, or check a cheap `LocalCapabilities`/platform flag in the lambda before
`collectAsState`), or let `AudioOutputControl` own the collection but accept a `hasRoutes` flag so desktop returns
before subscribing.

**Estimated effort:** ~20–30 minutes.

---

#### L8 — `VoicePane` uses an early `return` mid-composable to skip the video section (maintainability note)

**Evidence:** `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/settings/VoicePane.kt:326` —
`if (!capabilities.video && !capabilities.screenShare) return` followed by the "Advanced video" section.

**Problem:** Early return in a long composable is a subtle guard: any future section appended after this line silently
disappears on platforms without video/screen share, and readers must scroll to notice the gate.

**Impact:** Low; readability/maintenance hazard rather than a current bug.

**Recommendation:** Wrap the remaining block in `if (capabilities.video || capabilities.screenShare) { ... }` (or
extract `AdvancedVideoSection(capabilities)`), keeping the same rendering.

**Estimated effort:** ~10 minutes.

## Developer Experience

- **Strengths:** The mobile code is exceptionally well commented; docs and file maps in `docs/mobile/` make the
  ownership of Android pieces clear. Platform seams are small and consistent (`Platform` vs `expect fun` rules in
  `docs/mobile/plan.md` and `Platform.kt`). Build rules are documented and CI/test wiring covers Android host tests.
  Debug tools/emulator instructions are in the plan. The `WidthClass`/`touchInput()` pair is a clean mental model when
  followed consistently.
- **Friction points:** The duplicated `FileSource` openers force Android file work to be done in multiple places
  (M1). The two independent call-audio owners (M3) make audio debugging require reading both `composeApp` and `core`.
  Touch/menu plumbing has two gesture styles (L4), and the sizing rule has a documented contradiction (L5), which can
  cost a contributor time deciding whether to branch on `touchInput()` or `LocalWidthClass`. `AndroidPlatform`'s
  no-op config watcher and `NodeService`'s special PendingIntent path are small "remember the exception" traps (L2, L6).
- **No intrusive automation:** Android-specific tests and CI changes are opt-in (`connectedAndroidDeviceTest`, host
  tests) rather than running device software unexpectedly; desktop behavior is preserved by JVM tests. Good.

## Requirements Alignment

No separate `spec.md` exists; alignment is checked against `docs/mobile/plan.md` (Phases 1–9 done, Phases 10–13 iOS
outline) and `docs/mobile/android-finish.md` (Phases A–K status).

**Aligned and verified by inspection:**
- Android build split: `:androidApp` exists only when `enableAndroid`; `:core`/`:composeApp` are AGP 9 multiplatform
  libraries; `jvmCommonMain` shares `NioFileAccess`, `FileAppLogger`, `NetworkKeys`; Gradle wiring reruns governance
  tests on `androidMain`/`androidApp/src` changes. Matches plan Phase 1b.
- Core platform: `AndroidKeystoreKeyringSessionFactory`, `AndroidEncryptedDriverFactory`, `AndroidNetworkMonitor`,
  `AndroidMediaNative` (voice only), `AndroidFileAccess`, `AndroidPlatform` primitives, `DeviceType.ANDROID`. Matches
  Phase 2/8.
- Lifecycle/background: `YapYapApplication`, `NodeService` (`specialUse` + `microphone` when recording),
  `BackgroundRunner` (always-on vs periodic), `SyncWorker`, `LingerWorker`, `BootReceiver`, battery exemption ask in
  `MainActivity`; relay opt-out default in `RuntimeConfig.runtimeDefaultsFor` and `Settings.kt`. Matches Phases 3–4
  and owner decisions.
- Files/sharing: `DocumentRequests` with unclaimed-pick handling, `StoredFileProvider`, `LocalFiles.android`
  picker/open/save, `ShareReceiver`, `IncomingShare`, `copyOnly` tray handling. Matches Phase 7.
- Touch/Compact shell: `WidthClass`, `CompactShell`/`RailDrawer`/`YouSheet`, `BackPressHandler` + `ScrimOverlay`,
  `YapBottomSheet`, `YapActionList`, `LocalOpenSheet`, compact settings/header/composer/emoji sheet. Matches Phases
  5–6 and the responsive/components standards (with L5 exception noted).
- Calls/notifications/files: `AndroidCallSink`, `CallNotifier`, `CallSink`, `NotificationSink.android` with
  per-room tag + `OPEN_ROOM` intent, `askCallPermissions`, `AndroidMediaNative` audio routes. Matches Phase 8.
- Release: R8/ProGuard, signing properties, ABI splits, version code scheme, `dependenciesInfo` off, `allowBackup=false`,
  data extraction rules. Matches Phase 9.
- iOS: `MainViewController`, stub `OrchestratorFactory.ios` `TODO`, iOS `LocalFiles` unsupported throw, iOS capability
  actuals; matches Phases 10–13 outline (iOS only compiles).
- No requirement inflation or unrequested feature work found in the mobile paths beyond the documented plan
  (Phase 7 QR was explicitly deferred; no CameraX/ZXing was added).

**Alignment deviations / small mismatches:**
- L5 (sizing rule/base mismatch) is a deviation from the frontend responsive standard's stated rule.
- L8 (early return) is a maintainability deviation from the surrounding section-gating style, not a behavior mismatch.
- `SettingsNav` comment "touch-sized rows" at `SettingsModal.kt:247` sizes rows by `compact` (`:248,270`), which is
  correct by the standard but the comment conflates touch with Compact; worth correcting wording when touching L5.

## Context Consistency

- **Contradictory patterns / duplicated paths:** see M1 (Android source opening), M2 (header actions), M3 (call audio
  split), L1 (JVM header reading), L2 (notification helpers), L3 (activity-result bridges/permission exception), L4
  (action-menu/gesture plumbing), L6 (no-op watcher), L7 (mobile control influencing desktop).
- **No dead code / abandoned patterns found** in the reviewed mobile additions: new Android actuals are referenced
  from common code or factories; iOS stubs are intentional and documented; `SecondaryClick.*` platform files were
  removed as part of unifying the common long-press path; `DataDir` helpers are pre-existing platform seams.
- **Consistent model use:** `FileSource` is the single file-source vocabulary; `MediaDevice.route` cleanly carries
  phone-only route data rather than adding platform checks inside `Media`; `CallSink`/`NotificationSink`/`TaskbarBadge`
  NoOp singletons are used consistently; `LocalCapabilities` gates features (video/screenShare/voiceDetection) in one
  place rather than ad-hoc platform checks.
- **Minor context/info gaps:** `AndroidCallSink` and `AndroidMediaNative` both document call-audio ownership in
  separate comments, but no single document names the split boundary (M3); `ChatComposer`'s `touch` sizing and the
  standard's evidence contradict each other (L5).

## Recommended Simplifications (Top 3)

### 1. One Android `FileSource` open/size helper (M1)

**Before** (three/four divergent blocks):

```kotlin
// LocalFiles.android.kt
private fun ContentResolver.openInput(source: FileSource): InputStream = when (source) {
    is FileSource.LocalPath -> FileInputStream(source.path.toString())
    is FileSource.ContentUri -> openInputStream(Uri.parse(source.uri)) ?: throw IOException(...)
}
private fun ContentResolver.descriptorSize(uri: Uri): Long? =
    runGuarded { openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { s -> s >= 0 } } }.getOrNull()

// SourceBytes.kt
private fun open(source: FileSource): ParcelFileDescriptor = when (source) {
    is FileSource.LocalPath -> ParcelFileDescriptor.open(File(source.path.toString()), MODE_READ_ONLY)
    is FileSource.ContentUri -> checkNotNull(appContext().contentResolver.openFileDescriptor(Uri.parse(source.uri), "r"))
}
```

**After** (one helper in `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/FileSources.android.kt`):

```kotlin
internal fun FileSource.uri(context: Context, name: String? = null, type: String? = null): Uri = when (this) {
    is FileSource.LocalPath -> name?.let { StoredFileProvider.uriFor(context, File(path.toString()), it, type!!) }
        ?: Uri.fromFile(File(path.toString()))
    is FileSource.ContentUri -> Uri.parse(uri)
}

internal fun ContentResolver.openDescriptor(source: FileSource): ParcelFileDescriptor = when (source) {
    is FileSource.LocalPath -> ParcelFileDescriptor.open(File(source.path.toString()), MODE_READ_ONLY)
    is FileSource.ContentUri -> checkNotNull(openFileDescriptor(Uri.parse(source.uri), "r"))
}

internal fun ContentResolver.sizeOf(source: FileSource): Long? = runGuarded {
    openDescriptor(source).use { it.statSize.takeIf { s -> s >= 0 } }
}.getOrNull()
```

`LocalFiles.android` (`openInput`/`descriptorSize`/`openFile`), `SourceBytes.open`, and the GUI-side callers use
these; `AndroidFileAccess` keeps its core-side implementation (cross-module `internal` boundary) or later uses a
small public core helper if a third consumer appears.

**Impact estimate:** removes ~20–30 duplicated lines, one error-handling policy for content URIs, one place to update
if `FileSource` grows; no behavior change expected.

### 2. One `ChatHeader` action model, two layouts (M2)

**Before:**

```kotlin
// general ChatHeader builds its own buttons...
if (LocalCapabilities.current.search) { ... }
YapIconButton(CommentDots, onOpenThreads, ...)
YapIconButton(Thumbtack, onOpenPinned, ...)
YapIconButton(Users, onOpenMembers, ...)
YapIconButton(SignOutAlt, onLeave, ...)

// CompactChatHeader rebuilds the same callbacks and More-sheet items...
onStartCall?.let { StartCallButton(it, COMPACT_ICON_PADDING) }
YapIconButton(Search, onOpenSearch, ...)
YapIconButton(Users, onOpenMembers, ...)
YapIconButton(EllipsisV, { openSheet { YapActionList(listOf(
    ContextMenuItem(CommentDots, desc_threads) { onOpenThreads() },
    ContextMenuItem(Thumbtack, desc_pinned) { onOpenPinned() },
    null,
    ContextMenuItem(SignOutAlt, desc_leave_room, danger = true) { onLeave },
), dismiss) } }, ...)
```

**After:** build a single `ChatHeaderActions`/`List<HeaderAction>` once in `ChatHeader` (including the More-sheet
entries), then pass the list to either the full row or `CompactChatHeader`:

```kotlin
val actions = remember(...) { chatHeaderActions(
    onStartCall, onOpenThreads, onOpenPinned, onOpenMembers, onOpenSearch, onLeave, onCloseView,
    capabilities = LocalCapabilities.current,
) }
if (LocalWidthClass.current == WidthClass.Compact && onBack != null) {
    CompactChatHeader(title, actions, onBack, modifier)
    return
}
ChatHeaderRow(title, actions, onBack, modifier)
```

`CompactChatHeader` only decides which primary actions stay inline and puts the rest in the More sheet from the same
list.

**Impact estimate:** removes ~35–50 duplicated lines/labels and eliminates drift; adding a header action touches one
list. Layout code remains separate as it should.

### 3. Shared action-menu/long-press helper (L4)

**Before:** each site repeats:

```kotlin
// CallStrip.kt
val openSheet = LocalOpenSheet.current
val touch = touchInput()
when {
    !menuEnabled -> Modifier
    touch -> Modifier.pointerInput(Unit) {
        detectTapGestures(onLongPress = {
            openSheet { dismiss -> YapActionList(sheetItems, dismiss) { ... } }
        })
    }
    else -> Modifier.onSecondaryPress { menuAt = ...; true }
}
```

**After:** a small `YapActionMenu` / `Modifier.actionMenuTrigger` in `components`:

```kotlin
val actionMenu = rememberActionMenu(menuItems, header = menuHeader)
// touch: long-press opens LocalOpenSheet + YapActionList; pointer: offset popup
// box modifier:
Modifier.actionMenuTrigger(enabled = menuEnabled, menu = actionMenu)
```

`MessageRow` and `CallStrip` use the same gesture modifier (with the pressed-target hook as an optional callback),
`ChatHeader`/`AudioOutputControl` call `actionMenu.openSheet()` directly instead of repeating
`openSheet { YapActionList(items, dismiss) }`.

**Impact estimate:** removes the repeated `when (touch) { popup vs sheet }` branches and unifies the two long-press
implementations; fewer places to get consume/focus/rememberUpdatedState semantics wrong. Keep the helper thin — the
`ContextMenuItem` model and `YapActionList` stay as-is.

## Summary Statistics

| Metric | Current | After top simplifications (estimated) |
|--------|---------|---------------------------------------|
| Android `composeApp` source files | 30 | ~30 (one helper added; duplicated private helpers removed from 2 files) |
| `FileSource` Android open/size implementations | 4 | 2 (GUI helper + core `AndroidFileAccess`) |
| `ChatHeader` action definitions | 2 (+ More list) | 1 action model, 2 layout renderers |
| Touch long-press implementations | 2 | 1 shared modifier |
| Notification channel builders | 3 | 1 shared helper (3 call sites) |
| No-op config watcher implementations | 2 | 1 |
| Estimated duplicated lines removed / consolidated | — | ~120–180 LOC net reduced or centralized across M1/M2/L1/L2/L4/L6 |
| Estimated review effort for top 3 | — | ~2.5–4 hours (M1 ~30 min, M2 ~1–1.5 h, L4 ~1–2 h) |

## Conclusion

The mobile branch is **not over-engineered** for the project's scale and constraints; it follows the documented
KMP/platform-seam conventions and the mobile plan closely. The findings are about **duplication and consistency**
rather than unnecessary architecture, with no critical or high-severity problems.

**Action items, in priority order:**
1. **Do now (M1):** unify the GUI-side Android `FileSource` opener/size helpers (`LocalFiles.android`,
   `SourceBytes`), and consider whether `AndroidFileAccess` should share the same contract.
2. **Next (M2):** define `ChatHeader` actions once and render them in the full and Compact layouts from the same
   list/More-sheet data.
3. **Next (L4):** give action menus and touch long-press one small shared helper in `components`.
4. **Then (L1, L2, L3, L6, L7, L8):** low-effort consolidations (JVM header helper, notification helper,
   permission-path unification, no-op watcher, desktop device-listing guard, `VoicePane` guard).
5. **Before more call work (M3):** decide the single owner of Android call audio routing/mode/focus and make
   `MediaNative.setPlayoutDevice`'s `active` contract honest on Android.
6. **Standards follow-up (L5):** reconcile `ChatComposer`'s touch-based sizing with the responsive standard (or
   update the standard's rule to match the intended tablet touch behaviour) so contributors have one rule.

**Overall effort for all findings:** ~5–8 hours, dominated by M3 (call-audio ownership) and M2/L4 UI consolidation;
the rest are 5–45 minute cleanups. None block the mobile phases; they reduce future drift and keep the general paths
as the default.
