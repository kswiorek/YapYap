# Mobile — follow-ups after the spaces merge

Status: written 2026-12-16, after master (spaces) was merged into `mobile` (84b98651); updated 2026-12-18 with §2
cleanup and §3 spaces phone gaps implemented, and the decisions carried out. §1's emulator walkthrough remains to be
done on a device; §4 (push) still needs its design. `plan.md` and `android-finish.md` stay the plans of record for
their phases; this file holds what came after them.

Order of work (owner, 2026-12-16): **1** test the merge in an emulator, **2** the review cleanup, **3** the phone
gaps of spaces. Push (§4) needs its design first.

## 1. Test the merge in an emulator

The merge compiles for the desktop and Android and `./gradlew check` passes, but nothing of it ran on Android.
Check on a phone-sized emulator (Compact), a tablet-sized one (Medium or wider, touch) and the desktop:

- Spaces in the drawer: open one, its rooms list, back to Home; the inbox badge on the drawer's Inbox.
- Form dialogs full screen on Compact (`YapDialogFrame` on `YapModal`): create room, add members (the picker fills
  the screen), sponsor, the profile editor, the invite overlay, create space, the space room dialogs. Back closes them.
- `NavPanel` on Compact (settings, manage space): full screen, pages pushed, back pops a page before closing.
- The reaction picker as a sheet on Compact; the read-only notice in an archived room or one without the write bit.
- Share into YapYap lists only rooms the account can write in.
- A profile picture and a space icon picked with the new Android image picker (`pickImage`, `DocumentRequests`).
- Notifications still come once each, from the session (it runs its own `RoomsController` for room titles), with the
  app in the background and after the window closed; and a space room's notification names the space.
- A call from a space's voice room and from a plain room (the call strip, the audio output control).

## 2. Review cleanup

[`pragmatic-review.md`](pragmatic-review.md) (2026-12-16, before the merge) found no critical or high issues; all of
it is to be done, the low items included. Its line numbers are from before the merge.

| Id | What                                                                                                   | State / note                                                                     |
|----|--------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| M1 | One Android `FileSource` open/size helper in `composeApp` (`LocalFiles.android`, `ReadHeader.android`)   | done 2026-12-18: `FileSources.android.kt` (`openDescriptor`, `openInput`, `descriptorSize`, `fileUri`) |
| M2 | `ChatHeader` actions defined once, drawn by the full and the Compact header                            | done 2026-12-18: `ChatHeaderAction(s)` in `ChatHeader.kt`                        |
| M3 | One owner for Android call audio                                                                       | done 2026-12-18: mode/focus/proximity in `AndroidMediaNative`; `AndroidCallSink` keeps ringing + Telecom/active state |
| L1 | A JVM `readHeader` helper for `ImageSize.jvm` / `VideoShape.jvm`                                       | done 2026-12-18: `ReadHeader.jvm.kt`                                             |
| L2 | One Android notifications helper (channels, launch intents, ids) for messages, calls and `NodeService` | done 2026-12-18: `AndroidNotifications.kt`                                       |
| L3 | The notification permission through `PermissionRequests` instead of `MainActivity`'s own launcher      | done 2026-12-18: `PermissionRequests.request`; MainActivity chains the battery exemption |
| L4 | One action-menu helper (popup on a pointer, sheet on touch) and one touch long-press modifier          | done 2026-12-18: `YapActionMenuArea` + `components/SecondaryClick.kt`             |
| L5 | Composer sizes from `touchInput()` against the responsive standard                                     | done 2026-12-18: `Modifier.yapTouchTarget()` in `Yap*` controls; responsive standard updated |
| L6 | `ConfigFileWatcher.None` instead of two anonymous no-op watchers                                       | done 2026-12-18: `ConfigFileWatcher.NoOp`                                         |
| L7 | Desktop calls collect `Media.devices` for the phone-only output control                                | done 2026-12-18: `Capabilities.callOutputRoutes`; nullable `outputControl`       |
| L8 | `VoicePane`'s early `return` before the video section becomes a wrapped section                        | done 2026-12-18: wrapped section                                                   |

Also noted in the review: `SettingsModal`'s "touch-sized rows" comment means Compact rows.

## 3. Spaces on a phone

Status after 2026-12-18:

- **`SpacePane` touch path:** done. A room/category long-press opens the action sheet with the same items as the
  right-click popup; an admin's room sheet has Move up / Move down (computed from the visible rows), pointer drag
  remains on wider/pointer only, an always-visible ellipsis on touch opens the same menu, and the space header's
  Leave and category Rename open sheets. `FolderMenuHost` has the long-press sheet on touch rails.
- **Space order and folders:** the Compact drawer renders rail spaces and folders (expand/collapse); long-press sheets
  move spaces/folders up and down among siblings. Creating folders, moving spaces between folders and folder styling
  stay on the desktop/rail; folder styling is pointer-only because touch rail long press is the reorder drag.
- **Category rename:** in the long-press sheet and the hover button is shown on touch.
- **Inbox count:** shown on the Compact bottom navigation Inbox tab (`YapCountBadge`, capped at 99+).
- **Profile card:** opens as `YapBottomSheet` on Compact (`ProfileModalFrame`), card elsewhere.
- **`ReadOnlyNotice`:** unchanged; seen at the bottom of a Compact read-only room in the 2026-12-18 emulator smoke check, full edge-spacing walkthrough remains in §1.
- **Medium width with touch:** `Modifier.yapTouchTarget()` gives 48 dp targets to the `Yap*` controls and the
  screen-level search pill, space header profile row and folder colour swatches; the rail uses long-press drag on
  touch; checked on the tablet AVD (pending §1 walkthrough).

## 4. Notifications need push

Today a phone gets messages only while the node runs: always on (a foreground service keeping Tor and WebRTC up) or
periodic (WorkManager syncs). Neither is good enough. Android kills long-running processes and restricts background
work, so always-on is not reliable, and keeping Tor circuits and WebRTC links open drains the battery; periodic sync
delays a message by up to its period.

**TODO (design first):** wake the phone with a push, then sync, and drop the always-on connections. The earlier
sketch is `docs/push notification diagram.mmd` (a relay sends a data push, the app wakes, starts Tor, pulls and
decrypts, with a generic notification when the OS's time runs out first); `plan.md` §Future and `android-finish.md`
§Not in this plan left it out. Open questions for the design:

- Which push channel. FCM needs a Google project and server credentials held by whoever sends, and is not accepted by
  F-Droid as a dependency; UnifiedPush lets the user pick a distributor (ntfy, self-hosted or not) and fits F-Droid;
  APNs is the only choice on iOS. Every one of them is a server outside the network, against the "no dependent
  servers" premise (`.maister/docs/standards/global/design-constraints.md`): the design has to say what still works
  when it is down (the periodic sync as the fallback).
- Who sends: the device that holds the message for the phone (a relay or the sender's device), what the push may
  carry (nothing readable: a wake-up only, or a sealed payload), and how a device learns the phone's push endpoint
  (a device-scoped record, private to the account's contacts).
- What the background mode becomes: push plus a slow periodic sync, with always-on kept only as an opt-in.
- The time the OS gives a woken app against the time Tor needs to bootstrap (the diagram's race), and the battery
  measurement still owed by `plan.md` Phase 4 / `android-finish.md` Phase J.

## 5. Decisions (taken 2026-12-16)

### M3 — one owner for call audio

On the desktop every audio concern sits in the core's `MediaNative` (`JvmMediaNative`): devices, capture and
playout, routing (`setRecordingDevice` / `setPlayoutDevice`); the common `DefaultMedia` and `CallMedia` drive it, and
the desktop has no call-wide audio state (no audio mode, focus or proximity), and its `CallSink` is the no-op one. On Android
the same `MediaNative` routes the output (`AndroidMediaNative.PlayoutRoute`), but the call audio mode, audio focus
and the proximity lock live in the GUI's `AndroidCallSink`, driven by `CallNotifier`: two owners of `AudioManager`
fed by two flows.

Decision (owner, 2026-12-16): follow the desktop's shape. Mode, focus and proximity move into `AndroidMediaNative`,
entered
when audio starts and left when it stops, next to the routing that already reacts to playout; `AndroidCallSink` keeps
only what is outside audio: ringing and the node service's microphone type. The common code does not change.
The mode must be set before the microphone opens (the phone's echo canceller depends on it), so the hook is the
first microphone or playout start, not playout alone; check on a real phone. `setPlayoutDevice`'s `active` stays in
the contract (the desktop needs it to restart playout); on Android it is documented as unused because routing follows
the playout callbacks. **Implemented 2026-12-18** (M3); Telecom (Phase G) keeps its audio calls outside this owner.

### L5 — sizes: by input or by width

The responsive standard says sizes follow `LocalWidthClass` and behaviour follows `touchInput()`; `ChatComposer`
sizes its buttons by `touchInput()`. The difference shows on two devices: a tablet (touch, Medium or wider) and a
narrow desktop window (mouse, Compact). By width, the tablet gets the desktop's 24–30 dp buttons under a finger and
the narrow window gets 48 dp buttons for a mouse. By input, each gets what its pointer needs.

The standard also says "on wider classes Compose's minimum touch target pads a small clickable on touch". That is not
true here: only Material components pad themselves, and `YapIconButton` (18 dp icon, 6 dp padding: a 30 dp target)
is a plain `clickable`. So on a touch tablet most icon buttons are below 48 dp today.

Decision (owner, 2026-12-16): split the rule. **The size of a tap target follows the input**: on touch every clickable
is
at least 48 dp, given in one place (`YapIconButton` and the other `Yap*` controls pad their hit area on touch, through
a `Yap` modifier rather than per screen). **The layout follows the width class**: how many panes, sheet or popup, row
heights and spacing of lists, header layout. `ChatComposer` is then right as it is, and the standard's text and
evidence change (through `/maister:standards-update`, with the change that pads the
targets); the desktop does not change.

## 6. Done with the merge

- `SignalHeader` ends in an optional `WireExtensions` block (left out when empty, read past when present), so a later
  field is no longer a wire break (`docs/envelope-redesign.md` §4). A new signal kind still is: an unknown kind fails
  the decode.
- AGP back from 9.5.3 to 9.1.0, with `android.suppressUnsupportedCompileSdk=37.0`, because IntelliJ IDEA 2026.2's
  bundled Android plugin syncs only up to AGP 9.1. Move back up when it knows a newer one (IDEA 2026.3 also has a
  `gradle.ide.support.future.agp.versions` flag).
