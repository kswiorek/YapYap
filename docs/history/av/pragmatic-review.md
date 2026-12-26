# Pragmatic review: `7e9c198b..HEAD` on `next-version`

Focus: duplication, needless special cases, and whether Android audio-video fits the existing design. Read-only review:
no build, test or device run. "Branch" means one of the six commits introduced it, "older" that it was there before.

Paths: `core/…` media files are in `core/src/<set>/kotlin/org/yapyap/media/`, GUI files in
`composeApp/src/<set>/kotlin/org/yapyap/gui/`.

## 1. Executive summary

**Status: appropriate, with six fixes to make before the release.** Android video is a real implementation of
`MediaNative`, not a side path: the same queue, sources, `CallService` and GUI. The mess is at the edges:

- two gaps in the **desktop** were worked round or documented away instead of closed (frame rotation, captures that end);
- some code was **copied** instead of shared (the video view, opening a camera);
- two fixes handled one place while the same problem stays elsewhere (dialogs in panes, the Compact control row).

| Severity | Count |
|----------|-------|
| Critical | 0     |
| High     | 2     |
| Medium   | 5     |
| Low      | 8     |

## 2. Complexity assessment

Scale: a messenger for 20-40 people, several platforms, before a wide release. 87 files, +3141/-656.
Complexity is **medium and mostly earned**: Telecom, `MediaProjection`, the foreground service and the tray protocol are
imposed by the systems. No speculative layers were added. `ScreenRecorder` and `StatusNotifierTray` are long because
the platform leaves no shorter way.

## 3. Findings

### Fix before the release

**H1. The desktop never learns that a shared window or screen ended, and the KDoc says it cannot. High; branch.**
`core/src/jvmMain/…/JvmMediaNative.kt:134-146`: "webrtc-java reports no capture that ends by itself, so [ended] is never
called." False for the 1.0.2 in use: it has `MediaStreamTrack.addTrackEndedListener` and `MediaSource.State.ENDED`, and
the `VideoDesktopSource` Javadoc says the source ends and calls the listeners when the user stops sharing from the
system. In the Linux library a permanent capture error leads to the ended state and a change notice.
Result: after the shared window closes or the share is stopped from the desktop, the call still shows us as sharing, with
a frozen picture. It also leaves `ended` as a callback only one platform feeds.
*Fix:* add the listener in `openCamera` and `openScreen` (one helper), call `ended`, take it off in `onDispose`. Nothing
else changes: `DefaultMedia.openVideo` and `CallService` handle it already. Check on a real desktop which events arrive
(window closed, portal stop, camera unplugged): read from the library, not run.

**H2. The call's Leave button is squeezed on 360 dp phones. High; branch.**
`screens/shell/CallStrip.kt:352-384`. On Compact the row is six 48 dp controls and five 12 dp gaps, 348 dp; a 360 dp
phone leaves 328 dp. A `Row` gives the last child what is left, so Leave gets about 28 dp. Camera and share came to
Android in this branch (`Capabilities.android.kt`), which made it six.
*Fix:* 8 dp gaps on Compact (328 dp, an exact fit), or `fillMaxWidth()` with `SpaceEvenly`, which also survives a smaller
width. Small enough to do before the call screen is redesigned.

**M1. Space dialogs are cut to the room list: the bug of `fda185d5`, in another place. Medium; older (`70edf72e`).**
`screens/shell/SpacePane.kt:303-319` composes `MoveToCategoryDialog` and `RenameCategoryDialog` inside the pane, which in a
wide window is a 312-432 dp box (`MainShell.kt:1098`). Their scrim and card are confined to it.
*Fix:* two `ShellDialog` entries drawn by `ShellOverlays`, as `ShareScreen` now is; `PaneDialog` goes. All other
`ScrimOverlay`/`YapModal` uses were checked and sit at window level.
*Rule worth adding* to `frontend/components.md`: a pane never composes a modal; it asks the shell for one.

**M2. An unanswered Android share dialog makes media "stalled". Medium; branch.**
`platform/ScreenCaptureRequests.kt:69-88` waits without a limit, on the media queue. `DefaultMedia.kt:190` allows the
picker timeout (120 s) plus 20 s, then shows media as not responding until the dialog is answered. The desktop treats the same case as
dismissed (`JvmMediaNative.kt:216-233`), and `MediaConfig.pickerTimeout` promises that for every platform.
`OrchestratorFactory.android.kt:67-68` receives the `MediaConfig` and drops it. Mute, camera and close wait on the queue
meanwhile.
*Fix:* pass `config` to `AndroidMediaNative` as on the desktop, and put
`withTimeoutOrNull(config.pickerTimeout) { access.ask() } ?: throw ScreenPickCancelledException()` in
`AndroidVideo.kt:openScreen`. The limit must cover the dialog only, or be longer than the service start.

**L1. Descriptions that are now wrong. Low, but cheap; mostly branch.**
- `capabilities/Capabilities.kt:68`: "voice only on a phone". Android has video now.
- `MediaNative.kt:32-37`: promises a content hint for every platform; Android has only `isScreencast`
  (`AndroidVideo.kt:146`). It also calls the system's picker "(Wayland)".
- `MediaTypes.kt:26-29` and `:126`: `systemPicker` and `Cancelled` name only the Wayland portal; the phone's own
  microphone also has an empty label and is not mentioned.
- `CallStrip.kt` (`onSwitchCamera`): "null where there is nothing to change to", but `MainShell.kt:293` offers it whenever
  `facing` is known, even with one camera; the button then does nothing.
- `components/YapIconButton.kt`: names only the hover tooltip; a long press shows it too.
- `JvmMediaNative.kt:73-74`: a comment attached to nothing (older).

**M3, the desktop half.** Listed below; it should ship in this release, since the Android workaround can only go once
desktops have it.

### Strongly recommended, before iOS (#50)

**M3. The sender works round a gap in the desktop receiver. Medium; the gap is older, the workaround branch.**
`JvmMediaNative.kt:297-303` and `:398-405` pass on only `frame.buffer` and drop `frame.rotation`, which webrtc-java offers.
Instead of fixing that, `AndroidVideo.kt:316-336` (`UprightFrames`) turns each camera frame before sending, and
`docs/modules/av/design.md:361` records it as a rule. An iOS camera would need the same workaround.
*Fix:* `JvmVideoFrame` takes the frame, reports the turned size and turns the pixels; Android's frame does this already
(`AndroidVideo.kt:339-366`). webrtc-java has no rotate call, so turn the BGRA bytes in a small pure function with a test.
Remove `UprightFrames` one release later: desktops not updated yet still show unturned frames sideways.

```kotlin
// before                                   // after
frames(JvmVideoFrame(frame.buffer))         frames(JvmVideoFrame(frame.buffer, frame.rotation))
```

**M4. `VideoView` exists twice. Medium; branch.**
`media/VideoView.android.kt:62-108` and `media/VideoView.jvm.kt:32-86` have the same subscription, frame skipping, fit, crop
and mirror code. Only bytes-to-`ImageBitmap` differs. iOS would be a third copy.
*Fix:* one common `VideoView`, and a small `expect class FrameImages` with `write(width, height, read): ImageBitmap` and
the colour filter (Android's red/blue swap, null elsewhere). iOS uses Skia like the desktop.

**M5. Choosing and opening a camera is written twice. Medium; older, and the branch extended both copies.**
`state/CallController.kt:297-344` and `screens/settings/VoicePane.kt:524-569` each ask permission, take the saved or first
camera, open it and turn each failure into a message. They differ by accident: only the call waits for the first device
list, so a test pressed early can say "No camera found". Three message pairs exist twice
(`strings_shell.xml:42-44`, `strings_settings.xml:99-101`), while the pane borrows `call_camera_not_allowed`. "Mirrored
unless it looks back" is also written twice (`VoicePane.kt:561`, `MainShell.kt:292`).
*Fix:* one `CameraOpener(media, askCamera)` in `gui/state` that returns either the source with its device or the message to
show, used by both; one set of strings; the mirror rule beside it.

### Optional

**L2. The chosen audio output is parsed back out of its id. Low; branch.**
`AndroidMediaNative.kt:327-335` recovers route and address from the string `toOutput()` built, for `callRouter.play`
(`:253`). Keep a small internal type (route, address) that makes the id, or look the device up in the current list.
Prefix ids themselves are the desktop's convention too and are fine.

**L3. Nullable `callRouter` and `screenAccess`. Low; branch.**
`OrchestratorFactory.android.kt:38-39, 55-56`, `AndroidMediaNative.kt:53-54`, `AndroidVideo.kt:64, 85, 89`. The one caller,
`YapYapApplication.kt:53-58`, always passes both. Make them required and drop the null branches: a forgotten argument
would otherwise silently remove screen sharing.

**L4. The "one request to the system" bridge now exists four times. Low; branch added the fourth.**
`PermissionRequests`, `DocumentRequests`, `QrScanRequests`, `ScreenCaptureRequests` repeat register, answer-once and
onDestroy. The QR and screen ones are the same class with another result type. Extract one
`IntentRequest<T>`; the process-level objects stay, as the state standard asks.

**L5. The capture format rule exists twice. Low; branch.**
`AndroidVideo.kt:273-279` and `JvmMediaNative.kt:242-248`: largest size at or below the wanted one, 1280x720 by default. The
desktop also filters by frame rate. Move the choice to a pure common function. The three-line codec mapping
(`AndroidMediaNative.kt:215-218`, `JvmMediaNative.kt:148-151`) can stay.

**L6. A microphone or desktop-sound capture that dies is only logged. Low; older.**
`AndroidMediaNative.kt:368-395`. The call goes on by design, but the user appears unmuted while silent. `endedSources` could
carry microphones later; `DefaultCallService.kt:251-259` looks only in `published`. An issue, not a change now.

**L7. Operating system checks by string. Low; older, four more in this branch.**
`desktop/DesktopTray.kt:28`, `desktop/AwtTray.kt:58`, `desktop/SingleInstance.kt:87`, `desktop/SystemAutostart.kt:39`, beside
about nine older ones in the desktop GUI and `CaptionPlatform` (`CaptionIcons.kt:60`). One `DesktopOs` enum would serve all.

**L8. The full-view toolbar is tight on Compact. Low; branch.**
`CallFullView.kt:122-177`, with a 130 dp slider at `:137`, leaves almost nothing for the title at 360 dp. Leave it for the
planned tray redesign.

## 4. Right as it is

- **One `MediaNative` for all platforms.** Its shape fits iOS: picker entry, `facing`, `AudioRoute` and `ended` map to
  ReplayKit and AVFoundation. CallKit shares the audio session, so no `CallAudioRouter` is needed there.
- **`endedSources`** through `CallMedia` to the normal `unpublish`: general, and safe if a source ends before publishing.
- **Telecom and `AudioManager` for one route.** Telecom wins in a call; `AudioManager` serves the mic test and refused
  calls. Neither covers both. Documented in design §8.3.
- **`mic:phone`, `screen:0`, `systemPicker`.** Ordinary listed devices, not exceptions; the picker flag is Wayland's.
- **`ScreenCaptureAccess`, `CallAudioRouter` and their allow-list lines.** Two narrow app inputs in Android's source set.
  `ScreenCaptureRequests` and `SystemScreenCapture` are apart because `:androidApp` may see no core type.
- **Cancelled and device-gone exceptions.** Older, thrown only by the native port, turned into `OpenResult` in one place.
- **Own `ScreenRecorder`.** libwebrtc's capturer asks for a second display, which Android 14 forbids.
- **`askCameraPermission` returning true** on the desktop and iOS stub; the permission is Android's concern today.
- **`YapFilledIconButton`** reuses the variant colours factored out of `YapButton`.
- **Tray, single instance, autostart, profile card.** They reuse `sessionBus`, `hasService`, `raiseNotice`, `runGuarded`
  and the shared menu items; each platform's entry sits behind one interface. No duplication or needless exception found.

## 5. Developer experience

Good: contracts are described where they are declared, and platform differences stay in platform source sets. Friction:
a change to video drawing or camera opening must be made twice (M4, M5), and H1's comment would stop the next person from
looking for the listener.

## 6. Requirements alignment

Matches phase 8 of the mobile plan. No unrequested feature and no inflated requirement found. The picture-in-picture
and tray redesign are not anticipated in code, which is right.

## 7. Context consistency

One contradiction: Android honours rotation when it receives but avoids it when it sends (M3). `pickerTimeout` is
promised for all platforms and kept on one (M2). No unused code found in the files read; tests were not reviewed.

## 8. Top three simplifications

1. **Feed `ended` on the desktop** (H1): one helper; removes the Android-only callback and a wrong comment.
2. **One `VideoView`** (M4): two copies of about 50 lines become one, and iOS needs only its image step.
3. **One `CameraOpener`** (M5): one flow instead of two and three fewer strings.

## 9. Summary statistics (after all of the above)

| Metric                                  | Now | After |
|-----------------------------------------|-----|-------|
| Copies of the video view                | 2   | 1     |
| Copies of the camera opening flow       | 2   | 1     |
| Platforms that feed `ended` (of 2 real) | 1   | 2     |
| Sender workarounds for a receiver       | 1   | 0 (a release later) |
| Dialogs confined to a pane              | 2   | 0     |

## 10. Conclusion

Before the release: H1, H2, M1, M2, L1, and the desktop half of M3. All small except M3 (small to medium) and H1, which
is small but needs a check on a real desktop. Before iOS: M4 and M5, medium. The rest is optional.

## 11. Outcome (2026-12-26)

| Finding | Outcome |
|---------|---------|
| H1 | Fixed. A desktop source reports the end of its track. A camera never ends its track, so a device listener reports one that is unplugged. Checked with a closed window; unplugging a camera was not tried. |
| H2 | Fixed with `fillMaxWidth()` and `SpaceEvenly`. |
| M1 | Fixed: both are `ShellDialog` entries. |
| M2 | Fixed: the dialog gets `pickerTimeout`. |
| M3 | Fixed on both sides at once: the desktop turns the frame and `UprightFrames` is gone. A desktop still on 0.4.1 shows a phone's camera sideways until it updates. |
| M4 | Fixed: one `VideoView`; a platform supplies only `VideoPixels`. |
| M5 | Fixed: `CameraOpener`. |
| L1-L5 | Fixed. |
| L6 | [Issue 53](https://github.com/kswiorek/YapYap/issues/53). |
| L7 | Fixed in the desktop GUI with `DesktopOs`; the core keeps its own checks. |
| L8 | Left for the redesign of the call screen. |
