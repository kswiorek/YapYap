# AV streams — design draft

Status: draft (2026-12-02). Records what has been agreed so far for voice/video calls, screen sharing, call
presence and WebRTC health. Not yet the design of record; §11 lists what is still open. Every wire type, field
and table below has to justify itself: if another part of the design already covers it, it is left out.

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
- `JvmWebRtcBackend` (webrtc-java) does perfect negotiation and renegotiation; there are no media tracks and
  no ICE restart.
- **The WebRTC backend is rewritten first, in its own piece of work, on the Ktor WebRTC client**
  (`ktor-client-webrtc`), so one common backend serves desktop, Android and iOS. On the JVM, Ktor wraps
  webrtc-java. `WebRtcBackend` stays the seam; Ktor types stay inside the transport. AV work starts after that.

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
- Subscribing to a kind is expressed in the session description itself: the viewer sets that transceiver to
  receive-only (watch) or inactive (stop). No extra wire type.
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

- The display side captures microphone, camera and screen and **pushes raw frames and audio into the core**.
  It also renders remote video and plays remote audio.
- Frames do not travel through the layers. The display side gets a source handle from the core and pushes into
  it; the handle feeds a native WebRTC source directly. Only control passes through the layers:
    - the orchestrator decides which accounts may receive a stream (participants, subscribers);
    - the router maps accounts to devices and attaches the track to their connections;
    - libwebrtc encodes once per connection.
- Inbound: the router exposes remote streams per account (never per device); the orchestrator passes them up
  per room participant; the display side gets frames and audio through a sink.
- The core's API needs its own plain types (audio samples; I420/NV12/ARGB frames with strides) on the GUI
  allow-list (`GuiApiBoundaryTest`).
- On desktop the display side owns echo cancellation (it plays and records, so it feeds what it played as the
  reference, e.g. webrtc-java's `AudioProcessing`) and mixing (per-user volume comes for free). The core uses
  a headless audio device module.
- Mobile fits the same push API: MediaProjection or ReplayKit frames go in like any other.

Native pieces Ktor does not cover (custom sources, remote audio sinks, transceiver direction, sender
parameters, the headless audio module) are reached through Ktor's `getNative()`. How much goes there is open (§11).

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
user-visible.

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
| orchestrator | `CallService` per room: presence state keyed by `(account, handle)`, authorization, ringing rule, single-device rule, subscriptions, GUI API, source handles and remote sinks per participant          |
| router       | new `calls` service (`CallCarrier`): presence fan-out, inbound with handles, link-up snapshots; per-participant media: handle → device, attach tracks, caps; SIGNAL over WebRTC when open; reach value |
| transport    | Ktor-based `WebRtcBackend`: sessions, data channels, transceivers, native sources and sinks, stats, ICE restart, the health probe                                                                      |
| display side | capture, rendering, playout, echo cancellation, device and window pickers, permissions                                                                                                                 |

No new tables. `docs/guide.md` (§2 router services, §6 SYSTEM kinds, §8 status), `gui-api.md`,
`ArchitectureTest` and `PublicApiSurfaceTest` change with the implementation.

## 11. Open

1. **How much goes behind `getNative()`**, and whether the native media pieces become one bridge per platform
   or something else. To be decided with the WebRTC backend design.
2. **Mobile audio:** pushing raw audio and per-track remote audio may not be available in Google's Android and
   iOS libraries, and the OS audio integration (voice processing, Bluetooth routing, Android audio focus, iOS
   CallKit/`AVAudioSession`) expects the native audio module. Likely outcome: audio input is pushed on desktop
   and the native device on mobile, with the display side controlling mute, route and volume either way.
3. Subscribing via transceiver direction depends on transceiver access through the native layer (Ktor has no
   transceiver API).
4. Whether a call log ("X started a call · lasted 12 min") in the DAG is wanted; it would bring back a call id.

## 12. Order of work

1. WebRTC backend on Ktor (separate work), including the renegotiation fix.
2. WebRTC health: probe, ICE restart, stats, reach value, `LinkKeeper.ready`.
3. SIGNAL over open WebRTC links.
4. Presence: `CallPresence` codec and observability profile, `CallCarrier` fan-out/inbound/snapshot,
   `CallService` with ringing and the single-device rule.
5. Audio media: source handles, transceivers, remote sinks, GUI call bar and ringing UI, voice channel view.
6. Camera, then screen share with watch-to-subscribe and sender caps.
7. Tests: codec round-trips, presence expiry/authorization/multi-device tests, a fake media backend for common
   tests, an opt-in two-peer media integration test.
8. Later: encoded input and hardware encoding, TURN on relay nodes, SFU, call log, stage channels.
