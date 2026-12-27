# Pragmatic review: `ed04a11a..HEAD` on `next-version` (call sounds, call screen, picture-in-picture)

Main focus: `4cd6df19` (issue 59). Also `6aa9bbbe`, `d102c6db`, `6dc9903a`, `6aa02a6b`, `d6d57411`. Questions: duplication,
needless special cases, and whether the work fits the existing design. Read-only: no build, test or device run, so the
timing findings (H1, H2) come from reading the code and were not reproduced.

Paths: `core/…` is under `core/src/<set>/kotlin/org/yapyap/`, `gui/…` under `composeApp/src/<set>/kotlin/org/yapyap/gui/`.

## 1. Executive summary

**Status: appropriate, with two bugs to fix before the beta.** The sounds use what was there: the ordinary
`PACKET_ACK`, one `playTone` in `MediaNative` for every platform, one common `CallNotifier`. No new wire type, table or
setting. Both bugs are at the moment a call is answered, which the tests do not cover.

| Severity | Count |
|----------|-------|
| Critical | 0     |
| High     | 2     |
| Medium   | 2     |
| Low      | 6     |

## 2. Complexity assessment

Scale: a messenger for 20-40 people, before a wide release. 141 files, +5945/-2252, of which the call screen is most.
Complexity is **medium and mostly earned**. The tile arrangement is long but pure and tested. The one place that keeps
growing without structure is `MainShell.kt` (L6).

## 3. Findings

### Fix before the beta

**H1. Answering a call can play the call waiting tone. High.**
`gui/state/CallNotifier.kt:101-106`: any `current` call while a room rings gives `CALL_WAITING`, also when both are the
**same** room. On answering, `DefaultCallService.kt:816-817` empties `ringing` and then sets `current`. The notifier gets
`current` directly, but `ringing` through one more `combine` (`ringingHere`, `:72-75`), so it arrives later, and in between
the notifier sees the answered room ringing during a call. `YapSession` runs it on `Dispatchers.Default`, so nothing
hides that state.
Android makes it audible: `AndroidCallRinger.kt:55-59` starts a 600 ms tone that `play(null)` does not stop, although
`CallRinger` promises that null stops the sound. The desktop chime is cancelled at once and is probably not heard.
The test `ringer_duringAnotherCall_playsCallWaiting` (`CallNotifierTest.kt:266`) has the current call in the ringing room, so
it asserts the bug.
*Fix:* a room does not ring during its own call, and the Android ringer keeps its `ToneGenerator` to stop it:

```kotlin
// before                                             // after
ringing == null || !sounds || … -> null               ringing == null || ringing == call?.roomId || !sounds || … -> null
call != null -> RingSound.CALL_WAITING                call != null -> RingSound.CALL_WAITING
```

Put the test's current call in another room, and add one for answering.

**H2. The phone or desktop goes on ringing after the user answered. High.**
`core/commonMain/…/DefaultCallService.kt:372-402`. `join` publishes its new state only at its end: after leaving another
call (a network send), opening the microphone, announcing the call to every device and writing the log. The one-second
tick usually ends it sooner. Until then `ringing` still holds the room. That was harmless while only a dialog showed; now
there is a sound:

- The ringtone plays on into the opening microphone.
- **Answering from Android's notification** brings the app to the front, `windowFocused` turns true, and the app's own
  ringer *starts* the ringtone for a call already answered (`CallNotifier.kt:103`).
- Answering call B during call A: once A is left there is no current call while B still rings, so a tick there turns the
  single short sound into the full ringtone.

*Fix:* in the core, so that the sound, the dialog and the notification all follow. Keep the room being joined and leave it
out of `ringing`:

```kotlin
// guarded by [mutex]: the room [join] is joining, whose call has been answered
private var joining: RoomId? = null
// join, once nothing refuses it and before leaveLocked():
mutex.withLock { joining = roomId }; recompute()
try { … } finally { mutex.withLock { joining = null } }   // then the recompute() that is there
// recompute: … && call.roomId != joining
```

A failed join rings again, which is right. Add a test with a microphone that is slow to open. Not covered: the time a
permission dialog is open, before `join`, which happens once per install.

**M1. Which call rings here is decided in two places. Medium.**
`CallNotifier.kt:71-75` and `gui/screens/shell/MainShell.kt:1445` both combine "ring here", read-only and
`ringableRooms(...).firstOrNull()`. `isReadOnly` was moved to `gui/state` so that the rule could be copied. The copies already
differ: the shell also asks for the `voice` capability. Sound and dialog must agree, or a call rings with nothing to
answer.
*Fix:* one function beside `ringableRooms` in `RoomPlacement.kt`, used by both, with its comments in one place:

```kotlin
/** The room whose call rings on this device, one at a time; null while none does. */
fun roomRingingHere(ringing: Set<RoomId>, items: List<RoomListItem>, ringsHere: Boolean, local: AccountView?): RoomId? =
    if (ringsHere && !isReadOnly(local)) ringableRooms(ringing, items).firstOrNull() else null
```

The shell keeps only its `voice` check (false on iOS alone, whose sink and ringer do nothing).

**M2. On the desktop the dialing tone can stop the call's speaker from switching. Medium.**
`core/jvmMain/…/JvmMediaNative.kt:362-383`, `LoopedTone.kt:18-26`. Three faults in the same few lines:

- `setPlayoutDevice` moves the tone (`:365`) before the call's audio. If the tone's player cannot open the device, the
  exception skips the switch, and the call stays on the old speaker.
- `AudioPlayer.start()` creates its audio module before the calls that can fail. In `playTone` (`:382`) the failed
  `LoopedTone` is never stored, so nothing stops it and the module leaks.
- `chosenSpeaker` keeps a device object. After that speaker is unplugged the tone still asks for it. The microphone beside
  it does this right: it keeps the id and looks it up when needed (`chosenMicrophone`, `followMicrophone`).

*Fix:* switch the call first and move the tone last; `moveTo` stops its player when starting fails; keep the chosen speaker
as a `MediaDeviceId` and look it up in `playTone`, with the system's default when it is gone.

### Recommended, small

**L1. The slim call bar decides what its button does by comparing label resources. Low.**
`MainShell.kt:1123-1138`: `label == Res.string.call_return -> …`. Changing a text would change the action. The rule behind it,
"our account is in this call on another device", is also written three times: `:1124`, `CallView.kt:255`, `CallView.kt:482`.
*Fix:* choose label and action together in one `when`, and give `CallShown` a function `onOtherDevice(localId)` for the three.
In the same way "nobody hears us" (`muted || !microphone`) is in `CallControls.kt:136` and `MainShell.kt:1499`; one small
function serves both.

**L2. A question asked with a made-up width. Low.**
`MainShell.kt:602-604` calls `callPlacement(callRoom, Float.MAX_VALUE)` only to learn whether the room has a call view.
`CallPlacement.kt:53` holds that condition.
*Fix:* `val viewed get() = voiceChannel || joined` on `CallRoom`, used in both.

**L3. `VideoPixels.jvm.kt` and `VideoPixels.ios.kt` are the same file. Low.**
`gui/media/`, 25 identical lines, both on Skia.
*Fix:* a `skikoMain` source set between common and the two, as `:core` does with `jvmCommonMain`
(`core/build.gradle.kts:102, 146-153`, with `applyDefaultHierarchyTemplate()`). Do it with the iOS media work if the build
change is not wanted now.

**L4. A source that ended can take its replacement down. Low; the shape is older, rewritten in `6aa02a6b`.**
`DefaultCallService.kt:291-297` finds the ended source's kind under `ownMutex`, lets go of it, and then calls
`unpublish(kind)`. A new screen or camera published in between is closed instead.
*Fix:* do it under the same lock, with `unpublishLocked` and `updateOwnLocked`, as `unpublish` does. Move the body of
`unpublish` into one locked function for both, so that a screen still takes its sound along.

**L5. Descriptions that are now wrong. Low, but cheap.**
- `docs/modules/gui-api.md:113-114`: no `CurrentCall.ringOut` and no `Media.setDialingTone`, which are both GUI API; `:113` also
  still says "audio so far, no video".
- `core/commonMain/…/SystemInboundHandler.kt:52`: logs "Removed acknowledged packet from outbox" for every ACK. A presence
  ACK was never in the outbox. "Packet acknowledged" is true for all.

### Optional, not for this release

**L6. `ShellContent` is one function of about 1280 lines. Low; older, and this range added about 170.**
`MainShell.kt:227-1505`. The call's part (placement, small window, picture-in-picture, whole window, watched cameras) is
spread over five places in it (`:556-606`, `:953-1045`, `:1156-1190`, `:1363-1392`, `:1493-1503`) and shares about ten local
values.
*Fix:* a `CallPane` state holder and composable in a file of its own that takes the session, the controller and the
open room. Worth doing before the iOS calls add to it.

## 4. Right as it is

- **The ACK of a ringing presence.** It uses `dispositionRequested`, `PACKET_ACK` and the receiver's normal answer. The id is
  chosen by the sender only where one waits for it. `onAck` beside `onCallPresence` and `onLogOff` follows the handler's
  existing shape, and nothing goes through the outbox, which would resend and dial.
- **Two notes of one ring** (`CallPresenceService.Ringing`, `DefaultCallService.OutgoingRing`). The router knows devices and
  packets, the call service only that somebody has the call. Merging them would cross the layers.
- **The dialing tone started by the GUI.** The core says how the call stands and the GUI decides what that sounds like; the
  tone itself is played in the media stack, so it follows the call's output. All three platforms have the same `playTone`.
- **`CallSink.ringsAloud`.** Android's notification has to make its own sound, because it also rings while the app is not on
  screen; the desktop's cannot loop one. One flag is less than two notifiers.
- **`NotificationKind.CALL`**, which Android never raises. The `when` has to be complete, and the comment says who uses it.
- **The check for desktop notifications passed to `DesktopCallSink`.** It cannot move to `CallNotifier`: Android's call
  notification does not follow that switch.
- **Three ways to play a sound on the desktop** (`Clip` for the app's, `AudioPlayer` for the call's tone, WebRTC for the
  call). The app's sounds play on the system's output and the tone on the call's speaker.
- **`RingOut` in place of the GUI's guess.** `CallShown.rings` and the "is everybody me" test are gone.
- **The pure functions of the call screen** (`callTiles`, `arrangeTiles`, `callPlacement`, `smallVideo`) and the shared
  `BareVideo`, `ControlsOverVideo` and `MuteControl`. The small window, the system's and the popped-out one add no copies.
- **`IntentRequest`, `CameraOpener`, `VideoView`, `cameraMode`, `CallOutput`, `DesktopOs`.** They close M4, M5, L2, L4, L5 and L7 of
  the previous review with one implementation each.
- **`openEnding`** serves the microphone, video and desktop sound with one rule for a source the system ends.
- **The excluded `kotlinx-coroutines-test`** (`composeApp/build.gradle.kts`). It removes the cause and says why; a keep rule
  would ship a test dispatcher.

## 5. Developer experience

Good: each sound has one owner, and the design says which. The friction is `MainShell.kt` (L6).

## 6. Requirements alignment

Issue 59 asks only that receiving a call plays a ringing sound. The caller's side (three states, dialing tone) is more than
that, but it is in the design (§5) and replaces a guess with a fact. The picture-in-picture and call view match
`gui/12-call-screen.md`. No feature outside the design was found.

## 7. Context consistency

The chosen microphone is kept as an id and the chosen speaker as an object (M2). `CallRinger` promises that null stops the
sound, and Android's call waiting tone does not (H1). No unused code was found in the files read.

## 8. Top three actions

1. **Answering ends the ringing at once** (H1, H2): one condition, one field in the core, one fix in the Android ringer.
2. **One rule for which call rings here** (M1): two copies become one.
3. **The tone never gets in the way of the call** (M2): the order of two calls, one cleanup, one id.

## 9. Summary statistics (after all of the above)

| Metric                                             | Now | After |
|----------------------------------------------------|-----|-------|
| Places that decide which call rings here           | 2   | 1     |
| Places that ask "in this call on another device"   | 3   | 1     |
| Copies of the Skia `VideoPixels`                   | 2   | 1     |
| Sounds a `play(null)` does not stop                | 1   | 0     |

## 10. Conclusion

Before the beta: H1, H2, M1, M2 and L5, all small. L1, L2 and L4 are a few lines each and can go along. L3 changes the build, so it
can wait for the iOS media; L6 is a refactoring of its own. After the fixes, try answering on a real phone from the
notification and in the app, and answering a second call during a first.

## 11. Outcome (2026-12-27)

| Finding | Outcome |
|---------|---------|
| H1 | Fixed: a room does not ring during its own call, and `play(null)` ends every sound on Android. |
| H2 | Fixed in the core with `joining`, with two tests that fail without it. On the emulator the app still started its ringtone for a moment after Answer in the notification, before the join reached the core, so an answered call is silent from the tap on (`callToAnswer`), also while a permission dialog is open. |
| M1 | Fixed: `roomRingingHere`. |
| M2 | Fixed: the call switches first, the tone's player is let go when it cannot start, and the speaker is kept by id. |
| L1 | Fixed: `RoomCallBar`, `CallShown.onOtherDevice` and `unheard`. |
| L2 | Fixed: `CallRoom.viewed`. |
| L3 | Fixed: in `skiaMain`, which `master` had added meanwhile. |
| L4 | Fixed: both go through `stopPublishingLocked`. |
| L5 | Fixed. |
| L6 | Fixed for the call's part: `ShellCalls`, `CallPane` and `SmallCall` took about 220 lines out of `ShellContent`. |
