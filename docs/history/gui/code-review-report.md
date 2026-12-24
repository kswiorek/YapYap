# Code Review Report

**Date**: 2026-11-30 **Path**: `composeApp/src` (commonMain, jvmMain, androidMain, iosMain, commonTest, jvmTest; about
13.7k lines)
**Scope**: all (quality, security, performance, best practices), reviewed against
`.maister/docs/standards/{frontend,global,testing}` and `docs/modules/gui-api.md`
**Status**: ⚠️ Issues Found (no security-critical findings; 3 real correctness bugs and a large clean-code backlog)

## Summary

- **Critical**: 0
- **Warnings**: 46
- **Info**: 21
- Files analysed: about 120 (all `.kt` under `composeApp/src`)

Security: nothing critical. No secrets, no injection, no path traversal. Embed fetching is bounded (scheme check, 3
redirects, 10 MB image cap, 512 KB HTML cap, timeouts). `GuiApiBoundaryTest` passes by construction: no GUI file imports
outside the allow-list.

Where the problems are:

- The old code (`MainShell`, `SettingsModal`, `ChatView`, `RoomMemberDialogs`, `SponsorDialog`, `RefusalText`,
  controllers) has the most issues.
- The Nov 2026 code (`files/*`, `embeds/*`, `media/*`, `platform/*`) is largely clean. Its remaining issues are listed
  in the batches below, mostly hardcoded English and a few duplicates.

---

## Real bugs (fix first, need judgment)

| ID | Location                                                                         | Problem                                                                                                                                                                                                                                                                                                                                             | Fix                                                                                                                               |
|----|----------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| B1 | `screens/shell/ChatView.kt:399-402` with `state/ChatController.kt:152-162`       | Enter calls `controller.send(composer, maxBytes)` and then clears `composer` whenever it is non-blank. The composer accepts up to `maxBytes + 512` bytes, so an over-limit message sets `sendError` and the typed text is erased. A refused file send (`sendWithFiles` → `Refused`) also loses the text.                                            | `send` should return whether it accepted the text, or the controller should own the draft. Clear the composer only on acceptance. |
| B2 | `screens/shell/ChatView.kt:154-156`                                              | `ChatController` is built inside `remember(roomId)` with `{ names[it] }`, `localId` and `onError` captured once. `names` (a new Map per accounts change) and `localId` go stale: typing indicators show nothing for accounts that appear later, and the pending-dedupe `it.accountId == localId` breaks if `localId` was null at first composition. | Pass `rememberUpdatedState` lambdas, or move name and local-id resolution into the controller from `runtime.identity` flows.      |
| B3 | Many `runCatching { suspend… }` sites (see CE-1)                                 | `runCatching` catches `CancellationException` around suspend calls. For example, in `ChatController.send` (line 174) a cancelled scope marks the message "failed". `SponsorDialog` (lines 120, 147) `catch (e: Exception)` swallows cancellation and writes state. This breaks the standard "one catch-and-log shape: rethrow cancellation".        | One shared helper that rethrows cancellation (see CE-1).                                                                          |
| B4 | `screens/createroom/CreateRoomDialog.kt` + `MainShell.kt:456-474`                | `onCreate` launches a coroutine with no busy state. A double Enter or double click creates two rooms, because the dialog stays open until the result arrives.                                                                                                                                                                                       | Add a `creating` flag from the caller and disable the confirm button and Enter while it is set.                                   |
| B5 | `androidMain`/`iosMain` `copyToClipboard` and `openUrl` actuals are empty bodies | `MainShell` and the setup screens toast "copied" after calling them, so the user is told something succeeded when nothing happened.                                                                                                                                                                                                                 | Either implement them, or make them return a result so the UI doesn't claim success.                                              |

---

## Batches (independent, by file)

Legend: **M** = mechanical, safe for a cheaper model; **J** = needs judgment.

### Batch A: Dead code deletion (M)

Touches: `Platform.kt` + 4 actuals (`jvmMain/.../Platform.jvm.kt`, `androidMain/.../Platform.android.kt`,
`iosMain/.../Platform.ios.kt`), `commonTest/ComposeAppCommonTest.kt`, `gui/navigation/WindowSizeClass.kt`,
`gui/theme/YapMotion.kt`, `gui/theme/YapTheme.kt`, `gui/state/ReadStateStore.kt`, `gui/state/SetupController.kt`,
`gui/identity/DeviceNames.kt`, `gui/capabilities/Capabilities.kt` + `App.kt:13-14,45-47`,
`gui/screens/shell/MainShell.kt`, `gui/components/Dialogs.kt`, `gui/screens/shell/RoomList.kt`.

- A1: `Platform.kt` (`Platform`, `getPlatform`, `JVMPlatform`/`AndroidPlatform`/`IOSPlatform`) has no callers.
  `ComposeAppCommonTest.example()` asserts `3 == 1 + 2`. Delete all of it.
- A2: `WindowSizeClass.kt` (whole file, `@Suppress("unused")`) has no callers. Delete.
- A3: `YapMotion.kt`: `YapMotion` and `YapFocusRingWidth` are unused. Delete the file. (`App.kt:113` hardcodes `4_000`
  where `TOAST_HOLD_MS` would fit. Either use it or delete it.)
- A4: `YapTheme.kt:242-292`: `YapDimens` and `YapSpace` have zero references. Delete both. `YapRadius.lg/xl/xxl/round`
  have zero references. Delete those too.
- A5: `ReadStateStore.kt:16-33`: `togglePin` and `toggleMute` are `@Suppress("unused")`. Delete them. Also delete the
  whole class and give `UiPreferencesController` `markRead`/`saveDraft` (it has a single consumer and only wraps
  `prefs.update`). That second part needs judgment; the first part is mechanical.
- A6: `SetupController.kt:82-96`: `sponsorErrorMessage` and `sponsorOutcomeMessage` are `@Suppress("unused")` and have
  zero callers. Delete them. Also delete `reset()` (line 31), which is never called.
- A7: `DeviceNames.kt:13-15`: `LIST_VERSION` is `@Suppress("unused")`. Delete it.
- A8: `Capabilities.kt`: only `embeds` is read (`MessageEmbeds.kt:53`). The other 25 flags and the whole "STUB today"
  model are dead. Delete the file together with `App.kt:45-47` and `MessageEmbeds.kt:53`, or reduce it to what is read.
  J (the owner may want the readiness model kept, though it is unused).
- A9: Hacks that keep a value "used":
    - `MainShell.kt:408-409`: `@Suppress("UNUSED_EXPRESSION") details`. Delete. The
      `val details by detailsState.collectAsState()` is already used above in `trailingOverlay`.
    - `MainShell.kt:891-892`: `AvailabilityLabel.ONLINE` as a bare expression, there only to keep an import alive.
      Delete the expression and the import if it is unused.
    - `Dialogs.kt:83-87,102-103`: `accent` is computed and discarded, so toast kind has no visual effect. Either use it
      (accent bar) or delete the `when`. J.
- A10: `RoomList.kt:183`: `(if (item.unread) bodySmMedium else bodySmMedium.copy()).copy(` is a no-op branch. Replace
  with `bodySmMedium.copy(`.
- A11: `RoomList.kt:201-212`: `val typingShown = false` and `if (!typingShown)` are dead. Remove the variable and the
  `if`.
- A12: `ChatView.kt` `groupItems`: `currentAuthor = null` after `flush()` at line ~495 is redundant (`flush` already
  clears it). The `else` branch at ~503-505 repeats the assignment of `currentStart`.
- A13: `UiPreferences.kt`: fields with zero readers outside this file are `groupSpacing`, `chatTextSize`,
  `underlineLinks`, `showAvatars`, `showStatusDots`, `reduceMotion`, `highContrast`, `saturation`, `showUnreadBadges`,
  `notifyWhenFocused`, `taskbarBadge`, `showMemberListByDefault`, and `ChatPrefs.messageDisplay` (a duplicate of
  `AppearancePrefs.messageDisplay`). The `accent`, `density`, `sidebarWidth` and `NotificationPrefs.sound`/
  `desktopNotifications` fields are only read by the Settings pane that displays them and nothing consumes them. Delete
  the unread fields; J for the "displayed but not consumed" ones (Settings shows "Soon"-style rows for them).
- A14: `NotificationSink` and `platformNotificationSink()` (`session/NotificationSink.kt`, 3 actuals hidden in
  `DataDir.*.kt`) are plumbed into `YapSession.notificationSink` but `notify` is never called. Delete, or implement. J.
- A15: `Sha256.kt`: delete the private `Int.rotateRight` (stdlib has `Int.rotateRight`). See also E-4.

### Batch B: Import hygiene (M)

Touches: `App.kt`, `components/StubPage.kt`, `components/YapSwitch.kt`, `components/YapTextField.kt`,
`components/Avatar.kt`, `screens/setup/SetupScreen.kt`, `screens/setup/RecoveryKeyModal.kt`,
`screens/reset/ResetScreens.kt`, `screens/shell/RoomList.kt`, `screens/shell/UserPanel.kt`, `screens/shell/ChatView.kt`,
`screens/shell/RightPanel.kt`, `screens/shell/RoomMemberDialogs.kt`, `screens/shell/MainShell.kt`,
`screens/settings/SettingsModal.kt`, `screens/quickswitcher/QuickSwitcher.kt`, `state/SetupController.kt`,
`state/ReadStateStore.kt`, `mentions/MentionMatcher.kt`, `jvmMain/main.kt`, `jvmMain/CaptionIcons.kt`,
`jvmMain/.../OpenUrl.jvm.kt`, `jvmMain/.../Clipboard.jvm.kt`, tests.

- B1 Star imports (the owner bans them; `.editorconfig` is meant to enforce it, but the build does not catch Compose or
  resource stars):
    - `components/StubPage.kt:4` (`layout.*`)
    - `screens/setup/SetupScreen.kt:6,10,17` (`layout.*`, `runtime.*`, `components.*`)
    - `screens/setup/RecoveryKeyModal.kt:4,10`
    - `screens/shell/RoomMemberDialogs.kt:6,12,19,21` (`layout.*`, `runtime.*`, `solid.*`, `components.*`)
    - `App.kt:4,6,35` (also `generated.resources.*`)
    - `commonTest/.../EmbedPreviewsTest.kt:4-6`, `InviteCodeTest.kt:3`
    - The same in other screen files (run `grep -rn 'import .*\*$' composeApp/src`).
      Replace with explicit per-symbol imports.
- B2 Inline fully-qualified names where an import works:
    - `androidx.compose.ui.text.style.TextOverflow.Ellipsis`: RoomList 191,209; UserPanel 53,59; StubPage 35,46,54
      (`TextAlign`); SettingsModal 287,325,480,504,512,542,571,578,1426; RoomMemberDialogs 134,264,411; ChatView
      208,418,607; RightPanel 114,355; YapTextField 65,69 (`BasicText`, `TextOverflow`).
    - `Avatar.kt:42,45,107-108` (`TextStyle`, `FontWeight`, `TextUnit`, `TextUnitType`). Delete the private
      `Float.toSp()` and use `.sp` (`androidx.compose.ui.unit.sp`).
    - `App.kt:45,75` `androidx.compose.runtime.CompositionLocalProvider` (the star import already covers it).
      `App.kt:113` `kotlinx.coroutines.delay`.
    - `ResetScreens.kt:44,47,95,97` (`Column`, `Alignment`). `YapSwitch.kt:72,85` (`Column`, `Spacer`).
      `RoomList.kt:111,114,147` (`YapButton`, `YapButtonVariant`, `Color`). `QuickSwitcher.kt:86` (`YapTextField`).
    - `SettingsModal.kt:1278,1280,1342-1343,1384,1387,1390` (`PasswordVisualTransformation`, `VisualTransformation`,
      `kotlin.time.Duration`).
    - `SetupController.kt:89-94` (`SponsorOutcome`). `ReadStateStore.kt:11-35` (`RoomId`). `MentionMatcher.kt:41`
      (`kotlin.uuid.Uuid`). `MainShell.kt:340` (`MutableStateFlow`).
    - `ChatView.kt:530-542` (`kotlinx.datetime.Month` ×13).
    - `main.kt:202,212,224,242-244` (`YapSession`, `java.awt.Window`, `Rectangle`), `main.kt:142-143` (`ImageIO`),
      `main.kt:~110` (`java.awt.Color`). `CaptionIcons.kt:143` (`DrawableResource`). `OpenUrl.jvm.kt`,
      `Clipboard.jvm.kt` (`java.awt.*`). `DataDir.jvm.kt:8` (`java.io.File`).
- B3: `SetupController.kt:15` imports `kotlin.coroutines.cancellation.CancellationException`. Every other file uses
  `kotlinx.coroutines.CancellationException`. Make them consistent.

### Batch C: Hardcoded English to string resources (M for the literals, J for `RefusalText` and the controllers)

Touches: `res/values/*.xml` (add strings), `App.kt`, `components/Dialogs.kt`, `components/YapButton.kt`,
`screens/shell/MessageText.kt`, `screens/shell/RoomList.kt`, `screens/shell/UserPanel.kt`, `screens/shell/MainShell.kt`,
`screens/settings/SettingsModal.kt`, `screens/setup/SetupScreen.kt`, `screens/setup/SponsorDialog.kt`,
`screens/createroom/CreateRoomDialog.kt`, `screens/reset/ResetScreens.kt`, `state/*`, `session/YapSession.kt`,
`copy/RefusalText.kt`, `files/FilesController.kt`, `mentions/MentionMatcher.kt`, `jvmMain/main.kt`,
`jvmMain/.../LocalFiles.jvm.kt`.

Display text that is not from resources:

- `App.kt:40,88,145,176` and `SetupScreen.kt:44`: "YapYap" (brand name in 4 places; `SplashScreen("YapYap")` passes it
  as the status line, so it appears twice). Use a resource or one constant.
- `Dialogs.kt:161`: `"Cancel"`. A `common_cancel` resource exists; use it.
- `YapButton.kt:101`: `"SOON"`. Also move `SoonChip` out of `YapButton.kt`.
- `MessageText.kt:381`: `"messages not loaded"`; `MessageText.kt:346`: `"unknown"`; `MessageText.kt:124`: bullet `"• "`.
- `MentionMatcher.kt:66`: `"unknown"` (used by `toPreviewText`, which only tests call: delete it, see A-extra).
- `RoomList.kt:196`: `"sent a file: …"`; `RoomList.kt:198`: `"…"`; `RoomList.kt:199`: `"${n} members"`;
  `RoomList.kt:218`: `"!"`.
- `RoomsController.kt:94`: `"Empty room"` (the title is built in a controller, so use a `RoomListItem.title: String?`
  and let the view substitute the resource). `MainShell.kt:338`: `"Room"`.
- `UserPanel.kt:56`: `availability.label.name.lowercase()` (use `presenceText` from RightPanel; make it shared).
- `SettingsModal.kt:283`: `section.name` as the pane title in compact mode. `SettingsModal.kt:321`: `"Settings"`.
  `SettingsModal.kt:516-517,948-949,1100`: `role.name.lowercase()`, `status.name.lowercase()`,
  `deviceType.name.lowercase()`. `SettingsModal.kt:630,1130`: `"Couldn't remove."`, `"Couldn't update."`.
  `SettingsModal.kt:685`: raw `"cozy"/"compact"` shown to the user. `SettingsModal.kt:871-876`: key names, with the
  labels being resources.
- `SponsorDialog.kt:223`: `p.deviceType.name.lowercase()`. `CreateRoomDialog.kt:125`: `a.role.name.lowercase()`.
- `SetupController.kt:45,58,72`; `ChatController.kt:94,159,175,212,277` (`"Couldn't open this room: …"`,
  `"That message is too long (… bytes over)."`, `"Couldn't send."`, `"Couldn't open the file picker."`);
  `YapSession.kt:87,93,97,109,117` (`"Nothing to reset"`, `"Reset failed: …"`, `"Restart failed: …"`,
  `"Startup failed: …"`); `FilesController.kt:77,79,81`; `LocalFiles.jvm.kt:30,43` (`"Save a copy"`, `"Attach files"`);
  `main.kt:~108,119,315` (`"YapYap$devMarker"`, `" — LOCAL"`); `ResetScreens.kt:49,99` (`"⚠"`, `"✕"`);
  `ResetScreens.kt:42` and `SettingsModal.kt:372`: the typed confirmation token `"reset"` (same value in two places;
  pass it from one constant, and show it in the hint).
- `RefusalText.kt` (all of it, 40 strings, plus unused `STUB_TOAST`): the only place user copy lives, and it is
  hardcoded English while `ResetReasonText` uses resources. Make it use string resources (J: needs `getString` suspend
  or `@Composable`; callers are in controllers/coroutines, so it needs a design call). The `TooLarge` copy is duplicated
  in `ChatController.kt:159`.

Pattern for the controllers (J): controllers must not build English. Return typed failure values (`sealed interface`)
and let the screen map them, or take a `stringProvider`. `ChatUiState.sendError`/`openError` and
`PendingState.Failed.reason` are `String?` today; a sealed `ChatFailure` would do.

### Batch D: Coroutine and error-handling discipline (J)

Touches: `state/ChatController.kt`, `state/SetupController.kt`, `session/YapSession.kt`,
`prefs/UiPreferencesController.kt`, `screens/shell/MainShell.kt`, `screens/settings/SettingsModal.kt`,
`screens/setup/SponsorDialog.kt`, `files/FilesController.kt`, `jvmMain/main.kt`.

- CE-1: `runCatching`/`catch (Exception)` around suspend code, which swallows `CancellationException`:
    - `ChatController.kt:136,147,174,249,262,265,327`
    - `YapSession.kt:90,91,96,109,117,123,135-137`
    - `MainShell.kt:222,249,345,537,551,680`
    - `SettingsModal.kt:626,814,919,1061,1129`
    - `SponsorDialog.kt:120,147` (`catch (e: Exception)`)
    - `FilesController.kt:102` (`act`)
    - `MessageText.kt:239` (not suspend, but the failure is silently dropped)

  Introduce one helper, for example `suspend fun <T> guarded(block): Result<T>` that rethrows cancellation (the
  standards call this the `fileGuarded` shape), and use it everywhere. The pattern
  `runCatching{…}.getOrElse{ showToast(it.message ?: "…") ; return@launch }` is repeated 8 times and can be one
  `session.runOp(failureText) { … }`.
- CE-2: Swallowed failures:
    - `ChatController.kt:147` (`loadOlder` failure is ignored and `loadingOlder` is reset, so the user sees nothing).
    - `ChatController.kt:249,262,265,327` (acknowledge and typing failures dropped. Acceptable for typing, but say so in
      one comment).
    - `MainShell.kt:249` (`newcomerCancelOnboarding` failure swallowed, then a "cancelled" toast is shown anyway).
    - `MainShell.kt:345` (`room()` failure ignored).
    - `UiPreferencesController.kt:35,42` and `main.kt:97-103` (prefs write failures dropped, so a read-only disk
      silently loses all preferences, drafts and pins; `readPrefs` failure also falls back to defaults without a trace,
      `UiPreferences.kt:37`).
    - `YapSession.kt:90,123,135-137`.
    - `RoomsController.kt:188` (`roomPreview` failure becomes "no preview").
    - Each should surface (toast or state) or carry a one-line comment on why dropping is safe.
- CE-3: Non-atomic state updates: `_state.value = _state.value.copy(...)` in `ChatController` (about 15 sites),
  `UiPreferencesController.update` (line 282, `_prefs.value = transform(_prefs.value)`), `SetupController`. Concurrent
  collectors can lose updates (`displayItems`, `hasMoreOlder`, `outgoingSends`, `typingState` all write `_state`). Use
  `MutableStateFlow.update { }`.
- CE-4: `YapSession`: `orchestrator` (`@Volatile var`) duplicates `_orchestratorFlow.value`. Keep the flow and derive
  the getter. `start()` has two near-identical `launch { runCatching { start() }… }` branches.
- CE-5: `App.kt:95`: `remember(state) { runCatching { session.orchestrator?.runtime() }.getOrNull() }`. It ignores the
  `orch` parameter that was just passed in, swallows the failure, and falls back to a "loading" splash forever. Use
  `orch.runtime()` and let a failure surface.
- CE-6: `MainShell.kt:231`: `if (…) selectedId = null` mutates state during composition. Move to `LaunchedEffect`
  /derived state.
- CE-7: `ChatController.dispose()` launches a coroutine on the scope that may already be cancelled (`dispose` is called
  from `onDispose`); the `setTyping(false)` is best-effort only. Fine, but the comment at `start()` claims the opposite
  for the window close.
- CE-8: `RoomsController.start()` launches 3 jobs with no returned `Job`, and
  `scope.launch { rooms.collect { refreshPreviews() } }` (line 169) is redundant with the `combine` that already
  includes `runtime.rooms.rooms`. Also `buildItems` awaits `roomPreview` once per room, sequentially, on every emission:
  N suspend calls per change. Fetch previews in parallel, or move the per-room read into the preview flow.
- CE-9: `ChatController.attachFromPicker` and `FilesController.act` map an exception to `e.message ?: class name`, i.e.
  raw exception text shown to users. Use a fixed message resource and log nothing (standard: clear user-facing
  messages).

### Batch E: Duplication / missing shared components (J)

Touches: new `components/` files; `RoomMemberDialogs.kt`, `CreateRoomDialog.kt`, `SponsorDialog.kt`, `QuickSwitcher.kt`,
`Dialogs.kt`, `PendingInviteOverlay` in `MainShell.kt`, `ChatView.kt`, `RightPanel.kt`, `RoomList.kt`, `UserPanel.kt`,
`SettingsModal.kt`, `FilesPane.kt`, `SetupScreen.kt`, `App.kt`, `OutgoingSendRow.kt`, `main.kt`.

- E-1: Modal card + click-swallow block
  (`Column(fillMaxWidth().clip(Md).background(bgSurface).clickable(MutableInteractionSource, indication = null){}.padding(20.dp))`)
  repeated in `Dialogs.kt:129-141`, `RoomMemberDialogs.kt:75-84,249-258,365-374`, `CreateRoomDialog.kt:64-73`,
  `SponsorDialog.kt:163-172`, `QuickSwitcher.kt:50-58`. 14 files use `indication = null` clickable. Extract
  `YapDialogCard` (or let `ScrimOverlay` provide the card). `RecoveryKeyModal` and `PendingInviteOverlay` are the same
  card without the swallow.
- E-2: Clickable icon box (`Box(Modifier.clickable{…}.padding(4.dp), Center){ Icon(...) }`): `ChatView.kt:210-242` (×3),
  `RightPanel.kt:119-152` (×3), `RoomMemberDialogs.kt:91,267`, `CreateRoomDialog.kt:80`, `RoomList.kt:93`,
  `UserPanel.kt:65`, `SettingsModal.kt:271,289,327,545,956`, `AttachTray.kt:70`. These are also missing a `Role.Button`
  semantic. Extract `YapIconButton(icon, description, onClick, size, tint)`.
- E-3: Selectable account row (avatar + name + radio icon) triplicated: `AddMembersDialog` (113-173), `LeaveRoomDialog`
  (395-422), `CreateRoomDialog` (105-144). Extract `AccountPickRow`.
- E-4: `ZoomChip` (`SettingsModal.kt:1393`), `ThemeChip` (a pure pass-through to `ZoomChip`, line 731, delete),
  `FilterChip` (`FilesPane.kt:392`) are the same widget. Make one `YapChip` in `components/`. `FilesPane` currently
  imports `PaneTitle` from `screens.settings`, a reverse dependency from `gui/files` to `gui/screens`; move `PaneTitle`
  (and `SettingsRow`) with the chip to components.
- E-5: Theme selection (`SettingsModal.kt:654-680`) is three copies of `update { copy(appearance = …copy(theme = x)) }`;
  the zoom, filter and Files filter rows are the same pattern. Replace with `ChipChoice` (which already exists, line
  831) and a theme enum.
- E-6: `EditableTextRow`, `EditableNumberRow`, `EditablePeriodRow` (`SettingsModal.kt:1239-1381`) each repeat the same
  title/reset/save header and description. Extract `EditableRowFrame`. `BackendRow`'s four branches repeat the
  not-editable `SettingsRow` too. `adminOp` (MembersPane), `runRoomOp` (MainShell), and the ban/removeAccount toast
  branches are the same "run, toast outcome" function.
- E-7: `RightPanel` docked vs overlay: `MainShell.kt:384-398` and `419-433` build the same `RightPanel(...)` with
  identical lambdas. Define it once. `MemberList` repeats `MemberRow` for online and offline sections
  (`RightPanel.kt:222-246`).
- E-8: `PendingRow` (`ChatView.kt:644-679`) and `OutgoingSendRow` share layout (56 dp spacer, `bgApp.copy(0.4)` box,
  `stripToPlain(...).take(500)`). One composable.
- E-9: `App.kt`: `SplashScreen` and `BootSplash` and `StoppedScreen` repeat the same centred logo layout. `BootSplash`
  should compose `SplashScreen`. `ResetScreen` and `FailureScreen` share the `CenterColumn` + glyph + title shape, and
  the "reset" button lambda comment is repeated verbatim (`ResetScreens.kt:77-80`, `133-136`,
  `SettingsModal.kt:367-369`).
- E-10: `isGroup` (`details.members.size > 2 || details.name.isNotBlank()`) copied in `RightPanel.kt:82` and
  `RoomList.kt:149`. Put it on a `RoomDetails` extension (GUI side). The "other member of a DM" selection is also
  duplicated.
- E-11: Mention/link grammar is written three times: `MentionMatcher` (hex64, everyone, room), `MessageText.parseInline`
  (lines 270-285), `EmbedExtractor.LINK`. `MessageText` should use `MentionMatcher.find` and `EmbedExtractor`'s link
  regex.
- E-12: `main.kt`: two `beginShutdown` overloads (lines 202, 212) that differ by `window.isVisible = false`. The
  `WindowMover`/`WindowResizer` call `runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()` 4 times;
  `ResizeOverlay` repeats the same edge box 3 times (loop over `Edge`); `TitleButton` repeats the `CaptionGlyph(...)`
  call in both branches. `20_000` shutdown timeout is a magic number.
- E-13: Prefs file read/write lambdas are copy-pasted in `main.kt:97-103` and `MainActivity.kt:23-31` (iOS passes
  `{ null }` and `{ }`, so iOS never persists preferences). One `filePrefsStore(dir)` helper per platform, and an honest
  iOS decision.
- E-14: `encodeBase64Stable` (`SetupScreen.kt:296`) is a one-line pass-through to `Base64Encoder.encode`. Delete it. The
  hand-rolled `Base64Encoder` (`setup/InviteCode.kt`, and the file is named `InviteCode.kt` but holds `Base64Encoder`)
  re-implements `kotlin.io.encoding.Base64` (stable in the Kotlin version used). Replace and drop the JDK cross-check
  test. Likewise `Sha256.kt` (75 lines, boxed `MutableList<Byte>`) re-implements SHA-256; `okio` is already on the
  classpath through Coil (`ByteString.sha256()`).

### Batch F: Structure, size and misplaced code (J)

Touches: `SettingsModal.kt` (1429 lines), `MainShell.kt` (893), `ChatView.kt` (694), `MessageText.kt` (387),
`RoomMemberDialogs.kt`, `SponsorDialog.kt`, `SetupScreen.kt`, `YapSwitch.kt`, `YapButton.kt`, `Dialogs.kt`,
`YapTextField.kt`, `UiPreferences.kt`, `YapSession.kt`.

- F-1: `MainShell.kt` `ShellContent` is about 535 lines (167-703) with 11 `var … by remember` booleans and nested
  composable-scope functions. The add-members flow (`MainShell.kt:529-591`) is business logic (add, then grant, count
  outcomes, pick the toast) inside a composable lambda. Move it to a `RoomMembersController`, and move the create-room
  and leave-room calls there too. Split into `ShellOverlays`, `ChatPane`, and the rail. The `detailsState`
  `MutableStateFlow` built inside `remember` (lines 339-349) should be `produceState`/a controller flow.
- F-2: `SettingsModal.kt`: split into one file per pane (`AccountPane`, `DevicesPane`, `AppearancePane`, `ChatPane`,
  `NotificationsPane`, `KeybindsPane`, `MembersPane`, `AdvancedPane` + `BackendRows`). `MembersPane` (lines 894-1092)
  holds admin logic and 4 dialogs state. `SettingsNav` (381-427) is 9 hand-written `NavItem` calls: drive it from
  `Section.entries` with a label resource per entry (also fixes `section.name` at 283). `SettingsModal` duplicates
  `SettingsPane(...)` in the compact and wide branches; and re-implements the scrim overlay (`BoxWithConstraints` +
  Escape handler) instead of using `ScrimOverlay`. The `MEGABYTE` constant (line 828) belongs in `files/ByteSizes.kt`
  next to `MB`. Leftover change-history comment at `SettingsModal.kt:1414-1415`.
- F-3: `ChatView.kt`: `groupItems`, `ChatRow`, `rowKey`, `dayOffset`, `formatTime`, `monthRes` are pure helpers inside a
  composable file (tested by `ChatRowsTest`). Move to `ChatRows.kt`/`TimeFormat.kt`. `ChatRow` is a sealed interface
  with a single variant (`Group`) and `rowKey` casts `row as ChatRow.Group`: collapse to `ChatGroup`. `ChatView` takes
  21 parameters and constructs its own `ChatController`; take the controller (or a small state holder) as a parameter.
  `formatTime(..., am = "AM", pm = "PM")` has hardcoded English defaults. The composer (`BasicTextField` and its key
  handling) and the header should be separate composables.
- F-4: `MessageText.kt`: the Discord-markdown block splitter (`splitBlocks`, `Block`, `parseInline`, `buildInline`) is
  parsing, not UI; move to `gui/markdown/`. `Regex(...)` objects are compiled inside `splitBlocks` (twice per list line,
  lines 198 and 200) and inside `parseInline` on every call; `DiscordMarkdownTransformer.stripToPlain` compiles 13
  regexes per call and is called from `RoomRow` and `PendingRow`/`OutgoingSendRow` on every recomposition. Make them
  `private val`s and `remember` the results. `splitBlocks(transformed)` at line 79 is not remembered. The magic group
  indices (`g[1]…g[17]`) are fragile; use named groups. Block-kind and annotation tags (`"url"`, `"room"`, `"spoiler"`)
  are string-typed: use constants or an enum. `Block.Header(level 3/4)` collapse into the same style.
- F-5: Misplaced files: `SoonChip` in `YapButton.kt`; `SettingsRow` in `YapSwitch.kt`; `InlineError` in
  `YapTextField.kt`; `ToastHost`, `ConfirmDialog`, `ScrimOverlay`, `CenterColumn` all in `Dialogs.kt`;
  `NewcomerStatusBanner` (newcomer side) in `SponsorDialog.kt` (sponsor side); `ToastKind`/`ToastMessage` (vocabulary)
  in `YapSession.kt` (standards: data-only types go in `[Concern]Types.kt`); `copyToClipboard` `expect` in
  `SetupScreen.kt` and `openUrl` `expect` in `shell/OpenUrl.kt` (both are platform services, belong in `gui/platform/`);
  `platformNotificationSink` actuals hidden in `DataDir.*.kt`; `ResetScreens.kt` holds `FailureScreen`.
- F-6: Stringly-typed vocabularies (standards: no strings as vocabulary): `AppearancePrefs.theme` (
  "dark"/"light"/"system"; `resolveDarkTheme(themePref: String)` has an `else -> true` on an unknown string), `accent`,
  `density`, `messageDisplay` ("cozy"/"compact" toggled by string compare at `SettingsModal.kt:691`). Make them enums
  with `@Serializable`. `UiPreferences.decodeOrDefault` plus the top-level `decodeUiPreferences` is a pass-through pair;
  keep one.
- F-7: `SponsorDialog`: the inspect/submit state machine (`working`, `error`, `shapeError`, `preview`, `grantAdmin`) is
  5 interacting `var`s in a composable that also takes `YapSession` and `OrchestratorRuntime`. Make a
  `SponsorController` with a sealed `SponsorUiState`. `error` and `shapeError` are two flags for one concept.
  `PreviewCard(..., extra: @Composable () -> Unit)` is called with `{ }` (line 225); give `extra` a default.
  `is InspectInviteResult.Refused, null -> {}` is an empty branch.
- F-8: `SetupScreen.kt:30-81`: 4 near-identical `ChoiceRow(...)` calls: drive them from `Choice.entries` with
  title/description resources. `InviteResult` (lines 230-292) and the `SetupUiState.Invite` branch are effectively
  unreachable: the orchestrator is Running when the result arrives, so `SetupScreen` is already gone (the comment at
  `SetupController.kt:76` says so), and `session.stageSetupResult` renders the overlays instead. The `ack` toggle button
  (lines 264, 284-288) and the identical one in `RecoveryKeyModal` change local state only, and in `SetupScreen` nothing
  reads it. Remove the dead UI and the `Invite` state, and drop `session` from `SetupScreen`. Uses `else -> Unit` on a
  sealed type (line 112). The default port `"80"`/`?: 80` (lines 172,177), the name length `2..32` (144) and `20` (220)
  are unexplained constants.
- F-9: `NoRoomSelected`/`StubPage` call-site data: `StubPage` is used once (Friends) and is a "Soon" placeholder. Keep
  only if the Friends destination stays.
- F-10: `main.kt:~140`: the `remember(window) { … ; true }` pattern runs side effects (set AWT background, window icon)
  inside `remember`. Use `SideEffect`/`LaunchedEffect`. The `window.iconImage` `runCatching` swallows the failure.

### Batch G: `when` exhaustiveness and small correctness (M, quick)

- G-1: `else` on closed types:
    - `SetupScreen.kt:112` `else -> Unit` (sealed `SetupUiState`).
    - `TransportBanner.kt:83` `else -> null` (sealed `LocalTransportStatus`). List the two data-carrying variants and
      the rest explicitly.
    - `YapButton.kt:70-73` `else -> colors.textStrong` on enum `YapButtonVariant`; also `YapButtonVariant.Danger` has
      `hovered -> colors.danger` and `else -> colors.danger` (identical).
    - `Avatar.kt:63-66` `when(online){ null -> …; else -> null }` on `Boolean?`.
    - `CaptionIcons.kt:99,107` `else` on `CaptionPlatform`.
- G-2: `QuickSwitcher.kt:74-76`: the `Key.Escape` branch is redundant, since `ScrimOverlay` already dismisses on Escape.
  `index` is not re-clamped when `filtered` shrinks while the list is open (the `index` state survives an `items`
  change). Magic `5`/`10` (lines 43-44).
- G-3: `SettingsModal.kt:496`: `val a = local!!` after a null check: use a local `val`. `SettingsModal.kt:1306`:
  `parsed!!`. `RightPanel.kt:161` `focusAccountId!!`.
- G-4: `RoomList.kt:166-178`: the avatar branching has three paths where two produce `GroupAvatar`. Merge.
- G-5: `SettingsModal.kt:253,1253` etc. `onEnterConfirm` on containers means a stray Enter inside a text field saves the
  row; acceptable, but `ChatView` uses its own `onPreviewKeyEvent` for the same key logic. Reuse `isConfirmKeyPress` (it
  already does) and document the Shift rule once.
- G-6: Stale/odd comments describing history rather than code (standard: no change-history comments):
  `MainShell.kt:271-272,279-281,441-442,823-824,844-845`, `UserPanel.kt:33`, `RoomList.kt:64-65`,
  `SettingsModal.kt:1414-1415`, `Dialogs.kt:120`, `ChatView.kt:463-466` ("crashed the list" history),
  `YapSession.kt:63-65`. About 60 comments cite spec tags (`W4`, `M3`, `§6.5`, "plan §1"): keep only where they point at
  a doc that exists (`docs/modules/gui/` does), and drop the "M3/M4" milestone ones.
- G-7: TODO format: `MessageText.kt:229` `TODO(M3)` for `ClickableText` deprecation (do the migration to
  `LinkAnnotation`, J); `AttachmentView.kt:111`, `FilesPane.kt:242` are `//TODO [File GUI]` and tied to the roadmap,
  fine.

### Batch H: Theme and raw colours (M/J)

- Raw `Color(0x…)` outside `YapTheme.kt`: `MessageText.kt:86,293,309,333,340,347,352,358` (code background, link blue,
  mention colours, spoiler), `ChatView.kt:445,572` (`Color.Black.copy(0.72f)`, `0x14F8A300` mention tint),
  `YapButton.kt:78` (`0x14FFFFFF`), `Avatar.kt:85-92` (palette), `MainShell.kt:741` (`Color.White` QR slot),
  `Lightbox.kt:48`. These ignore the light theme (`code` and link colours are fixed dark-theme values). Add tokens to
  `YapColors` (J).
- `bgApp.copy(alpha = 0f)` is used as "transparent" in 10 places (`MainShell.kt:853`, `SettingsModal.kt:472`,
  `RoomMemberDialogs`, `QuickSwitcher.kt:101`, etc.). Use `Color.Transparent`.
- Repeated magic alphas (`0.4f`, `0.5f`, `0.85f`) and layout numbers (`1150.dp`, `300.dp`, `264.dp`, `240.dp`, `480.dp`,
  `56.dp` gutter, `49.dp` header, `22.dp` typing slot, `500`, `80`) should come from named constants; `YapDimens`
  already existed for this purpose and is unused (see A4: use it or delete it, one or the other).

### Batch I: Tests (J)

- I-1: Test names do not follow `method_state_expectation` (`test-style.md`): `findsHexMention`,
  `deterministicAcrossCalls`, `underlineMarkedWithSentinels`, `roundTrip`, `knownVector`, `example`, and the others in
  `MentionMatcherTest`, `DeviceNamesTest`, `DiscordMarkdownTransformerTest`, `InviteCodeTest`,
  `InviteCodeJdkCrossCheckTest`, `DesktopArgsTest`, `StorageSummaryTest`. `GuiApiBoundaryTest` uses backticks (the
  standard exempts the governance tests).
- I-2: Doubles: `EmbedPreviewsTest.kt:25` defines a private `FakeClock` (core has `FakeClock` in
  `org.yapyap.testfixtures`, which is not visible to this module; either expose it or keep local but share between GUI
  tests). `FakeMessagingService`/`FakeFileTransferService` are colocated in packages, fine.
- I-3: Coverage gaps, in order of value: `RoomsController` (sorting, unread/mention, preview failure), `SetupController`
  (error mapping), `UiPreferencesController` (debounce, flush), `YapSession.resetAndReboot`, `RefusalText` (exhaustive
  mapping), `ChatController.send` paths (too long, refused, failure; the B1 bug), `parseInline`/`splitBlocks`,
  `groupStampText`. The existing tests for `files/*`, `embeds/*` and `ChatControllerFilesTest` set a good bar.
- I-4: `ComposeAppCommonTest` (see A1) is a placeholder; delete.

---

## Warnings (location summary; fix via the batches above)

| #   | Location                                                                                            | Issue                                                                                                                                                                                                                             | Batch    |
|-----|-----------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------|
| W1  | `ChatView.kt:399-402`                                                                               | Composer cleared on rejected send (data loss)                                                                                                                                                                                     | B1       |
| W2  | `ChatView.kt:154`                                                                                   | Controller captures stale `names`/`localId`/`onError`                                                                                                                                                                             | B2       |
| W3  | `ChatController.kt` ×15                                                                             | Non-atomic `_state.value = _state.value.copy`                                                                                                                                                                                     | D        |
| W4  | `UiPreferencesController.kt:282`                                                                    | Non-atomic update, shared across threads                                                                                                                                                                                          | D        |
| W5  | `YapSession.kt:36-42`                                                                               | `orchestrator` field duplicates its flow                                                                                                                                                                                          | D        |
| W6  | `App.kt:95`                                                                                         | `runCatching…getOrNull()`, ignores the `orch` parameter                                                                                                                                                                           | D        |
| W7  | `MainShell.kt:167-703`                                                                              | 535-line composable, business logic in lambdas                                                                                                                                                                                    | F-1      |
| W8  | `SettingsModal.kt`                                                                                  | 1429-line file with 9 panes                                                                                                                                                                                                       | F-2      |
| W9  | `ChatView.kt:127`                                                                                   | 21 parameters, builds its own controller                                                                                                                                                                                          | F-3      |
| W10 | `MessageText.kt:198-200,270`                                                                        | Regex compiled per call, in composition                                                                                                                                                                                           | F-4      |
| W11 | `DiscordMarkdownTransformer.kt:83-95`                                                               | 13 `Regex()` per `stripToPlain` call, called per row per recomposition                                                                                                                                                            | F-4      |
| W12 | `RoomsController.kt:186-190`                                                                        | Sequential `roomPreview` per room per emission                                                                                                                                                                                    | D CE-8   |
| W13 | `RoomMemberDialogs.kt`, `CreateRoomDialog.kt`, `SponsorDialog.kt`, `Dialogs.kt`, `QuickSwitcher.kt` | Dialog card + click-swallow repeated                                                                                                                                                                                              | E-1      |
| W14 | `SetupScreen.kt:230-292`                                                                            | Unreachable `InviteResult` UI                                                                                                                                                                                                     | F-8      |
| W15 | `UiPreferences.kt`                                                                                  | 12 unread fields; stringly-typed enums                                                                                                                                                                                            | A13, F-6 |
| W16 | `Capabilities.kt`                                                                                   | 25 of 26 flags never read                                                                                                                                                                                                         | A8       |
| W17 | `SettingsModal.kt:868-892`                                                                          | Keybinds pane lists Ctrl+K, Ctrl+N, Alt+↑/↓, Ctrl+, and Shift+Esc; no handler for any of them exists in the code (only Esc and Enter). Either wire them or drop the claim (`settings_keybinds_note` may already say so; check). J | G        |
| W18 | `main.kt:~108`                                                                                      | `--loopback` marker "LOCAL" only in the window title and custom title bar, not in the content, and without "no anonymity" as `gui-api.md` requires; with `--native-titlebar` it is only the OS title. J                           | C        |
| W19 | `androidMain/.../DataDir.android.kt:6`                                                              | Falls back to `/tmp/yapyap` when `appContext` is null; `isWritableDirectory` returns `true` unconditionally on Android and iOS                                                                                                    | D        |
| W20 | `LocalFiles.jvm.kt:29,42`                                                                           | AWT `FileDialog` is shown on `Dispatchers.Main` from a coroutine; blocks the UI thread by design, and the dialog titles are hardcoded English                                                                                     | C        |

## Informational

- I1 `ChatController.kt:256,319`: `onComposerTyped()` and `mentionsMe()` are one-line pass-throughs
  (`setTypingActive()`, `MentionMatcher.mentionsMe`). Make `setTypingActive` public as `onComposerTyped` and have
  `ChatView` call `MentionMatcher` directly.
- I2 `Platform` style: `ReadStateStore` wraps `session.prefsController` with `private val prefs get()`: see A5.
- I3 `ToastHost`: the single toast slot overwrites an earlier toast; `App.kt:111-115` runs the auto-dismiss timer in a
  composable. Move it into `YapSession.showToast`.
- I4 `YapSession.resetAndReboot`: `runCatching { orch.stop() }` result is discarded; a failed stop then makes
  `resetApp()` fail with a confusing message.
- I5 `RoomList.kt:119`, `QuickSwitcher.kt:93`: key `it.details.roomId.value.toString()` while `roomKey(id)` exists.
- I6 `FilesPane.kt:124-125`: `names` and `roomNames` rebuilt on every recomposition; `remember` them. `FilesPane` also
  repeats the state→text mapping that `AttachmentPresentation`/`CardStatusLine` has (`stateText` vs `CardStatusLine`).
- I7 `ChatView.kt:190`/`AttachmentView.kt:83`/`FilesPane.kt:123`: three `rememberFileActions` instances; `FilesPane` is
  in `gui/files` but is Settings UI.
- I8 `UiPreferences.kt:20`: `[org.yapyap.protocol.RoomId.value]` KDoc is the only inline FQN in comments; fine.
- I9 `SettingsModal.kt:236`: `onPreviewKeyEvent { if (ev.key == Key.Escape) …}` fires on key-up too; `ScrimOverlay` has
  the same pattern (`Dialogs.kt:61-66`). A key-down guard would stop double handling (it closes twice when two overlays
  are stacked).
- I10 `MessageText.kt:292`: `codeSpans.getOrNull(...) ?: ""` hides an impossible state.
- I11 `Dialogs.kt:170`: `enabled = requireTypedText == null || typedText == requireTypedText` repeats `canConfirm`.
- I12 `GapDivider` is public in `MessageText.kt` but used in one other file; keep internal to the area.
- I13 `YapTextField`/`ChatView` composer both duplicate the placeholder-overlay decoration box.
- I14 `OutgoingSendRow.kt:86-89`: `OutgoingSendState.Sent` shows `sending_preparing` text. Intentional ("until its
  message lands") but a distinct string would be clearer.
- I15 `main.kt:76,82`: `println`/`System.err.println` for CLI help/errors in the desktop entry point. Acceptable outside
  common code; the logging standard only bans it in common code.
- I16 `YapLogo.kt`: fine. `EmbedHttp.kt:42-45`: `5_000`/`10_000` timeouts and `MAX_IMAGE_BYTES = 10L*1024*1024` are
  named or documented; `1024*1024` appears in 5 places (`UiPreferences.kt:97,122`, `EmbedHttp.kt:15`,
  `SettingsModal.kt:828`, `ByteSizes.kt:4`).
- I17 `AppearancePane` "Message display" is a bare clickable text that cycles a string value
  (`SettingsModal.kt:683-697`): no affordance, no control; a `ChipChoice` would fit.
- I18 Android/iOS actuals are stubs by design (`LocalFiles.android.kt`, `.ios.kt` are identical files; share one
  `mobileMain`/`nonJvmMain` source set if available).
- I19 `RoomsController.buildItems` is `private suspend` but is called inside a non-suspend `combine` lambda: it works
  only because `combine`'s transform is suspend; note that cancellation of a slow `roomPreview` call stalls all list
  updates.
- I20 Test file location: `ChatRowsTest` is in `screens/shell` while testing helpers in `ChatView.kt`; follows the code,
  fine until F-3 moves the helpers.
- I21 Clean areas worth keeping as the model: `files/FilesController`, `StoredFilesController`, `FileActions`,
  `AttachmentPresentation` (sealed vocabularies, rethrow-cancellation catch shape, no else on sealed types, KDoc on
  contracts), `embeds/EmbedPreviews`/`EmbedHttp` and their tests.

## Metrics

- Largest files: `SettingsModal.kt` 1429, `MainShell.kt` 893, `ChatView.kt` 694, `main.kt` 422, `RoomMemberDialogs.kt`
  446, `FilesPane.kt` 402, `RightPanel.kt` 398, `MessageText.kt` 387.
- Max function length: `ShellContent` about 535 lines; `ChatView` about 315; `AddMembersDialog` about 190;
  `SettingsModal` about 170; `MembersPane` about 200; `parseInline` about 120.
- Max nesting depth: about 9 levels of composables in `ChatView` and `MainShell` (lambdas inside `Column`/`Row`/`Box`/
  `when`).
- Longest parameter list: `ChatView` (21), `YapSession` constructor (6), `RightPanel` (9), `MemberActionDialog` (10).
- Dead files/objects: 8 whole files or objects (`Platform` ×5, `WindowSizeClass`, `YapMotion`, `Capabilities`), 2 unused
  theme objects, 12 unread preference fields, 6 `@Suppress("unused")`.
- Inline FQNs: about 55. Star imports: about 15 across 9 files.
- Hardcoded display strings: about 45 (plus 40 in `RefusalText`).
- Potential vulnerabilities: 0. N+1 risks: 1 (`RoomsController`).

## Prioritized Recommendations

1. Fix B1 (composer clearing loses text), B2 (stale captures in `ChatController`), B4 (double create). All are
   user-visible.
2. Batch D (CE-1): one cancellation-safe helper for `runCatching` around suspend calls, used across controllers,
   `MainShell`, `SettingsModal`, `SponsorDialog`.
3. Batches A and B (mechanical, independent of each other, parallelisable): delete dead code, fix imports and FQNs.
   These remove about 400 lines before touching the big files.
4. Batch C literals (mechanical) and then `RefusalText`/controller messages (judgment).
5. Batch E-1/E-2/E-4 shared components (`YapDialogCard`, `YapIconButton`, `YapChip`), then use them while splitting
   files in F-1 and F-2.
6. F-1 and F-2: split `MainShell` and `SettingsModal`, move the add-member and admin logic out of composables.
7. Batch G, H and I at the end of each file's pass.

Suggested batching for parallel agents (no two share a file):

- 1: A (except A5, A6, A8, A13, A14) + B on `components/*`, `theme/*`, `navigation/*`, `Platform*`, `identity/*`,
  `mentions/*` (M).
- 2: `session/*`, `state/*`, `prefs/*`, `copy/RefusalText.kt` + CE-1..CE-5, A5, A6, A13, A14, C for controllers (J).
- 3: `MainShell.kt`, `App.kt`, `RoomList.kt`, `UserPanel.kt`, `QuickSwitcher.kt`, `TransportBanner.kt`: A9, A10, A11, B,
  C, E-7, E-9, E-10, F-1 (J for F-1, M for the rest).
- 4: `ChatView.kt`, `MessageText.kt`, `RightPanel.kt`, `markdown/*`, `files/OutgoingSendRow.kt`: B1, B2, B, C, E-8,
  E-11, F-3, F-4 (J).
- 5: `SettingsModal.kt`, `FilesPane.kt`: B, C, E-4, E-5, E-6, F-2 (J).
- 6: `RoomMemberDialogs.kt`, `CreateRoomDialog.kt`, `SponsorDialog.kt`, `SetupScreen.kt`, `RecoveryKeyModal.kt`,
  `ResetScreens.kt`, `Dialogs.kt`: B, C, E-1, E-3, B4, F-7, F-8, G-1 (J).
- 7: `jvmMain/*`, `androidMain/*`, `iosMain/*`: B, C, E-12, E-13, B5, F-10 (J for B5/E-13, M for the rest).
- 8: tests (I) after the code batches settle.
