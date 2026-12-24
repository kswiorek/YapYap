# AV streams — implementation plan

Status: rough plan (2026-12-03); phase 1 and the phase 2 rewrite implemented on `webrtc-rewrite` (2026-12-03),
pending the manual desktop large-file run; WebRTC health implemented; phase 3 steps 3.1–3.13 implemented on `av-streams`
(2026-12-05); 3.14–3.17, planned 2026-12-05, finish the branch. How the codebase gets from today to the AV
design in [`design.md`](../../modules/av/design.md).
Three phases, each its own change that leaves the app working: a refactor that changes no behaviour, the WebRTC
backend (rewritten without behaviour change, then made healthy), then the feature. Detail is worked out per phase when
it starts.

## Phase 1 — `Platform` supplies primitives, never components

Today `Platform` builds whole backends (`torBackend(...)`, `webRtcBackend(...)`), a leftover from when they were
platform code. `KmpTorBackend` is already common; its one platform piece, the Tor resource loader, is already an
`expect fun` inside the tor package.

- `Platform` keeps only what really differs per platform, as inputs: keyring session factory, driver factory,
  logger, config watcher, file access, and the new `networkMonitor: NetworkMonitor?` (today hidden inside
  `torBackend(...)`).
- Common wiring builds the Tor backend and chooses `KmpTorBackend` or `LoopbackTorBackend` by loopback mode (a run
  mode, not a platform difference). The same for WebRTC once phase 2 lands.
- The rule for platform code: an `expect fun` inside the package when the choice needs no runtime input and is
  never swapped (the Tor resource loader); a `Platform` member when it needs an input from the app (Android
  `Context`, the keyring namespace) or tests and loopback must replace it.
- `JvmPlatform` shrinks to primitives; the Android and iOS factories (still `TODO`) are written against the new
  shape when mobile work starts.
- Docs: the guide's §5 gets the rule; `Platform`'s KDoc says "primitives".
- Done when: same behaviour, all tests green, `Platform` has no backend members other than `webRtcBackend(...)`
  (which phase 2 removes).

## Phase 2 — the WebRTC backend on Ktor, in `commonMain`, and its health

The rewrite is done (pending the manual desktop large-file run): `JvmWebRtcBackend` (webrtc-java) became one common
backend on `ktor-client-webrtc`. `WebRtcBackend`
stays the seam; Ktor types stay inside the transport.

- Everything the current backend does maps onto Ktor's common API (checked against its public API dump):

  | Current backend (webrtc-java)            | Ktor common                                                                              |
  |------------------------------------------|------------------------------------------------------------------------------------------|
  | perfect negotiation, glare `ROLLBACK`    | `signalingState`, `SessionDescriptionType.ROLLBACK`, `setLocalDescription(desc)`         |
  | `onRenegotiationNeeded`                  | `negotiationNeeded: SharedFlow<Unit>`                                                    |
  | trickle ICE, connection state            | `iceCandidates`, `addIceCandidate`, `state`, `iceConnectionState`                        |
  | channel options per kind                 | `createDataChannel(label) { ordered; maxRetransmits; maxPacketLifeTime; negotiated; id }` |
  | binary frames                            | `send(ByteArray)`, `receiveBinary()` / `receive(): Message`                              |
  | `bufferedAmount` (`awaitBufferedBelow`)  | `bufferedAmount`, `setBufferedAmountLowThreshold`, `DataChannelEvent.BufferedAmountLow`  |
  | ICE servers                              | `IceServer(urls, username, credential)` (TURN included), `iceTransportPolicy`            |

- The backend never builds its engine: `Platform.webRtcEngine()` replaces `webRtcBackend(...)`, and common wiring
  builds the backend. Engines are `JvmWebRtc`, `AndroidWebRtc(context)`, `IosWebRtc`. `FileChannelInbox` moves
  to common.
- Includes the session-reuse fix (`TODO: [Finishing touches] renegotiate without removing session` in
  `JvmWebRtcBackend.start`): a remote offer on a live session renegotiates that session instead of tearing it
  down, so data channels, file channels and later media survive renegotiation. The call lifecycle stub (`inviteCall/acceptCall/…`, `AvControlMessage`, the
  "AV" data channel, `WebRtcAvTypes.kt`, `addAvChannel`/`removeAvChannel`) is not ported; it is deleted across
  the layers in this change.
- To get right: the client is experimental; `ROLLBACK` on the JVM engine; the JVM engine's limits (no
  `DataChannelEvent.Error`, send failures throw, `iceCandidatePoolSize` 0); Ktor buffers incoming messages per
  channel (`DataChannelReceiveOptions`), so file channels need enough capacity and the `Close` policy, never a
  silent drop. The direct `webrtc-java` dependency goes; Ktor moves from 3.4.2 to a version with the JVM engine.
- **The rewrite is the check, no spike.** The WebRTC tests move to `commonTest` (the backend tests,
  `FileChannelInboxTest`, the in-memory signaling test, the live router and file-push tests, still opt-in with
  `-PintegrationTests`), each target supplying its test engine. They must pass with unchanged behaviour, plus a
  manual desktop run with a large file transfer between two nodes. This proves parity on the JVM only; Android
  and iOS run the same tests when mobile work starts.
- Docs: `transport.md`, the tech stack, the guide's §8.
- **WebRTC health**, once the rewrite is in ([`../webrtc-health.md`](../../modules/webrtc-health.md)): it concerns WebRTC
  itself, not AV, and is done before the AV work starts, which depends on it.
    1. **Session repair** (done): broken sessions are forgotten so they reopen; a lasting disconnect or a network
       change (`NetworkMonitor` now reaches the WebRTC backend) restarts ICE on live sessions, keeping their
       channels.
    2. **Reachability** (done): the local probe, the router's reach value and `webRtcLinkKeeper.ready`, the public
       status, failure backoff per peer.

## Phase 3 — AV

The design in [`design.md`](../../modules/av/design.md), in small steps. Each step is its own change that leaves the app working
and all tests green; its tests and the docs it touches land with it. The `voice`/`video`/`screenShare` GUI
feature flags stay off until the step that makes each one real. Steps 3.1–3.5 need no media at all; 3.6–3.8 add
media with no user-facing change.

### Calls without media

**3.1 SIGNAL over open WebRTC links** (design §7.3). Done. SIGNAL envelopes go over the WebRTC envelope channel when
it is open, over Tor otherwise; an ICE restart after a drop still goes over Tor.
Done when: renegotiation on a live session never touches Tor; the existing WebRTC tests pass.

**3.2 Call wire types** (design §4.1, §6.1). Done. The `CallPresence` SYSTEM kind (with `watching`) and its
`EnvelopeObservability` profile entry; the `Call` DAG node type (`Joined(first)`/`Left(last)`, one flags byte).
Codecs only, nothing sends them yet.
Done when: codec round-trips and decode-bounds tests pass. Docs: the guide's §6 (SYSTEM kinds, DAG node types).

**3.3 Presence** (design §4, §5, §7.2). Done; `current` carries no media peers yet (they come with audio). Router: the
`calls` service (`CallCarrier`) — fan-out per account
including own devices, open links only, inbound as `(account, handle, deviceId)`, `CallPresenceSnapshotProvider`
on link-up, `LOG_OFF` as left. Orchestrator: `CallService` with presence state, expiry,
authorization against membership, ringing, the single-device rule; the API's control part — `calls`,
`ringing`, `join`, `leave`, `decline`, `setMuted`, `setDeafened` (flags only for now).
Done when: unit tests for expiry, authorization, multi-device keying, ringing window, single-device leave,
snapshot on link-up; two nodes see each other's presence in an integration test. Docs: the guide's §2 (router
services), `router.md`, `gui-api.md`.

**3.4 Call log** (design §6, §12.4.7). Done; the GUI draws no call lines yet (3.5). `CallService` writes
`Joined(first)`/`Left(last)` in every room;
`MessageDisplayItem.Call` (the node's facts) and `RoomMessageWindow.calls`; the GUI's `CallLogReader` reads them
into calls with duration, `ongoing` and `missed` (moved out of the core after 3.13, design §13 item 7); unread counts,
notifications and search skip
`Call` nodes.
Done when: tests for reading the log — a normal call, every row of the missing-nodes table (design §6.3),
missed call on a device that was offline, multi-device grouping.

**3.5 Call GUI without media.** Done behind `Capabilities.voice` (on); the manual two-node run is left for when 3.9
makes calls audible. Live calls in the room list and DM header, join/leave, the incoming-call popup
with accept/decline, "calling…", the "in this call on another device" banner, call log lines in the timeline (DMs and
group DMs; nothing in voice channels), the voice channel view showing who sits there.
Done when: two desktop nodes can start, ring, join and leave a (silent) call and see it in history.

### Media plumbing

**3.6 The `media` skeleton** (design §8.1). Done, narrower than below: `MediaNative` owns the factory and engine
for the node's lifetime and lists devices (only while watched); the audio device module and the id registry come
with the first tracks (3.8/3.9), so nothing touches audio before then. Open: `OrchestratorRuntime.media` makes the
orchestrator depend on `media`; settled by placing `media` between the transport and the orchestrator, with
`CallMedia` as `media`'s own API (design §8.1). `Platform.webRtcEngine()` becomes `Platform.mediaNative()`;
`JvmMediaNative` owns the factory, the audio device module and the engine for the node's lifetime; the backend
borrows the engine and closes only its own connections. `DefaultMedia` with the id registry and `devices`;
`OrchestratorRuntime.media`; `GuiApiBoundaryTest` and `PublicApiSurfaceTest` updated. No tracks used yet.
Done when: behaviour unchanged, all tests green, `DefaultMedia` tested against a fake `MediaNative`. Docs: the
guide's §2–§3 (the `media` service and its dependency row), `transport.md`.

**3.7 The statistics parser** ([`../webrtc-health.md`](../../modules/webrtc-health.md) §3). Done: `WebRtcStatsParser` in
`transport/webrtc/stats`, tested on maps recorded from the JVM engine (one audio track and a data channel over
loopback); its consumers come with 3.9–3.10. Seen while recording: the receiver's `inbound-rtp` carries the
sender's own track id (`trackIdentifier`), a first sign for design §13.1; and webrtc-java crashed natively when
audio was pushed into a custom source before the connection was up, which the 3.8 synthetic source must avoid. Common
parser over Ktor's stats
maps: selected candidate pair, RTT, available bitrate, loss, `audioLevel`. Feeds `CallPeer.quality` and
connection-quality logging.
Done when: parser tests on recorded stats maps from the JVM engine.

**3.8 First media test** (design §7.3, §8.1). Done: the ids `LocalSourceId`/`RemoteStreamId` in `protocol`; the
transport's `MediaTracks` port, implemented by `DefaultMedia` (the id registry); the backend's
`attachTrack`/`detachTrack` and `remoteStreamEvents`. `MediaTrackIntegrationTest` (opt-in) sends a synthetic
audio track built on `JvmMediaNative`'s factory: it arrives with its own id (`mic`), so §13.1 holds; closing the
session ends the stream, and detach then attach resumes it without a new stream. Left for 3.9: the transport
and router passing tracks and streams on (the backend has them, nothing above uses them yet), and building
device tracks with a disposing `onDispose` (Ktor's JVM wrapper frees nothing by default, so a closed track's
native object lives until the factory is disposed). The transport's `MediaTracks` port, `addTrack` and `trackEvents`,
`RemoteStreamId` registration. An opt-in integration test (`-PintegrationTests`) sends a track built on
`MediaNative`'s factory with its own id to a second peer, using a test-only synthetic source so no device is
needed.
Done when: the track arrives on the shared factory and its id survives (or the fallback for track ids is
chosen, design §13.1).

### Features

**3.9a Audio path.** Split from 3.9 so a two-node call can be tried first. Done: joining opens the default
microphone (`CallMedia.openMic`, a device with none joins listen-only) and `CallService` routes it to every other
device in the call (`CallCarrier.setOutgoingMedia`); the router's `CallMediaRouter` keeps those routes applied on
the WebRTC sessions, opening one where needed (explicit intent through `LinkKeeper.await`) and re-attaching after a
session is rebuilt. Remote audio plays through the node's audio module; a node with a user gets the system's sound
devices, a relay a headless module. Mute turns the microphone track off; deafen, and being in no call, stop
received audio (`setReceivingAudio`, one switch in `media` for now, not per device); leaving closes the microphone.
`MediaRole` names a source's track id (`mic`, `camera`, `screen`). `voice` flag on: the GUI from 3.5 (call strip,
call bar, mute and deafen) drives it. Found by the two-node test (`CallAudioLiveIntegrationTest`, opt-in): both
sides attach their microphone at once, so offers collide; a polite side's rolled-back offer could arrive after
the exchange that replaced it (signals ride Tor or the session, unordered) and failed the session, so the
backend now ignores an offer whose SDP session version is not newer than the applied one. A closed track a
sender still holds is freed when the sender lets go (webrtc-java reports it, and a second dispose would crash).
And received track ids are not the sender's (design §13.1, reopened; decided before 3.11: read from the remote SDP).
Done when: unit tests for `DefaultMedia`, `CallService` and `CallMediaRouter`, and the opt-in integration test
covers the mic reaching the other node, mute and leave; then a manual two-node desktop call.

**3.9b Audio settings and indicators.** The GUI saves the settings and hands them to `CallService`, which
holds them in memory and applies them (design §12.4.6); the core reports levels and the GUI decides what counts
as speaking (§12.4.5). In four steps:

1. Received streams per participant (the router tags each `RemoteStreamId` with its handle); per-stream gating
   of received audio (only from devices in our call, never while deafened); `setUserVolume`/`setUserMuted` with
   per-device overrides; `setTransmitting` (push-to-talk).
2. `CurrentCall.peers` with `connection` and `streams`; `audioLevels` from the statistics parser.
3. Input and output device choice: `setInput` (device and processing), `Media.setPlayoutDevice`.
4. GUI: device and processing settings, the push-to-talk key, the per-user volume menu, speaking rings, and
   the voice-call event tweaks.

Done when: those work in a two-node desktop call, with echo cancellation checked by ear.

**3.10 Mic test** (design §12.4.9). `media.micTest` with the loopback call, the level meter and playback in the
voice settings.
Done when: it works on desktop, and the no-network case (design §13.3) is checked.

**3.11 Camera.** The receiver reads each track's role from the remote SDP (design §13.1; done). Then in four
steps:

1. Cameras in `media`: `open(device, CaptureQuality)`, `localTrack`/`remoteTrack`/`close` for the GUI, the desktop
   camera; received streams tagged with their `MediaRole`.
2. `CallService.publish`/`unpublish` and `watch`/`stopWatching` (`watching` in presence): a published camera goes
   only to the devices of the accounts that watch it (`addTrack` on first watch, `replaceTrack(null)` on stop);
   `SelfCallState` shows what is published and watched, `CallPeer.streams` the received camera.
3. GUI: the desktop renderer, the camera picker with a preview, the camera button, video tiles, auto-watch while
   the call view is visible. `video` flag on.
4. Done when: a two-node desktop video call works, and unwatching stops the upload (checked in stats).

**3.12 Screen share.** Screen and window devices, the Wayland portal entry, Go Live, `streaming` flag, "Watch
stream", the watchers list. `screenShare` flag on.
Done when: a desktop screen share reaches a watcher on another node, on X11 and on Wayland.
Built: `Media.listScreens` (screens and windows on demand; on Wayland one portal placeholder per kind),
`open(…, CaptureQuality.FHD)` publishing as `SCREEN`, the share picker, LIVE badges, "Watch stream", the stream
view and our own share with its watchers. The opt-in live test covers a synthetic screen reaching a watcher with
its role, the watchers list and stopping; the real portal and X11 capture are checked by hand. Fixed on the way:
a race reading the native remote description (now kept as text), presence overtaking itself across Tor and WebRTC
(`CallPresence.sentAt`, newest wins per device), and a polite rollback that never re-offered.

**3.13 Stream audio.** A screen share carries the desktop's sound. The engine's audio module records one device (the
microphone), so the stream's audio is our own capture pushed into webrtc-java's `CustomAudioSource` (10 ms
blocks of 48 kHz 16-bit stereo), sent as its own sender role `SCREEN_AUDIO`: published and unpublished with its
screen, sent to whoever watches that screen, played while we watch it (deafen applies).

1. `VoicePrefs` gets the stream-audio setting, a GUI enum: off, everything except YapYap, one app. In one-app mode
   the share picker adds an "Audio from" list of the apps playing now (`Media.listAudioApps`, an app name and an
   opaque id); the other modes leave the picker as it is.
2. `Media.openDesktopAudio(target)` (everything but our own process, or one app) returns an `OpenResult` like a
   camera; `MediaNative` gains the two calls, and a platform without capture refuses them (the share goes out
   silent): macOS, Android and iOS for now.
3. Linux: libpulse over JNA (PulseAudio, and PipeWire through its Pulse layer). One monitor stream per sink-input,
   skipping our own process (or keeping only the chosen app's), mixed in our code; apps starting and stopping are
   followed. The Wayland portal gives video only, so audio is never tied to the shared window.
4. Windows (process loopback needs Windows 10 build 20348, in practice Windows 11; older Windows refuses and the
   share goes out silent): WASAPI process loopback over JNA, one call for both modes (exclude our process tree, or
   include the chosen app's); the app list from the default output's audio sessions.

Capturing everything would capture our own playout of the call and echo it back to the others, which is why our
process is always left out. Without headphones the microphone still picks the shared sound up from the speakers;
echo cancellation does not remove it.
Done when: the opt-in live test carries a synthetic stream audio to a watcher; both modes work by hand on Linux,
and on Windows.
Built: `SourceKind.SCREEN_AUDIO` (refused without a screen, closed with it and when a new screen replaces it, enabled
for a watcher like a microphone that also needs the screen watched), `Media.listAudioApps`/`openDesktopAudio`, the
`DesktopAudioCapture` per OS with a shared 10 ms mixer, the setting (default: everything except YapYap) and the
picker's "Audio from" list. Received stream audio is left out of the speaking rings (inbound statistics carry their
stream). Checked against a live PipeWire: one-app capture isolates its app, the other mode mixes the rest; Windows
is built but not yet run. Fixed after the first hand test: webrtc-java's pushed audio source walks its sinks unguarded,
so a sender attaching or letting go while it pushed crashed the node; pushes and sender changes now take turns
(`MediaTracks.changingSenders`). Everything except YapYap leaves out every YapYap on the desktop (same launcher or
main class), not just our process: a second instance playing the share fed it back in a loop (on Windows only
one process tree can be excluded, so a second instance there is still captured). A dismissed Wayland portal is
`OpenResult.Cancelled` (its D-Bus answer, or a first frame for a pick), so nothing is published.

### Finishing the branch

What 3.1–3.13 left for later, except advanced capture and mobile. Most of it waited on webrtc-java 0.16, the line
Ktor's JVM engine is built on. webrtc-java 1.0.2 has what was missing: per-track volume
(`AudioTrack.setVolume`), native voice activity detection (`PeerConnectionFactory.addVoiceActivityListener`),
video content hints, degradation preference and hardware encoders (`HardwareVideoEncoderFactory`). It is
binary-compatible with Ktor 3.6.2's engine: every webrtc-java member the engine and the core use (312) resolves in
1.0.2 with the same signature, and the observer interfaces they implement gained only default methods.

**3.14 webrtc-java 1.0.2 and per-user volume** (design §8.3, §13.6). `core` declares webrtc-java 1.0.2, which
Gradle resolves for Ktor's engine too. Done: all unit tests and the opt-in WebRTC and media tests pass on it; the
workarounds are rechecked against 1.0.2's source (`changingSenders` removed; the `release` guard kept, since
disposing a track a sender holds still throws; video sinks are now safe from any thread, the media queue keeps them
in order anyway; `RTCPeerConnection.close()` now frees the native connection, which settles W1's leak); per-user and
stream volume are built, core and GUI. Left: the manual call (1). Then:

1. A manual two-node desktop call on 1.0.2: microphone, camera, a screen share through the X11 list and the
   Wayland portal, with its sound; a large file transfer.
2. Our workarounds against 0.16, rechecked one at a time against the 1.0 changelog, and removed where the library
   now covers them: `changingSenders` (0.18 guards `CustomAudioSource`'s sinks), the double-dispose guard in
   `release` (1.0.0 disposes native objects once), the media queue around video sinks (1.0.0 makes track sinks safe
   from any thread). A peer connection's native stack leaking on close (`docs/history/av/code-review-report.md`, W1) is
   checked again.
3. `MediaNative.setVolume(track, volume)` over `AudioTrack.setVolume` (0 to 10, 1 as received; mixer gain, so
   echo cancellation is untouched). `CallService.setUserVolume(account, volume, device)` beside `setUserMuted`,
   with the same per-device override and held like it (§12.4.6); `setStreamVolume(account, volume)` for a screen
   share's sound. Volumes are 0 to 2 in the API (200 % in the GUI, as Discord); mute stays apart, so unmuting
   restores the volume.
4. GUI: the volume slider in the participant menu, saved per account in `VoicePrefs` like the user mutes.

Done when: unit tests for `CallService` (override order, reapplied on a new stream id) and `DefaultMedia`; the
two-node call above, with a peer's volume and stream volume changed by ear. TODO [AV user volume] goes.

**3.15 Stream viewer** (design §12.1, §12.4.10). GUI only; Discord's stream window. Built: the view state in
`CallController` (`CallVideoKey`, `focused`, `fullView`, `poppedOut`, pruned when a video ends, is no longer watched
or the call is left); the stage and small screen tiles in the call view; `CallFullView` as the full-window overlay and
as a pop-out window's content; `StreamWindows`, on the desktop one `JFrame` with a `ComposePanel` for X11 and Wayland
alike, fullscreen by the display's exclusive mode or else maximized. Screens already stayed watched apart from the view,
so step 1 needed only the view state. Left: the hand checks below.

1. Watching moves into `CallController`: a stream stays watched while any view shows it, the call view or its
   own window. Cameras stay watched only while a view shows them (§12.4.4).
2. Focus: clicking a watched stream or a camera tile makes it the stage, large, with the others in a row below it.
   Clicking it again goes back to the grid.
3. Full view: the focused stream over the whole window, like the lightbox for videos: a top bar (name, LIVE,
   stream volume, stop watching, pop out), Esc closes.
4. Pop out: the stream in its own OS window, through a GUI `StreamWindows` that both desktop window hosts
   implement (Compose's `Window`, and a `JFrame` with a `ComposePanel` on Wayland). The call view shows "Shown in
   a separate window · Bring back" in its place. The window has fullscreen (F11, double-click); closing it brings
   the stream back; leaving the call or the stream ending closes it. Mobile has no windows, so it has no pop-out:
   its full view is the whole screen.

Done when: `CallController` tests for watching across views; by hand, on X11 and Wayland: focus, full view, pop
out, fullscreen, bring back, the stream ending while popped out.

**3.16 Encoder tuning** (design §9, §12.3). TODO [AV tuning]. Built: `VideoFormat` in place of `CaptureQuality`;
`SenderEncoding` per source from `senderEncoding` (codec, bitrate table, frame rate, degradation, budget), applied by
the backend's `tuneSender` on attach (codec preferences on a new sender, before the offer) and re-split over the
connections on every attach and detach when there is a budget; content hints at open; the hardware encoder factory,
always. `VideoSenderTuningIntegrationTest` (opt-in) shows on the native stack that VP9 and H.264 preferences lead the
negotiated m-line and the outbound codec, that bitrate, frame rate and degradation reach the sender, and that a
budget splits over two connections and returns when one goes. GUI: stream quality in the share picker (the next
share's default), Advanced video in the voice settings. Left: the two-node check by hand (stats, upload drop, CPU at
60 fps).

1. Check first, in an opt-in test and by hand: that a codec preference set on one side lands in the negotiated
   SDP; what `VideoDesktopSource` reports as content (screen content gets libwebrtc's screen-content mode);
   whether `setFrameRate`/`setMaxFrameSize` take effect live; that a hardware encoder is picked where present and
   software is used where not.
2. `CaptureQuality` becomes a `VideoFormat`: a size cap (or none: the source's own size) and a frame rate, with the
   camera presets (360p, 720p at 30 fps) and the screen choices (720p, 1080p, 1440p, Source × 15, 30, 60 fps).
3. Sender tuning per source, kept by `media` beside the track and applied by the transport on `attachTrack` through
   one platform function over the native sender (like `receiverMid`; iOS stubbed): codec preference (VP8 for
   cameras, VP9 for screens, the rest after them; decided 2026-12-05: the GPU's codec, AV1 or H.264, comes first
   where the GPU encodes one), max bitrate and frame rate from the format (design §9),
   degradation preference (screens keep resolution, cameras keep frame rate), and the content hint on the track
   (`motion` for cameras, `detail` for screens).
4. Upload budget: an optional cap on what one source sends in total, split over the connections it goes to and
   applied again when a watcher comes or goes.
5. Hardware encoding: `MediaNative` builds its factory with `HardwareVideoEncoderFactory`, always (decided
   2026-12-05: no switch; its per-stream fallback to software covers a failing GPU).
6. GUI: "Stream quality" in the share picker (resolution, frame rate; the choice is the next share's default; a
   warning at 60 fps or Source when the GPU encodes none of the codecs); Settings → Voice & Video → Advanced: camera
   and screen codec (Auto: the GPU's), upload budget, default stream quality. All in `VoicePrefs`, handed to the
   core like the input settings.

Done when: in a two-node share, the stats show the chosen codec, frame-rate cap and bitrate limit, and the sender's
upload drops when one of two watchers stops watching. TODO [AV tuning] goes.

**3.17 Voice activity** (design §8.3, §12.4.5). TODO [AV voice activity]. Built: `VoiceGate` (in `media`, since
the mic test takes it), `MediaNative.voiceActivity` over webrtc-java's detector, one speech collector per open
microphone in `CallService` (restarted on a reopen or a gate change, stopped on leave), `AudioLevels.selfSpeaking`,
the gated mic test, and in the GUI the input mode, automatic or manual sensitivity and the mic test's speech light.
Fixed after the first two-node test: muting the track between words stopped libwebrtc's audio processing, so the
detector never heard the next word (the field trial `WebRTC-MutedStateKillSwitch` keeps it running); and the
manual sensitivity became a choice of checks, voice, loudness or both, with a loudness threshold on a live level
meter (§8.3 of the design). Known: the detector reports only changes, so after the microphone reopens mid-sentence
the gate opens at the next start of speech. Saved settings from before lose a push-to-talk choice (the old switch is gone). Left: the two-node
check by hand.

1. `MediaNative.voiceActivity(threshold, hangover): Flow<Boolean>` over webrtc-java's native detector: libwebrtc's
   voice detector, rating every 30 ms of microphone audio after echo cancellation and noise suppression with the
   probability that it holds a voice, and reporting only when speech starts and stops. Android and iOS have no such
   listener in their libraries; they fill the same call when mobile media is built.
2. `media` gates the microphone track on those events, with push-to-talk and mute: the track sends while not
   muted and, in voice-activity mode, while speech goes on, or in push-to-talk mode, while the key is held.
   `CallService.setInput` takes the mode and the sensitivity (`VoiceGate`); our own speaking ring follows the
   gate (`AudioLevels.selfSpeaking`).
3. The mic test runs the same gate: `MicTest.speaking`, and playback lets through only what the gate lets through.
4. GUI: the input mode (voice activity or push-to-talk) replaces the push-to-talk switch; voice activity has
   "Automatically determine sensitivity" (on: the detector's default threshold) and, off, a sensitivity slider
   beside the mic test's meter and its speech light.

Done when: unit tests for the gate with mute and push-to-talk; in a two-node call, speech passes, keyboard and fan
noise do not, the first syllable is not lost, and the slider works live in the mic test. TODO [AV voice activity]
goes: received audio keeps the fixed speaking threshold, since a gated peer sends silence.

### Later

The pushed video source with Tablet capture, mobile `media`, TODO [iOS screen share], encoded input, changing a
share's quality while it is live, TURN on relay nodes, SFU, moderation (server mute, move, disconnect), stage
channels.
