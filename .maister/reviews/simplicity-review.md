# Simplicity review: `stream-options`

**TL;DR:** The branch mostly reuses the paths that exist. Five places repeat something the code already has. One of them matters for behaviour: the data limit is split between videos in two places, and only the sending side keeps a share high enough for a video to be sent. No critical findings, 1 warning, 4 info.

Range: `cf1150b4` to the working tree (clean, 88 files). Read-only: no tests or builds were run, and nothing was measured.

## Profile

| Field | Value | From |
|---|---|---|
| kind | desktop and mobile messenger, one shared Kotlin core | `project/tech-stack.md`, `project/architecture.md` |
| deploy | packaged apps, released from a tag; no server | `project/tech-stack.md`, `project/architecture.md` |
| exposure | peer to peer; values from other devices are untrusted | `docs/modules/av/design.md` §9 |
| data | private messages and calls | `project/tech-stack.md` |
| scale | small trusted networks, 20 to 40 people | `project/tech-stack.md` |

## Warning

### S1. The data limit is split between videos twice, and only one split has a floor

- **New:** `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/call/DefaultCallService.kt:701` (`receivingLocked`) divides the receive limit by the number of videos watched and keeps at least 1 bit/s.
- **Existing:** `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/SenderTuning.kt:12` (`bitrateShare`) divides the upload limit by the number of videos sent and keeps at least `minBudgetShareBps`, 30 kbit/s. The comment at `WebRtcBackendConfig.kt:55` gives the reason: libwebrtc sends no video in less.
- **Why it matters:** the lowest setting is 100 kbit/s, and the app watches every camera on screen (`CallController.kt:382`). With four videos each sender is asked for 25 kbit/s. That arrives as the encoding's own maximum (`SenderEncodings.kt:35`), and `bitrateShare` applies its floor only to the upload share, so nothing raises it. By the project's own note, none of the four would then be sent. This is read from the code, not tried in a call.
- **Simpler form:** apply the floor once, to the result of `bitrateShare`, whichever limit brought it down. Both splits then follow one rule, and the receive side needs none of its own.
- **Saves:** a second, differing version of the rule.
- **Risky:** yes, it changes behaviour. A very low receive limit would be passed in a crowded call, as design §9 already accepts for the upload limit. §9 also says a sender asked for next to nothing sends next to nothing; that line would change.

## Info

### S2. Two more ways to write a frame size, next to `MediaSize`

- **New:** `FrameSize` (`core/src/commonMain/kotlin/org/yapyap/transport/webrtc/types/WebRtcMediaTypes.kt:11`), and `maxWidth` with `maxHeight` in `CallVideoLimit` (`core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/CallTypes.kt:121`), which needs a rule that both or neither are set.
- **Existing:** `MediaSize` (`core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/MediaSize.kt:4`), in the protocol layer that transport, media, the orchestrator and the GUI may all import. `VideoSize` (`media/MediaTypes.kt:65`) was already a second copy before this branch.
- **Effect:** one viewer's limit is a `VideoSize`, then two numbers, then a `VideoSize`, then a `FrameSize`. The conversions are at `DefaultCallService.kt:701` and `:713`, and `SenderEncodings.kt:37`.
- **Simpler form:** `SenderEncoding.maxSize: MediaSize?` and `CallVideoLimit.maxSize: MediaSize?`. Folding `VideoSize` into `MediaSize` as well removes the remaining conversions.
- **Saves:** one type (two with `VideoSize`), the both-or-neither rule and the size conversions.
- **Risky:** yes, for the `CallVideoLimit` part: one presence marker instead of two changes the wire format this branch introduces, so it is easiest before the merge. The `FrameSize` part changes nothing.

### S3. "The lower of a format and a limit" is written twice

- **New in the GUI:** `composeApp/src/commonMain/kotlin/org/yapyap/gui/prefs/UiPreferences.kt:447` (`cameraFormat`).
- **New in the core:** `core/src/commonMain/kotlin/org/yapyap/media/SenderEncodings.kt:60` (`within`, private). Both take the smaller size by height and the smaller frame rate, with the same expressions.
- **Simpler form:** make it a member, `VideoFormat.within(limit)`. `cameraFormat()` becomes `cameraQuality.format.within(receiveLimit())`.
- **Saves:** the GUI's copy of a core rule.
- **Risky:** no.

### S4. A third parser for the sections of a session description

- **New:** `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/MicrophoneTuning.kt:18` and `:27` split the text into media sections and read each `a=mid` with regular expressions.
- **Existing:** `mediaSections` (`DefaultWebRtcBackend.kt:1740`) already lists the sections with their mid, and `msidTrackId` (`SenderTrackId.kt:23`) walks them again to find a track id. `sendsMicrophone` finds each section's mid, then has `msidTrackId` search the whole text again for that same section.
- **Simpler form:** one `mediaSections(sdp)` whose sections carry their text, kind, mid and track id, used by all four functions.
- **Saves:** two of the three walkers.
- **Risky:** no.

### S5. Test code copied where a shared version exists

- **Moving test picture:** the branch moved `fillMovingGradient` and its push loop into the shared harness (`core/src/jvmTest/kotlin/org/yapyap/media/MediaCallHarness.kt:207`, `SyntheticCamera`). The same code, at the same 320 by 180, stays private in `core/src/jvmTest/kotlin/org/yapyap/routing/call/CallAudioLiveIntegrationTest.kt:851` and `:864`, and the branch's new test there uses the private copy. That file already imports `SyntheticMic` from the harness.
- **Hand-written forwarding:** `RecordingMicMedia` (`CallAudioLiveIntegrationTest.kt:749`) forwards every `CallMedia` member by hand, and the branch added two more. Only `openMic` differs. `PinnedEncodingTracks` (`VideoSenderTuningIntegrationTest.kt:263`) already does this with `by media`.
- **Simpler form:** use `SyntheticCamera`, with the `sourceGoesWithTrack` option `SyntheticMic` has, and `CallMedia by delegate`.
- **Saves:** the copied frame code and ten forwarding members.
- **Standard:** `standards/testing/test-doubles.md`, "One shared double per port, no private copies".
- **Risky:** no.

## Smaller things, not counted as findings

- **Misplaced comment:** `emitDescription` (`DefaultWebRtcBackend.kt:1423`) was inserted between `emitSignal` and its KDoc, so the KDoc now describes the wrong function.
- **Special case for a share's sound:** `routesLocked` (`DefaultCallService.kt:954`) handles `SCREEN_AUDIO` on a branch of its own. If `CallMedia.limited` gave a source that isn't video back as itself, the branch could go.
- **Frame rate null:** `VideoFormat.frameRate` became nullable for "as the source draws", and most readers turn null into `MAX_FRAME_RATE`. The camera's fallback to 30 (`CameraMode.kt:21`) is never reached from the app, since `cameraFormat()` always has a rate. Using `MAX_FRAME_RATE` itself for "source" would remove the fallbacks, but the desktop's display-rate lookup would need care.
- **Constant beside config:** `StillPicture.OFFER_AGAIN` (`StillPicture.kt:40`) is a constant, while its sibling timings are `MediaConfig` fields. `config-and-limits.md` asks for a config field for a chosen value.

## Checked and left alone

- **A video source per limit** (`limitedTrack`, `limited`, `limitedOpened`): needed, because libwebrtc turns a shared source down to its most limited viewer. Recorded in design §9 and `standards/backend/transport.md`.
- **Shrinking in the sender on the desktop and in the source on phones:** two mechanisms for one job, recorded in design §9.
- **Still pictures** (`StillPicture`, `KeptPicture`, the once-a-second refresh of an undrawn view): similar names, but each covers a different case.
- **Voice limits through the session description, video limits through presence:** Opus has standard parameters for it, video does not.
- **`StackedSettingsRow`, `fitted`, `signalFlow`, `ownStale`:** they reuse or extract existing code, or follow patterns used elsewhere.
- **`uploadBudgetMbps` kept as the saved name of the data limit:** deliberate, with a test, so an earlier setting survives.
