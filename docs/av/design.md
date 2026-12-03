# AV streams — design draft

Status: draft (2026-12-02, updated 2026-12-03). Records what has been agreed so far for voice/video calls, screen
sharing, call presence and WebRTC health. Not yet the design of record; §11 lists what is still open. Every wire
type, field and table below has to justify itself: if another part of the design already covers it, it is left
out. How the codebase gets here, including the refactors that come first, is in [`plan.md`](plan.md).

## 1. Goal

Behave like Discord:

- A room (DM, group DM, later a voice channel in a server) has at most one call.
- Anyone sitting in a call is visible to every room member without connecting to it.
- Calling someone rings them for a while. If nobody picks up, the ringing stops, but the call stays visible
  and joinable.
- Voice channels never ring; people just join.

Media is WebRTC only, protected by DTLS-SRTP. It never goes over Tor and never through envelopes; it runs in
parallel with the large-file direct channel path.

## 2. Starting point

- `RoomType.VOICE_CHANNEL` is already on the wire; the GUI renders voice rooms as a stub (W29) and has
  `voice`/`video`/`screenShare` feature flags set to false.
- The transport has a call lifecycle stub (`inviteCall/acceptCall/rejectCall/updateCallOptions/endCall`,
  `incomingCallInvites`, `callStates`, `AvControlMessage` on an "AV" data channel, `WebRtcAvTypes.kt`). It is
  in the wrong layer: ringing and "who is in a call" are about accounts and rooms. **It is deleted**, not
  extended; the transport only moves media.
- This design assumes the two refactors in [`plan.md`](plan.md) are done: `Platform` supplies primitives only,
  and the WebRTC backend is one common backend on the Ktor WebRTC client (`ktor-client-webrtc`), with the engine
  supplied by `Platform` and the old call lifecycle stub deleted. The backend then does perfect negotiation and
  renegotiation over data channels; it has no media tracks and no ICE restart yet.
- Ktor's common API carries everything media needs except native sources and sinks: `addTrack` and `RtpSender`
  (`replaceTrack`, `get`/`setParameters`), remote `trackEvents`, `restartIce()`, statistics, and a public
  `MediaTrackFactory` interface (set through `WebRtcConfig.mediaTrackFactory`). It has no transceiver API.

## 3. The three planes

| Plane         | What                                                       | Delivery                                                  | Meaning owned by   |
|---------------|------------------------------------------------------------|-----------------------------------------------------------|--------------------|
| Call presence | "A and B are in room R's call; A is muted; B is streaming" | soft state, every member device, open Tor or WebRTC links | orchestrator       |
| Ringing       | "A is calling you"                                         | derived from presence; no packet                          | orchestrator / GUI |
| Media         | audio, camera and screen between participants              | WebRTC only, per participant device                       | router + transport |

Presence never requires media, which is what hides the phone-call mechanics: members see a call without
connecting to it.

## 4. Call presence

### 4.1 The packet

A new SYSTEM kind, `CallPresence`, in the same family as typing indicators (hop-signed, never relayed, never
stored):

| Field            | Why it exists                                                                                                                     |
|------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| `roomId`         | which room's call; the router carries it and never interprets it                                                                  |
| `joined/left`    | `left` removes the participant at once instead of waiting for expiry                                                              |
| `joinedAgo`      | relative ms since this participant joined (no clock skew). Drives ringing (§5) and "in call for 12 min" in the GUI                |
| `flags`          | bitset: muted, deafened, camera, streaming. The GUI shows them; viewers need camera/streaming to know there is something to watch |
| `intervalMillis` | refresh cadence; receivers expire an entry at ~2.5× it, as with typing                                                            |

Deliberately left out:

- **Call id.** A call is just "the set of participants in room R", so concurrent starts need no merging. It
  comes back only if a call log is added.
- **Ring list, decline packet.** Ringing is derived (§5); declining only stops ringing on that screen.
- **Stream details** (resolution, bitrate, codec). Added only when something reads them, e.g. a quality badge
  or tier choice.

### 4.2 Delivery

- The orchestrator sends presence to the room's member accounts; the router fans out per account to devices, **including
  the sender's own other devices** (needed for §6.2).
- Only open links are used (WebRTC first, then Tor). Nothing dials, stores or relays: presence that waits is
  a lie.
- Sent on every change (join, leave, mute, camera, stream) and refreshed about every 15 s while joined.
- **Late arrivals:** the router declares `CallPresenceSnapshotProvider` (implemented by the orchestrator, like
  `FrontierSnapshotProvider`) and sends the current snapshot when a link comes up or on `announceOnline`, so a
  device that just came online sees the call immediately.
- `LOG_OFF` from a device implies `left` for it; expiry covers crashes.

### 4.3 Inbound, devices and authorization

- The router hands presence up as `(account, handle, CallPresence)`. The **handle** is an opaque key the
  router mints per sending device; it never exposes the `PeerId`. The orchestrator keys participants by
  `(account, handle)`, so one account may be in a call from several devices (§6.2), and a leave from one
  device does not remove the account while another is still in.
- The router remembers which device each handle stands for, so "connect media to this participant" resolves
  inside the router; the orchestrator never addresses a device.
- **Authorization is the orchestrator's:** presence from an account that is not an active member of `roomId`
  is dropped. Membership changes re-evaluate the in-memory state; a removed member disappears from the call
  and its media is closed.
- All presence is in memory and rebuilt from announcements after a restart. No tables.

### 4.4 Visibility

SYSTEM content is not end-to-end encrypted, but every hop is Tor or DTLS and presence is never relayed, so only
the addressed member device reads it. It reveals what typing indicators already reveal (room id, activity). It
needs an honest `EnvelopeObservability` profile entry.

## 5. Ringing

- Calling = joining the room's call. Nothing else is sent.
- A device **rings** when all of these hold:
    - the room is a text room (DM or group DM), not a voice channel;
    - every participant in the call joined less than the ring window ago (`joinedAgo`, ~30–60 s);
    - this account is not in the call.
- A device whose link comes up mid-ring rings from the snapshot; one that comes up later just sees an ongoing
  call it can join.
- Declining is local: the GUI stops ringing. Other devices of the same account ring until the window ends.
- Caller side: the GUI shows "calling…" from its own state while the window lasts.
- Sleeping phones: push notifications (planned, sent from the sending device) are sent when a call starts, so a
  phone that isn't running can ring too.

## 6. Media plane

### 6.1 Topology

**Full mesh** between participant devices, with **send only to viewers** for video and screen:

| Stream             | Typical bitrate | Mesh upload to 5 others |
|--------------------|-----------------|-------------------------|
| Audio (Opus)       | 32–64 kbps      | ≤ 0.3 Mbps              |
| Camera 360p / 720p | 0.5 / 1.5 Mbps  | 2.5 / 7.5 Mbps          |
| Screen 1080p30     | 2.5–4 Mbps      | 12–20 Mbps              |

- Audio is always sent to every participant.
- Camera and screen are sent only to participants that watch (Discord's "Watch stream"). The presence flags
  say a stream exists; the viewer subscribes on the media connection.
- Audio, camera and screen are negotiated **separately** from each other.
- An **SFU** (Selective Forwarding Unit: a node that receives each stream once and forwards copies, without
  re-encoding) can come later, e.g. on an always-on node. It cuts upload from N copies to one. It ends
  DTLS-SRTP at the SFU, so end-to-end encryption through it needs SFrame/insertable streams. Not built now.

### 6.2 Devices

- Several devices of one account may be in a call; the mesh just counts devices (§4.3).
- Local config option **single device per call** (default on, since two devices in one physical room feed
  back): when a device sees its own account `joined` from another device more recently than itself, it leaves.
  No packet is needed; presence already reaches the account's own devices.
- Headless relay devices never join calls.

### 6.3 Connections and negotiation

- Media goes on the **existing per-peer peer connection** (one ICE/DTLS for envelopes, file channels and
  media). If no session is up, `LinkKeeper.await` opens one (explicit intent bypasses its gate).
- Subscribing to a kind is done on the sender, in common code, without transceivers (Ktor has no transceiver
  API): the viewer says "watch" or "stop" in a small message on the envelope channel, and the sender attaches or
  pauses that track for it through the `RtpSender` that `addTrack` returns (`setParameters` with the encoding
  inactive, or `replaceTrack(null)`). Whether `RtpParameters` exposes per-encoding `active`/`maxBitrate` is not
  yet checked; `replaceTrack` works either way.
- **SIGNAL envelopes go over the open WebRTC envelope channel when there is one, and over Tor otherwise.**
  This makes renegotiation take milliseconds instead of a Tor round trip. An ICE restart after the connection
  dropped still goes over Tor.

### 6.4 Security

- DTLS fingerprints travel in end-to-end sealed SIGNAL content, so media is authenticated to the peer device's
  identity with no extra keys. Through TURN it stays end-to-end.
- Inbound media is accepted only from active devices of current room members that are participants per
  presence. Unexpected inbound streams (nobody subscribed) are ignored.

## 7. Capture, playout and the layers

The core is network I/O. **Capture and display belong to the display side** (the GUI and its platform code,
not only the Compose frontend):

- The display side keeps the devices: it lists them, asks for permission, captures microphone, camera and
  screen, and **pushes frames and audio into a source** that `media` created (§7.2). It never hands a device
  to WebRTC. It also renders remote video and plays remote audio.
- Frames, surfaces, renderers and audio never travel through the layers, and neither do their platform types.
  Only control passes through the layers, as opaque ids:
    - the orchestrator decides which accounts may receive a stream (participants, subscribers);
    - the router maps accounts to devices and attaches the track to their connections;
    - libwebrtc encodes once per connection.
- Inbound: the router exposes remote streams per account (never per device); the orchestrator passes them up
  per room participant as ids; the display side attaches its renderer to that id in `media`.
- On desktop the display side owns echo cancellation (it plays and records, so it feeds what it played as the
  reference, e.g. webrtc-java's `AudioProcessing`) and mixing (per-user volume comes for free); `media` uses
  a headless audio device module.
- Mobile fits the same shape: MediaProjection or ReplayKit frames go into a source like any other.

### 7.1 Where the cut is, and why

Capture belongs to the display side; encoding stays in WebRTC. The encoder is part of the network's control loop,
not of capture: congestion control retargets its bitrate every few hundred milliseconds, libwebrtc asks the
*source* to lower resolution or frame rate when the bitrate cannot hold them (`VideoSinkWants`), receivers ask
for keyframes after loss, and in a mesh each connection has its own bandwidth estimate and so its own encoder.
A pre-encoded stream cannot follow any of that per viewer. So the source handle carries a back-channel:

- **Video source handle:** `wants: StateFlow` (max resolution, max fps) for the display side to honour, and a
  per-platform way to feed frames that keeps mobile zero-copy: desktop pushes I420/NV12 buffers with strides,
  Android gets a `Surface` (CameraX and `MediaProjection.createVirtualDisplay` render into it directly), iOS
  pushes `CVPixelBuffer`s.
- **Audio is one device, not two streams.** Echo cancellation needs playout and capture on one clock, so the
  port is a single `CallAudioDevice` (push 10 ms capture frames, pull 10 ms playout frames): implemented by
  the display side on desktop, by a wrapper of the native audio module on mobile.
- Encoded input (§8 "Later") is therefore an injected encoder the core drives (rates, keyframe requests), not a
  pushed stream.

### 7.2 Two lanes and the `media` service

A platform object needed at both the top (the display side) and the bottom (the transport) must not travel
through the layers: a native source passed GUI → orchestrator → router → transport is a transport type in the
orchestrator's API, opaque or not. The standard answer is a side channel: build the object once at the
composition root, give the bottom a common port to it, give the top a typed reference, and let only ids travel
through the middle. So media has two lanes that never mix:

- **Control lane** — through the layers, all common. Only opaque ids (`LocalSourceId`, `RemoteStreamId`, plain
  value classes) and decisions travel here: who may receive, who is subscribed, whose stream this is.
- **Media lane** — beside the layers, platform-specific. Frames, surfaces, renderers and audio go directly
  between the display side's platform code and `media`.

```
 composeApp (platform)        core: media (service)          core: layers (common)
 ┌──────────────────┐  frames  ┌──────────────────┐ Track  ┌──────────────────────┐
 │ device pickers   │ ───────► │ native sources   │ ─────► │ transport: addTrack  │
 │ capture, perms   │          │ remote sinks     │ ◄───── │ trackEvents          │
 │ renderers, AEC   │ ◄─────── │ audio device     │        │                      │
 └────────┬─────────┘  frames  │ Ktor engine      │ engine │ router / orchestrator│
          │                    └──────────────────┘ ─────► │ (ids only)           │
          └──────── control: ids, "publish", "watch" ────► └──────────────────────┘
```

The lanes touch at one point: the transport asks `media` for a Ktor `WebRtcMedia.Track` by id, a common type.

**`media`** is a service package in `:core` beside the layers, like `crypto` and `protection` (not a separate
Gradle module: nothing uses media without the core, so a module would only add build config and a second
construction path). It may depend on `protocol`; the transport may depend on its common interface; the router
and orchestrator see only its ids. It has two faces:

- **Common face** (`commonMain`), the only part the layers use:

  ```kotlin
  interface Media {
      val engine: WebRtcEngine                         // the platform Ktor engine, owned here
      fun localTrack(id: LocalSourceId): WebRtcMedia.Track
      fun remoteStream(track: WebRtcMedia.Track): RemoteStreamId
  }
  ```

- **Platform face** (`jvmMain`, `androidMain`, `iosMain`): `DesktopMedia`, `AndroidMedia`, `IosMedia` implement
  `Media` and add what the display side uses:
    - desktop: video sources with `push(I420/NV12 frame)`, `wants` and `id`; `attach(RemoteStreamId, frame sink)`;
      a `CallAudioDevice` the display side implements;
    - Android: video sources exposing a `Surface`, `wants` and `id`; `attach(RemoteStreamId, renderer or sink)`;
    - iOS: video sources with `push(CVPixelBuffer)`; `attach(...)` for a Metal view.

`Platform.media()` supplies it (it replaces `Platform.webRtcEngine()`; the engine is owned inside `Media`, so the
transport takes the engine from there). Wiring builds it once, gives the transport the common `Media`, and
exposes it to the GUI as `OrchestratorRuntime.media`, typed as the common `Media`; the GUI's platform source sets
use their platform type (`DesktopMedia`, …), and common Compose code never needs the platform face. It joins the
GUI allow-list (`GuiApiBoundaryTest`) beside the three orchestrator types.

Ktor's common API covers the rest: tracks are added and paused through `RtpSender`, remote tracks arrive as
`trackEvents`, and `media` supplies the engine's `MediaTrackFactory`, so Ktor never opens a device. Only `media`
uses `getNative()`, for three things: a native source behind a local track, a sink on a remote track, and the
audio device module (headless on desktop, native on mobile).

**The flow.** Outbound camera:

1. the display side lists cameras, asks for permission, and the user picks one;
2. it calls `media.createVideoSource()`, getting a platform handle with a common `id`, and captures into it at
   what `wants` asks for;
3. it calls the orchestrator's call API to publish `id` in the room; from there it is control only: the
   orchestrator picks who may watch, the router maps accounts to devices, the transport calls
   `media.localTrack(id)` and attaches it to each connection's `RtpSender`;
4. libwebrtc encodes once per connection; frames went display side → native source → encoder, never through a
   layer.

Inbound: the transport gets `trackEvents` and registers each track with `media.remoteStream(track)`; the router
tags the `RemoteStreamId` with its account, the orchestrator puts it on the participant in the call state, and
the display side calls `media.attach(id, renderer)`. Mute is `Track.enable(false)` (common) or stopping capture.

**What is platform code:**

| Where      | Per platform                                                                                                                          |
|------------|---------------------------------------------------------------------------------------------------------------------------------------|
| composeApp | device lists, permissions, pickers; camera, screen and (desktop) microphone capture; renderers; desktop playout, mixing and echo cancellation |
| `media`    | building the Ktor engine; native video sources (desktop buffers, Android `Surface`, iOS `CVPixelBuffer`); remote sinks; the audio device module |
| the layers | nothing WebRTC-specific                                                                                                               |

**Shared factory.** `localTrack` must return a track built on the same native peer-connection factory as the
engine: a track from another factory cannot be added to the engine's connections. `media` reaches it through
`getNative()` or builds the engine around a factory it creates. This is the media work's first test (§12). If
a platform allows neither, `media` owns a thin engine of its own there; only `media`'s inside changes.

## 8. Encoding and performance

- webrtc-java 0.14 on Linux ships **software** encoders only: VP8, VP9, OpenH264, AV1 (libaom); decoders VP8,
  VP9, OpenH264, dav1d. The encoder set is fixed in the native library. Ktor's JVM engine wraps the same
  library, so it changes nothing here. Mobile libraries already include hardware encoders.
- In a mesh, each sender encodes once per viewer.
- **Now:** software encoding with the settings that exist:
    - codec per kind (VP8 for camera; VP9 or H.264 in screen-content mode for screens);
    - screen tracks marked as detail/text content, "maintain resolution" degradation, capped frame rate;
    - libwebrtc's built-in CPU adaptation;
    - frames handed over as I420/NV12 so the JVM does no colour conversion;
    - watch-to-subscribe and a viewer cap.
- **Later:** a webrtc-java fork (or upstream change) adding an encoder-factory hook, giving an **encoded
  input** path: one encode shared by every viewer, and hardware encoders (VA-API, NVENC, …) on the display
  side. The Tablet project's capture (kmsgrab, x11grab, NvFBC, screen listing via `kscreen-doctor`, fallback
  chain) is reused; its encoding moves from the ffmpeg CLI to a library, because WebRTC needs on-demand
  keyframes and runtime bitrate changes. The core's video input type is kept so this is purely additive, but
  it is not built until needed.
- GStreamer `webrtcbin` is the fallback if the fork turns out impractical.

## 9. WebRTC health

The `TODO [Finishing touches]: real WebRTC health` in `DefaultRouter` is part of this work: calls make it
user-visible. All of it is common code: the probe is a throwaway peer connection read through the
`iceCandidates` flow, and ICE restart and statistics are common API. Statistics arrive as untyped maps
(`WebRtc.Stats.props`), so a small common parser reads the selected candidate pair, RTT, available bitrate and
loss; every non-web engine runs libwebrtc, so the field names should match across platforms.

- **Local reachability probe** (transport): a throwaway peer connection gathers candidates and classifies the
  network — host only (no STUN), server-reflexive (direct likely), relay (TURN works). Comparing mapped ports
  from two STUN servers detects a symmetric NAT. Runs on start, on network changes and every ~10 min.
- **Per peer:** a brief disconnect gets a short grace, then an ICE restart; a failed connection is closed and
  reopened by `LinkKeeper`; a network change restarts ICE on sessions with media. Periodic stats (selected
  candidate pair type, RTT, available bitrate, loss) feed quality caps, a connection-quality indicator and
  logging. Repeated failures with a peer feed `LinkKeeper` backoff instead of retrying every few seconds.
- **Router exposure:** a router-vocabulary reach value (`DIRECT`, `DIRECT_RESTRICTED`, `RELAYED_ONLY`,
  `UNAVAILABLE`, `UNKNOWN`) beside `LocalLinkStatus`. `webRtcLinkKeeper.ready = torReady && reach != UNAVAILABLE`.
  The orchestrator lifts it to the public transport status, so the GUI can warn before a call.
- STUN servers: Google's defaults are acceptable; they are changeable through `WebRtcBackendConfig.iceServers`
  in the config file. TURN on relay nodes is future work.

## 10. Layer placement

| Layer        | Owns                                                                                                                                                                                                   |
|--------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| orchestrator | `CallService` per room: presence state keyed by `(account, handle)`, authorization, ringing rule, single-device rule, subscriptions, GUI API; source and remote stream ids per participant (never frames) |
| router       | new `calls` service (`CallCarrier`): presence fan-out, inbound with handles, link-up snapshots; per-participant media: handle → device, attach tracks, caps; SIGNAL over WebRTC when open; reach value |
| transport    | common Ktor-based `WebRtcBackend`: sessions, data channels, tracks and senders (from `Media` by id), stats, ICE restart, the health probe; no platform code                                            |
| `media`      | service beside the layers; per platform: the Ktor engine, native sources behind local tracks, remote sinks, the audio device module (§7.2)                                                            |
| display side | capture, rendering, playout, echo cancellation, device and window pickers, permissions                                                                                                                 |

No new tables. `docs/guide.md` (§2 router services and the `media` service, §3 its dependency row, §6 SYSTEM
kinds, §8 status), `gui-api.md`, `ArchitectureTest`, `PublicApiSurfaceTest` and `GuiApiBoundaryTest` (the
`media` surface) change with the implementation.

## 11. Open

1. **`media` in detail (§7.2):** the exact source and sink APIs per platform, how `wants` is expressed, the
   `CallAudioDevice` contract, source lifetime and who closes it, and how `media`'s ids relate to the
   orchestrator's call state. To be fleshed out before the media work starts.
2. **Mobile audio:** the OS audio integration (voice processing, Bluetooth routing, Android audio focus, iOS
   CallKit/`AVAudioSession`) expects the native audio module, so mobile's `CallAudioDevice` wraps it at first.
   iOS's `RTCAudioDevice` protocol may later let the display side own the audio unit without changing the port.
3. Whether `RtpParameters` in Ktor exposes per-encoding `active` and `maxBitrate` (§6.3); `replaceTrack` is the
   fallback.
4. **iOS screen share:** a ReplayKit broadcast extension runs in its own process with a ~50 MB memory cap; its
   frames either cross IPC into the app or the extension runs its own peer connection.
5. Whether a call log ("X started a call · lasted 12 min") in the DAG is wanted; it would bring back a call id.

## 12. Order of work

The AV steps, after the refactors, are phase 3 of [`plan.md`](plan.md): WebRTC health, SIGNAL over WebRTC,
presence, `media` on desktop (first test: the shared factory), audio, camera, then screen share.
