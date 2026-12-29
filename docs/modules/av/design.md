# AV streams — design draft

Status: draft (2026-12-02, updated 2026-12-05). Records what has been agreed so far for voice/video calls, screen
sharing, call presence, the call log and the call API. Not yet the design of record; §13 lists what is still open. Every
wire
type, field and table below has to justify itself: if another part of the design already covers it, it is left
out. How the codebase gets here, including the refactors that come first, is in [`plan.md`](../../history/av/plan.md).

## 1. Goal

Behave like Discord:

- A room (DM, group DM, later a voice channel in a server) has at most one call.
- Anyone sitting in a call is visible to every room member without connecting to it.
- Calling someone rings them for a while. If nobody picks up, the ringing stops, but the call stays visible
  and joinable.
- Voice channels never ring; people just join.
- The room's history shows who started, joined and left a call, and how long it lasted.

Media is WebRTC only, protected by DTLS-SRTP. It never goes over Tor and never through envelopes; it runs in
parallel with the large-file direct channel path.

## 2. Starting point

- `RoomType.VOICE_CHANNEL` is already on the wire; the GUI renders voice rooms as a stub (W29) and has
  `voice`/`video`/`screenShare` feature flags set to false.
- The transport once had a call lifecycle stub (`inviteCall/acceptCall/rejectCall/updateCallOptions/endCall`,
  `incomingCallInvites`, `callStates`, `AvControlMessage` on an "AV" data channel, `WebRtcAvTypes.kt`). It was
  in the wrong layer: ringing and "who is in a call" are about accounts and rooms. **It is deleted**, not
  extended; the transport only moves media.
- This design assumes the two refactors in [`plan.md`](../../history/av/plan.md) are done: `Platform` supplies primitives only,
  and the WebRTC backend is one common backend on the Ktor WebRTC client (`ktor-client-webrtc`), with the engine
  supplied by `Platform` and the call lifecycle stub gone. The backend then does perfect negotiation and
  renegotiation over data channels, repairs broken sessions and restarts ICE on network changes ([
  `../webrtc-health.md`](../webrtc-health.md)); it has no media tracks yet. Today it builds its engine at
  `start` and closes it at `stop`; §8.1 changes that.
- Ktor's JVM engine is built on webrtc-java 0.16; the core lifts it to 1.0.2, which is binary-compatible with it
  and adds what §8.3 and §9 need (per-track volume, voice activity detection, content hints, degradation
  preference, hardware encoders), all reached through the native objects (`getNative()`), never through Ktor.
- What Ktor gives media (checked against its source):
    - common: `addTrack` and `RtpSender` (`replaceTrack`, `get`/`setParameters`), remote `trackEvents`,
      `Track.enable`, `restartIce()`, statistics as untyped maps;
    - no transceiver API; `RtpParameters.encodings` is `Iterable<Any>`, so per-encoding `active` and
      `maxBitrate` are not common;
    - every platform engine is built from a platform media-devices object that owns the native
      peer-connection factory and audio device module (`JvmMediaDevices`, `AndroidMediaDevices`,
      `IosMediaDevices`); the engine config also takes the factory directly (`rtcFactory`);
    - the track wrappers (`JvmVideoTrack`, `AndroidVideoTrack`, `IosVideoTrack`, and the audio ones) are public
      with constructors taking a native track, so a native track built by us becomes a common `Track`. A
      `Track` implemented by us is not possible: `addTrack` casts to Ktor's own wrapper;
    - `getNative()` is a public extension on common tracks.

## 3. The planes

| Plane         | What                                                       | Delivery                                                  | Meaning owned by   |
|---------------|------------------------------------------------------------|-----------------------------------------------------------|--------------------|
| Call presence | "A and B are in room R's call; A is muted; B is streaming" | soft state, every member device, open Tor or WebRTC links | orchestrator       |
| Ringing       | "A is calling you"                                         | derived from presence; no packet                          | orchestrator / GUI |
| Call log      | "A started the call", "B joined", "call ended · 14 min"    | DAG nodes, like any room content                          | GUI                |
| Media         | audio, camera and screen between participants              | WebRTC only, per participant device                       | router + transport |

Presence never requires media, which is what hides the phone-call mechanics: members see a call without
connecting to it. Presence is live and lost on restart; the call log is history and kept.

## 4. Call presence

### 4.1 The packet

A new SYSTEM kind, `CallPresence`, in the same family as typing indicators (hop-signed, never relayed, never
stored):

| Field            | Why it exists                                                                                                                                                                                                                                                                                                                                                     |
|------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `roomId`         | which room's call; the router carries it and never interprets it                                                                                                                                                                                                                                                                                                  |
| `joined/left`    | `left` removes the participant at once instead of waiting for expiry                                                                                                                                                                                                                                                                                              |
| `joinedAgo`      | relative ms since this participant joined (no clock skew). Drives ringing (§5) and "in call for 12 min" in the GUI                                                                                                                                                                                                                                                |
| `flags`          | bitset: muted, deafened, camera, streaming. The GUI shows them; viewers need camera/streaming to know there is something to watch                                                                                                                                                                                                                                 |
| `watching`       | the accounts whose camera or screen this participant watches, each with a kind bitset (camera, screen). Subscription (§7.3), and the GUI's "who is watching" for free                                                                                                                                                                                             |
| `intervalMillis` | refresh cadence; receivers expire an entry at ~2.5× it, as with typing                                                                                                                                                                                                                                                                                            |
| `sentAt`         | the sender's clock at sending (an `Instant` on the type, epoch millis on the wire): presence takes Tor or WebRTC and can overtake itself, so a receiver drops one older than the last it applied from that device (compared only with the same device's, so no skew; the envelope's `createdAt` has whole seconds); one older by more than its lifetime (2.5 intervals) means the sender's clock went back, and counts |
| `receiving`      | the most each video sent to this device may have (`VideoLimit`): frame size (two `Int`s), frame rate, bitrate (an `Int` each), each behind a marker byte, or absent for no limit. The sender keeps within it (§9). Last, and left out for devices that did not say they read it |

`watching` names accounts, not handles: handles are minted by each receiving router (§4.3) and mean nothing to a
third device. When an account is in the call from several devices, a watch applies to all of them; with the
single-device rule on by default (§7.2) that rarely matters.

**Older versions.** Up to v0.4.2-beta3 a presence has no `receiving`, and a packet with more bytes than expected is refused
whole, so the two sides would not see each other in a call. A device therefore says with a bit of the flags byte (0x10, which
older versions ignore) that it reads the limits, and the router sends them only to devices whose last presence said so. Nothing
is late for it: a limit matters only to somebody whose video we watch, and we know of that video by their presence. An older
version sends us its full quality. kswiorek/YapYap#75 removes this once everybody has updated.

Deliberately left out:

- **Call id.** A call is just "the set of participants in room R", so concurrent starts need no merging. The
  call log (§6) marks calls with its own nodes and needs no id in presence either.
- **Ring list, decline packet.** Ringing is derived (§5); declining is told to the account's own linked devices only
  (`OWN_DEVICE_STATE`, docs/modules/mobile/push-notifications.md §5.2), never to the caller.
- **A watch/subscribe packet.** `watching` in presence covers it.
- **What a stream has** (its resolution, bitrate, codec). Added only when something reads it, e.g. a quality badge. What
  a viewer takes is there, as `receiving`: the sender acts on it.

### 4.2 Delivery

- The orchestrator sends presence to the room's member accounts; the router fans out per account to devices, **including
  the sender's own other devices** (needed for §7.2).
- Only open links are used (WebRTC first, then Tor). Nothing dials, stores or relays: presence that waits is
  a lie.
- Sent on every change (join, leave, mute, camera, stream, watch, stop watching, what this device takes of a video) and
  refreshed about every 15 s while joined.
- **Late arrivals:** the router declares `CallPresenceSnapshotProvider` (implemented by the orchestrator, like
  `FrontierSnapshotProvider`) and sends the current snapshot when a link comes up, so a device that just came
  online sees the call immediately. `announceOnline` needs nothing of its own: it opens links, and a device that
  just started is in no call.
- `LOG_OFF` from a device implies `left` for it; expiry covers crashes.

### 4.3 Inbound, devices and authorization

- The router hands presence up as `(account, handle, CallPresence)`. The **handle** is an opaque key the
  router mints per sending device; it never exposes the `PeerId`. The orchestrator keys participants by
  `(account, handle)`, so one account may be in a call from several devices (§7.2), and a leave from one
  device does not remove the account while another is still in.
- The router remembers which device each handle stands for, so "connect media to this participant" resolves
  inside the router; the orchestrator never addresses a device.
- The router also hands up the sending device's identity id (the `PeerId` the GUI already sees in
  `DeviceView`, and that `Call` nodes carry as `authorDeviceId`), for display and per-device settings only (§12). The
  handle stays the only key media commands use; knowing that a device exists is identity, routing
  to it is not.
- **Authorization is the orchestrator's:** presence from an account that is not an active member of `roomId`
  is dropped. Membership changes re-evaluate the in-memory state; a removed member disappears from the call
  and its media is closed.
- All presence is in memory and rebuilt from announcements after a restart. No tables.

### 4.4 Visibility

SYSTEM content is not end-to-end encrypted, but every hop is Tor or DTLS and presence is never relayed, so only
the addressed member device reads it. It reveals what typing indicators already reveal (room id, activity), plus
who watches whom. It needs an honest `EnvelopeObservability` profile entry.

## 5. Ringing

- Calling = joining the room's call. Nothing else is sent (the call log's `Joined` node, §6, is history, not a
  ring).
- A device **rings** when all of these hold:
    - the room is a text room (DM or group DM), not a voice channel;
    - every participant in the call joined less than the ring window ago (`joinedAgo`, `callRingWindow`: 90 s, a network setting);
    - this account is not in the call, nor joining it: ringing stops before the microphone opens.
- A device whose link comes up mid-ring rings from the snapshot; one that comes up later just sees an ongoing
  call it can join.
- Declining stops the ringing on all the account's devices that are linked or link within the window. The caller is not
  told.
- Leaving counts as declining on that device: a call we just left does not ring us back while it is young; the
  room's next call rings again.
- **Caller side:** `CurrentCall.ringOut` says how it goes, until somebody answers. `CONNECTING`: nobody has confirmed the
  call yet. `RINGING`: a device of another member has. `UNANSWERED`: the ring window ended; the call goes on. Only
  `RINGING` plays the dialing tone. While a call rings, its presence asks the receiving device for the ordinary
  `PACKET_ACK` until that device gave one (`CallPresenceService`). A link that merely looks open proves nothing, since
  it may lead to a phone asleep; a phone woken by push gets the snapshot when it links, and confirms that. The ACK says
  the device knows of the call, not that it makes a sound.
- **Sounds** (`CallNotifier`): the ringtone follows *Ring here* and *Notification sound*, and is a single short sound
  during another call. A desktop plays the bundled `files/ringtone.wav` (generated for YapYap, so free of any licence)
  through `CallRinger` and raises a silent notification while its window is not focused. Android rings with the phone's
  own ringtone and vibrates: from the call notification outside the app, from `CallRinger` inside it. The dialing tone is call audio
  (`Media.setDialingTone`), so it plays where the call does.
- Sleeping phones: push notifications (planned, sent from the sending device) are sent when a call starts, so a
  phone that isn't running can ring too. The push can ride on the `Joined(first)` node (§6).

## 6. Call log

### 6.1 The node

A new DAG node type, `Call`, with two variants and one flag each:

| Variant         | Written when                       | Flag means                                                             |
|-----------------|------------------------------------|------------------------------------------------------------------------|
| `Joined(first)` | this device joins the room's call  | when it joined, it saw nobody else in the call: this starts a new call |
| `Left(last)`    | this device leaves the room's call | when it left, it saw nobody else in the call: the call ends here       |

- "Saw" means the writer's presence view (§4) at that moment.
- Everything else is already in the DAG header: room, author account and device (`authorDeviceId`), and the
  author's composition time (`createdAt`, already the GUI's display-order key). The body is one flags byte.
- Each device writes only its own joins and leaves. No device has to decide that it started or ended the
  call for others, so there is no election and no race to resolve.
- It is room content, not room state: it is not a `RoomEvent` and never enters the room fold. Only members may
  author it, as with `Text`. Unread counts, notifications and message search skip it.
- Written in **every** room, voice channels included. The GUI decides what to render (voice channels: nothing
  for now).
- Not logged: mute, deafen, camera and streaming changes. They stay presence-only.

### 6.2 Reading it

- **A call** runs from a `Joined(first)` to the next `Left(last)`, or to the next `Joined(first)` in the room (one more
  than 10 s later: two closer together are one call started from two devices at once), whichever
  comes first. Closed by a `Left(last)`, it lasted until it; closed otherwise, until its latest logged leave, or
  for an unknown time when none was logged. The reading is the GUI's `CallLogReader`: the core hands over the
  nodes as they are (§13 item 7).
- The GUI renders one line per call, on its opening `Joined`: "A started a call", "…that lasted 14 minutes" once
  it ended, or "You missed a call from A". Joins and leaves get no lines of their own; who is in a live call shows in
  the call view, or the bar above the chat. Durations are differences of `createdAt`; skew between devices does not
  matter at minute precision.
- A device switch from the single-device rule (§7.2) is an ordinary join and leave inside the call: it neither
  ends nor lengthens it.
- **Missed call:** a call in which this account wrote no `Joined`. This is exact even on a device that was
  offline the whole time, since every participant logs its own join.
- The ongoing call itself is shown from presence, not from the log.

### 6.3 Missing nodes

A crashed device leaves a `Joined` without a `Left`. The flags bound the damage; nothing needs to hold for every
edge case, since this is history for the user, not state:

| Case                                    | What closes it                                                                                    | Result                                                          |
|-----------------------------------------|---------------------------------------------------------------------------------------------------|-----------------------------------------------------------------|
| A crashes, B stays                      | A expires from B's presence view (~40 s); B's later `Left(last)` closes A's dangling `Joined` too | exact end; A's leave has no time of its own                     |
| A crashes alone                         | the next `Joined(first)` in the room                                                              | closed once anyone calls again                                  |
| A crashes alone, nobody calls again     | the GUI: no live call in presence means the call is over                                          | "call ended" without a duration; display only                   |
| A and B leave at the same moment        | neither saw the other gone, so no `last`; the next `Joined(first)`                                | like a lone crash; the later `Left` gives the end if both exist |
| Two devices start at once               | two `Joined(first)` nodes, the later within 10 s of the earlier                                   | one call, opened by the earlier                                 |
| A false `last` (partition, link not up) | a later `Left` from the hidden participant falls after the close                                  | belongs to no call; the call ends at the false `last`           |

## 7. Media plane

### 7.1 Topology

**Full mesh** between participant devices, with **send only to viewers** for video and screen:

| Stream             | Typical bitrate | Mesh upload to 5 others |
|--------------------|-----------------|-------------------------|
| Audio (Opus)       | 32–64 kbps      | ≤ 0.3 Mbps              |
| Camera 360p / 720p | 0.5 / 1.5 Mbps  | 2.5 / 7.5 Mbps          |
| Screen 1080p30     | 2.5–4 Mbps      | 12–20 Mbps              |

- Audio is always sent to every participant.
- Camera and screen are sent only to participants that watch (Discord's "Watch stream"). The presence flags
  say a stream exists; the viewer's `watching` (§4.1) subscribes.
- Audio, camera and screen are negotiated **separately** from each other.
- An **SFU** (Selective Forwarding Unit: a node that receives each stream once and forwards copies, without
  re-encoding) can come later, e.g. on an always-on node. It cuts upload from N copies to one. It ends
  DTLS-SRTP at the SFU, so end-to-end encryption through it needs SFrame/insertable streams. Not built now.

### 7.2 Devices

- Several devices of one account may be in a call; the mesh just counts devices (§4.3).
- Local config option **single device per call** (default on, since two devices in one physical room feed
  back): when a device sees its own account `joined` from another device more recently than itself, it leaves.
  No packet is needed; presence already reaches the account's own devices.
- Headless relay devices never join calls.

### 7.3 Connections and negotiation

- Media goes on the **existing per-peer peer connection** (one ICE/DTLS for envelopes, file channels and
  media). If no session is up, `LinkKeeper.await` opens one (explicit intent bypasses its gate).
- **Subscription** is done on the sender, in common code, without transceivers: the streamer's `CallService`
  reads each participant's `watching` from presence it already receives and routes the published source to the
  handles of the devices that watch it (`setOutgoingMedia`, as for the microphone); the router maps handles to
  devices, and the transport attaches the track for that device (`addTrack` on the first watch, which
  renegotiates) or pauses it (`replaceTrack(null)` on the returned `RtpSender` when the watch stops;
  `RtpParameters` has no common `active`). There is one sender per role on a connection: a new source of the
  same role (a new share, a reopened microphone) takes the sender over with `replaceTrack`, since libwebrtc names
  a second sender of one track id at random, which would hide its role. The receiver shows a received camera or
  screen only while it watches it.
- **Which track is which:** the native tracks are created with our own ids (`mic`, `camera`, `screen`, and
  `screen-audio` for a screen share's sound, which goes to the screen's watchers and plays only while they watch
  it), and the
  receiver tells camera from screen by the sender's track id, read from the remote description: the received
  track's transceiver `mid`, then that media section's `a=msid:<stream> <track>` (§13.1). The received track's own
  id is not used: it is the random one of this side's transceiver whenever that transceiver took the remote
  m-line. No wire field: the SDP already carries it. On the sending side the first sender of a role gets a
  transceiver of its own (`addTransceiver`, not `addTrack`): the `a=msid` track id is the sender's id, and a
  sender that `addTrack` reused from the peer's offer keeps the random id it got then, which would hide the role.
- **SIGNAL envelopes go over the open WebRTC envelope channel when there is one, and over Tor otherwise.**
  This makes renegotiation take milliseconds instead of a Tor round trip. An ICE restart (after the connection
  dropped, or after a network change) still goes over Tor, on both sides, until the session's envelope channel
  receives data again; a failed direct send falls back to Tor. Details in [`../transport.md`](../transport.md).

### 7.4 Security

- DTLS fingerprints travel in end-to-end sealed SIGNAL content, so media is authenticated to the peer device's
  identity with no extra keys. Through TURN it stays end-to-end.
- Inbound media is accepted only from active devices of current room members that are participants per
  presence. Unexpected inbound streams (nobody subscribed) are ignored.

## 8. Capture, playout and the layers

The core is network I/O; the display side (the GUI and its platform code, not only the Compose frontend) owns
the choices: which device, permissions where the app asks for them, starting and stopping, rendering. **The
native WebRTC library does the capturing and the audio playout**: it integrates capture, echo cancellation and
encoder adaptation, and frames never pass through Kotlin.

Two rules shape the rest:

- **No platform object travels through common code.** Only opaque ids (`LocalSourceId`, `RemoteStreamId`,
  typed value classes with the other cross-layer ids) and decisions pass through the layers: the orchestrator
  decides who may receive and who is subscribed, the router maps accounts to devices and attaches tracks, the
  transport adds them to connections. Native objects appear only in leaves: inside each platform's
  `MediaNative` (renderers get frames through `Media.showVideo`, §8.5).
- **No platform gets its own path.** A capability goes through one common interface on every platform, or on
  none. A platform that lacks a piece fills it behind the same interface; an exception is named only when the
  piece is impossible there.

### 8.1 The `media` service

`media` is a service package in `:core` (not a separate Gradle module: nothing uses media without the core). It
sits between the transport and the orchestrator: it uses the transport's engine and implements its port, and the
orchestrator uses its API. It is not shared vocabulary like `protocol`: what crosses the layers are ids, and the
native objects behind them stay here. It is two parts:

- **`MediaNative`**, a `Platform` primitive (one implementation per platform, built on that platform's Ktor
  media-devices object with device choice added). `Platform.mediaNative()` replaces `Platform.webRtcEngine()`:

  ```kotlin
  internal interface MediaNative : AutoCloseable {
      val engine: WebRtcEngine                                          // built around its own factory
      fun devices(): Flow<List<MediaDevice>>                            // mic, camera, screen/window, speaker
      suspend fun openTrack(device: MediaDevice, format: VideoFormat): WebRtcMedia.Track
      fun setPlayoutDevice(device: MediaDevice)
      fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double)      // per-user volume
      fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? // speech in the microphone (§8.3)
  }
  ```

- **`DefaultMedia(native)`** in `commonMain`, implementing the common `Media` (§12.3): the id registry
  (`LocalSourceId` → local track, remote track → `RemoteStreamId`), source lifetime and closing, one source shared
  by many connections, enabling and volume by id, the merged device lists for the pickers, the mic test. It is
  tested in `commonTest` against a fake `MediaNative`.

**The media queue** (`MediaQueue`). Every native call `DefaultMedia` makes (opening, closing, switching devices, mute, renderers)
runs in order on one media coroutine, never on the caller's thread: a native call can wait on the platform's audio
system for good, and the callers include the GUI's thread. This happens: when a recording stream never becomes ready,
libwebrtc's PulseAudio module waits for it forever under its own lock, and every call that needs the WebRTC worker
thread waits behind it (seen after re-plugging a microphone mid-call). A watchdog times the queue's calls: one still
running after `MediaConfig.nativeCallStall` (20 s, past libwebrtc's own 10 s wait for a recording to start; an open
that may show the platform's picker gets the picker's timeout on top) sets `Media.stalled`, the GUI tells the user to
restart, and `stop` leaves the native stack as it is instead of waiting on it. Only one native flag flip runs on its
caller's thread: switching off a received track as it arrives, on the connection's collector.

**Lifetime.** `MediaNative` owns the native factory, the audio device module and the engine for the node's
lifetime. The backend borrows the engine and no longer closes it at `stop`; it closes only its own peer
connections. Local tracks therefore survive a backend restart.

**Shared factory.** A local track must be built on the same native factory as the engine's connections.
Because the engine is built around `MediaNative`'s own factory, this holds by construction; the first media
integration test confirms it (§14).

**Port and API.** Dependencies run one way, transport ← `media` ← orchestrator:

- `media` implements the transport's port `MediaTracks`, as the orchestrator implements
  `FrontierSnapshotProvider`: `local(id)` for a local track by id, `remote(...)` to register an inbound track
  and get its `RemoteStreamId`;
- `media` offers `CallMedia`, its API for `CallService`: open the microphone, enable or disable a local source,
  switch received audio on or off, enable or disable a remote stream or set its volume, close a source — all by
  id (§12.4). `media` never calls the orchestrator.

The transport takes the engine from wiring and imports nothing from `media`; `media` depends on the transport (the
engine, the `MediaTracks` port, the statistics parser) and `protocol`; the router sees only ids, and the
orchestrator holds ids and names `Media` only to hand it to the GUI.

**GUI.** Wiring exposes `OrchestratorRuntime.media`, typed as the common `Media`. It joins the GUI allow-list
(`GuiApiBoundaryTest`) beside the three orchestrator types. No native or Ktor type crosses it: the GUI shows video
by id (`Media.showVideo`, §8.5), so `:composeApp` does not depend on ktor-client-webrtc.

### 8.2 Capture

- `devices()` merges what each **capture provider** offers. The library is a provider on every platform; our
  own capturers (§8.4) are further providers. The display side picks from one list on every platform and never
  learns which provider is behind an entry.
- **Screens:** where libwebrtc enumerates screens and windows, they are listed for our own picker. On Wayland the
  xdg-desktop-portal dialog is the picker and appears on every share, as Discord's does: the list shows one
  "Screen or window…" entry whose `openTrack` opens the portal. A direct-capture provider (kmsgrab, §8.4) adds
  its screens beside it.
- **Consent** happens inside `openTrack` on every platform: the Wayland portal and macOS already work that way;
  on Android, `MediaNative` asks for the `MediaProjection` consent itself through `ScreenCaptureAccess`, an app input
  of the Android `Platform` like `Context`: the app shows the dialog from its activity and has its foreground service
  running with the `mediaProjection` type before the grant is used, as Android requires.
- Cameras and microphones come from the library on every platform; `VideoFormat` picks the capture format.
- **Android** (`AndroidVideoCapture`): the cameras are listed with the way they look (`CameraFacing`), the front one
  first; one switches by closing the camera in use and opening the other, since many phones cannot open both. The
  screen is one `systemPicker` entry, recorded at the display's size within the format's and following it when the
  phone turns; it goes out without sound.
- **The turn of a frame:** a camera hands its frames out as its sensor lies, with the turn they need noted beside them, and
  WebRTC carries the note to the receiver. `VideoFrame` is upright on every platform: whoever reads a frame turns it.
- **A capture the system ends** (its own "stop sharing", a shared window closed, a camera unplugged or taken away as
  the app leaves the screen) closes its source, and `CallMedia.endedSources` tells `CallService`, which unpublishes it.
  Desktop sound that stops (the sound server went away) ends the same way, and the screen goes on without it.

### 8.3 Audio

The native audio device module captures and plays out on every platform. With capture and playout in one
module, libwebrtc's echo cancellation works, and remote audio is mixed for free.

- Device choice: `devices()` lists inputs and outputs; `setPlayoutDevice` (an ADM device on desktop, OS routing
  on mobile). The audio module has one input and one output, so the microphone is chosen for every microphone
  track at once (`CallService.setInput`, which switches a running capture over), not per `open`. On Android the
  outputs are the phone's communication devices, each with an `AudioRoute` (earpiece, loudspeaker, headset,
  Bluetooth); the microphone follows the output, unless the phone's own, the one input listed, is chosen (the
  recording's preferred device). The chosen one is routed from the
  first microphone or playout start to the last stop, and handed back to the system after it. While Telecom has the
  call, its own route wins over what the app asks `AudioManager` for, so the choice goes to the call too
  (`CallAudioRouter`, which the app's `AndroidTelecom` implements); `AudioManager` alone routes what is no call (the
  mic test).
- **Device choice on Linux:** libwebrtc's audio module there cannot tell webrtc-java which device is which, so it opens
  the system's defaults whatever it is given. `PulseCallRouting` moves its streams to the chosen devices through the
  sound server instead, each once the server has connected it (which puts it where our last one was) and all of them
  when the choice changes, so the call, the mic test and the dialing tone follow. On the system's default they follow
  it as it changes.
- **The audio module stays up on the desktop:** libwebrtc shuts its media engine down with the last peer connection and
  the audio module with it. Every call to the module then fails ("Stop recording failed"), so joining a call with no
  open link left it without a microphone, and the next connection put it back on the default devices. `JvmMediaNative`
  holds one idle connection, which never negotiates, for as long as it lives.
- **A microphone that ends in a call:** the desktop's audio module goes on in silence without a microphone pulled out,
  so the device list tells; on Android the recorder reports that it failed. The source ends like a capture's (§8.2), and
  `CallService` opens the microphone again: the chosen one when connected, otherwise the system's default. With none,
  or when the new one ends within `OrchestratorConfig.callMicrophoneRetryAfter` too, the call goes on listening only
  (`SelfCallState.microphone` is false): the mute button shows it and a toast says so, and a new input choice tries
  again. The router pauses the old source on every session before it attaches the new one, since libwebrtc starts
  recording afresh only once nothing sends the microphone. Android silencing our recording for another app is not an
  error, so it is not noticed.
- Per-user volume: `setVolume` on the remote track, the mixer's gain for that stream, so echo cancellation still
  hears what plays; per-user mute and gating: `enable` on the remote track. Mute, push-to-talk and voice activity:
  `enable` on the local track. Deafen: disabling the remote audio tracks. All of these are driven by
  `CallService` through `media`'s `CallMedia` (§12.4), never by the GUI directly.
- Processing: echo cancellation, noise suppression and automatic gain control are options on `open` (Ktor's
  `AudioTrackConstraints` already carries them).
- Voice activity: libwebrtc's voice detector rates every 30 ms of the microphone, after echo cancellation and noise
  suppression, with the probability that it holds a voice; `voiceActivity` reports when speech starts and ends
  (a threshold on that probability, and a hangover that bridges the pauses between words). `media` sends the
  microphone only while speech goes on, unless push-to-talk is the mode (§12.4.5). Gating on events from the
  capture thread loses no syllable, which polling a level would. Android's and iOS's libraries have no such
  detector: their `voiceActivity` is null, and the voice check then passes, so it never keeps the microphone
  shut. Android (mobile plan Phase 8) sends while unmuted; its settings offer no voice detection.
- Loudness: the other check voice activity can make, alone or with the detector (Discord's manual sensitivity): the
  microphone sends while its level, our sender's `audioLevel` read about 20× a second (`CallCarrier.inputLevel`,
  only while a loudness check needs it), is at or above a threshold, with the detector's hangover. Both checks:
  speech that is also loud enough. A threshold of 0, or no check at all, sends always.
- Gating mutes the local track, and libwebrtc then skips the audio processing once every microphone sender is
  muted, which is where the detector listens: the gate would never hear the next word. The factory is built with
  the field trial `WebRTC-MutedStateKillSwitch` on, which keeps the processing running; the sender's level is
  measured before its mute, so the loudness check keeps hearing too.
- Speaking indicator: the GUI's, from the `audioLevel` the core reports (statistics parser,
  [`../webrtc-health.md`](../webrtc-health.md) §3),
  common code.
- Mic test: a local loopback call (§12.4).
- Mobile OS integration builds on the native module. Android (mobile plan Phase 8, finish M3/G): a
  `JavaAudioDeviceModule` with the phone's own echo canceller and noise suppressor where it has them;
  `AndroidMediaNative` owns the call audio mode, audio focus, routing and proximity lock, entered from the first
  microphone or playout start until the last stops; `AndroidCallSink` rings with a call notification and hands the
  ringing/active call to a self-managed Telecom `ConnectionService`/`PhoneAccount` (`AndroidTelecom`,
  `YapTelecomService`); the node service records as a `microphone` foreground service during a call, and as a
  `mediaProjection` one while the screen is shared. iOS CallKit and `AVAudioSession` come later.

### 8.4 Pushed video source

A **pushed video source** is a native WebRTC video source fed with frames by our own capture code instead of the
library's capturer; the library still encodes and sends it. Every library has one: webrtc-java
`CustomVideoSource`, Android a `VideoSource`'s `CapturerObserver`, iOS `RTCVideoSource` as capturer delegate.

- Common interface: push I420/NV12 buffers with strides; a `wants` flow (max resolution, max fps), derived in
  common code from the sender caps and statistics, for the provider to honour. Library capturers adapt by
  themselves and need no `wants`.
- A provider wraps its own capture and feeds a pushed source; its devices appear in `devices()` like any other.
- Users: the Tablet project's direct capture on desktop (kmsgrab, x11grab, NvFBC; no portal dialog, lower
  latency, but needs `setcap` on ffmpeg), and iOS screen share (ReplayKit), where libwebrtc has no capturer.
  Android has no user: its screen recorder is a library `VideoCapturer` of our own (`ScreenRecorder`), which hands GPU
  textures to the encoder. The library's own `ScreenCapturerAndroid` is not used: it makes a second virtual display
  when the size changes, for which Android 14 ends the recording.
- Built when its first user arrives, on all three platforms at once.

### 8.5 Rendering

The GUI asks `Media.showVideo(id, frames)` for a `LocalSourceId` (a preview) or a `RemoteStreamId`, and gets
`VideoFrame`s on the media stack's decode thread until it closes the `VideoSubscription`. The core adds and removes
the renderer on the native track, on the media queue, in order with the track's other native calls, and removes it
itself first when the source closes or the stream ends, so no native object reaches composition. A frame is valid
only during its callback and converts on demand (`writeBgra`): the desktop view converts one only once the last was
drawn, into a buffer it keeps and one native picture, which it frees when the next replaces it (the garbage collector
would leave gigabytes of them), and skips the rest, but for one a second while nobody draws it (a minimized window), as a
screen that stands still sends no newer one to come back to (§9). Received tracks stay their connection's:
webrtc-java hands them out without a reference of ours, so the core never disposes one (that would free the
connection's), and closing the connection ends them without freeing them. Android's view does the same with two bitmaps in turn, one written
while the renderer may still read the other. iOS implements the callback when its media is built.

### 8.6 The flow

Outbound camera:

1. the display side lists `media.devices()`, and the user picks a camera;
2. it asks `media` to open it, getting a `LocalSourceId` (the native library captures from here on);
3. it calls the orchestrator's call API to publish the id in the room. From there it is control only: the
   orchestrator puts `camera` in presence, the router sees who watches it and maps their accounts to devices,
   the transport calls `MediaTracks.local(id)` and adds the track to each watching device's connection;
4. libwebrtc encodes once per connection.

Inbound: the transport gets `trackEvents` and registers each track with `MediaTracks.remote(...)`; the router tags
the `RemoteStreamId` with its account, the orchestrator puts it on the participant in the call state, and the
display side renders it (§8.5). Remote audio plays by itself (§8.3).

### 8.7 What is platform code

| Where      | Per platform                                                                                                                                                                           |
|------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| composeApp | renderers (§8.5); app-level permission prompts                                                                                                                                         |
| `media`    | `MediaNative`: the engine around its own factory and audio device module, device lists, opening device tracks, volume; later the pushed source's native side and own capture providers |
| the layers | nothing WebRTC-specific                                                                                                                                                                |

### 8.8 Why encoding stays in WebRTC

The encoder is part of the network's control loop, not of capture: congestion control retargets its bitrate
every few hundred milliseconds, libwebrtc asks the source to lower resolution or frame rate when the bitrate
cannot hold them, receivers ask for keyframes after loss, and in a mesh each connection has its own bandwidth
estimate and so its own encoder. A pre-encoded stream cannot follow any of that per viewer, so encoded input (§9
"Later") is an injected encoder the core drives (rates, keyframe requests), not a pushed stream.

## 9. Encoding and performance

- webrtc-java 1.0.2 has libwebrtc's **software** encoders (VP8, VP9, OpenH264, AV1) and **hardware** ones
  (`HardwareVideoEncoderFactory`: VA-API on Linux, NVENC, Media Foundation on Windows, VideoToolbox on macOS),
  falling back to software where a hardware encoder is missing or fails. libwebrtc alone has no desktop hardware
  encoders (Chrome's are in Chromium, not in libwebrtc), so 0.16 had only the software ones. Mobile libraries
  include hardware encoders.
- In a mesh, each sender encodes once per viewer. Hardware makes that cheap, but consumer GPUs cap the encodes
  running at once; past the cap, or when a GPU encoder fails, the factory falls back to software per stream.
- The GPU encoders mostly do H.264 (NVENC, VA-API, Media Foundation) and, on newer GPUs, AV1; VP9 only on Intel,
  VP8 never. So the preferred codec is **the GPU's**: the first of AV1 and H.264 this device's GPU encodes, else
  VP8 for cameras and VP9 for screens. Peers decode H.264 and AV1 in software where they must (OpenH264, dav1d).
  H.265 is never preferred: a peer without a decoder for it could not fall back. The media stack always uses the
  hardware factory; there is no switch, since its fallback already covers a failing GPU.
- **Capture format** (`VideoFormat`, §12.3): a size cap, or none (the source's own size), and a frame rate, of which the
  highest, 240, is as often as the source draws (on the desktop the fastest display's refresh rate). Screens
  360p to 1440p or Source at 1 to 60 fps or Source, from the video settings or as picked for one share; cameras 360p or 720p
  at 30 fps, less where the video settings are lower. What is captured keeps its format while live: stop and share again to raise it.
- **Sender tuning per source**, kept by `media` beside the track and applied by the transport when it attaches the
  track, through one platform function over the native sender and transceiver (as `receiverMid`, §13.1):

  | Source | Codec preference   | Content hint | Degradation     | Max bitrate                                                                   |
  |--------|--------------------|--------------|-----------------|-------------------------------------------------------------------------------|
  | Camera | the GPU's, else VP8, then the rest | `motion`     | keep frame rate | 0.6 Mbps at 360p, 1.5 Mbps at 720p                                            |
  | Screen | the GPU's, else VP9, then the rest | its content's | its content's   | 360p 1, 480p 1.5, 720p 2.5, 1080p 4, 1440p and Source 6 Mbps at 30 fps; ×1.5 at 60 and over, ×0.6 at 15 and under |

  The rest of the codecs stay in the list, so two sides that share no preferred codec still agree on one. The
  frame-rate cap is the format's. The settings may override the codecs (§12.4.11).
- **What a share shows** (`VideoContent`), chosen in the share picker: `DETAIL` (the default; text, a visual novel) is
  hinted `detail` and keeps resolution, `MOTION` (a film, a game) is hinted `motion` and keeps frame rate. The
  tracks of Android and iOS take no hint: their source is a screencast for `DETAIL` only. A camera is always `MOTION`.
- **Everybody sets their own quality, and a video follows the lower of the two sides.** A user sets a size, a frame rate and
  a data limit once (§12.4.11), for cameras and screens alike, for sending and for receiving.
  - **The receiver asks.** Its presence says the most it takes of each video, `receiving` (§4.1): its size, its frame rate,
    and its data limit split evenly between the videos it watches that are being sent (`DefaultCallService.receivingLocked`).
    A camera or screen that starts or stops, or a changed setting, changes that share, and the device says so at once.
  - **The sender decides.** It captures within its own size and frame rate, splits its own data limit evenly between all the
    videos it sends (the upload budget, below), and gives each viewer the lower of that and what they take. Both apply to
    videos already running. Nobody else's picture changes.
  - **Each direction holds the data limit by itself**, so a device that sends and watches may use it twice. Voices and a
    share's sound come on top.
  - The values are untrusted: a size below 16 pixels or a number that isn't positive fails decoding, and a sender that is asked
    for next to nothing sends that viewer next to nothing (`minVideoBitrateBps`, below, at the least).
- **How a viewer gets less than others** (`VideoLimit`, `CallMedia.limited`): what they take that the video has anyway falls
  away (`effectiveLimit`). With nothing left they are sent the video itself, and viewers left with the same share one source.
  - **Each limit has a video source of its own**, fed the capture's frames (`MediaNative.limitedTrack`). A sender's own
    limits are not enough: libwebrtc hands them to the source, which turns down to the most limited of its senders, so
    everybody would get the limited picture. `CallMedia.limited` opens these sources on the media queue, says when one is
    there (`limitedOpened`) and closes the ones no viewer needs; the call routes viewers to theirs, and the router sees only
    another source.
  - The source shrinks its frames itself: with libwebrtc's `adaptOutputFormat` on Android and iOS, with `cropAndScale` on the
    desktop, whose library has no such call.
  - **The bitrate is what saves data.** GPU encoders spend most of what they are allowed whatever the size. Measured on the
    desktop, in one process (a synthetic 1080p visual novel, `DETAIL`, megabytes an hour on the viewer's line, both ways,
    with IP and UDP headers):

    | Sent                          | AV1, NVENC | VP9, software | Moving all the time (AV1 / VP9) |
    |-------------------------------|------------|---------------|---------------------------------|
    | 1080p, 30 fps, no limit       | 1570       | 150           | 1580 / 1720                     |
    | 720p, 5 fps, no bitrate limit | 670        | not measured  | not measured                    |
    | 1080p, 30 fps, 200 kbit/s     | 52         | not measured  | 102 / 101                       |
    | 720p, 10 fps, 200 kbit/s      | 54         | 70            | 90 / 100                        |
    | 720p, 5 fps, 100 kbit/s       | 47         | 51            | 49 / 52                         |
    | 360p, 5 fps, 100 kbit/s       | 47         | 48            | not measured                    |

    So the settings label a bitrate with the most it came to (100 kbit/s: about 50 MB an hour). A low bitrate at the full
    size and frame rate is blocky after a scene change, and a software encoder drops to a few frames a second; a smaller
    size and 5 to 10 fps keep it sharp at the same cost.
  - **A `DETAIL` share costs at least about 47 MB an hour**: libwebrtc pads screen content to 100 kbit/s
    (`screencastMinBitrate`), and Ktor's engine does not let us set that. So the settings offer no lower limit. Only one
    that stands still costs less, as it pauses (below).
- **A screen that stands still is hardly sent.** The encoder goes on with every frame it is given, and a `DETAIL` share is
  padded besides, so a picture nobody touches cost 80 MB an hour (`MOTION`: 40). Without frames libwebrtc stops both, and it
  costs about 1. So the capture holds back frames that show nothing new, once the picture has stood still for
  `MediaConfig.stillPictureWait` (30 s; `StillPicture`): all of them for `DETAIL`, all but one every 1.5 s for `MOTION`.
  - **Why so long.** A low bitrate takes up to 25 s to get a picture sharp, and it has to be sharp before it stops. A pause
    also has a price: a receiver without frames asks for a key frame after 3 s, so the first change after a pause sends the
    whole picture. For one changed line of a 1080p share that was 500 to 620 kB instead of about 180, sharp after 2 to 8 s
    instead of 1 to 2 (at 200 kbit/s: 270 kB, and over 10 s), which is what about 30 s of a still picture cost.
  - **`MOTION` repeats its picture** (`MediaConfig.stillPictureRepeat`), so its receivers never go 3 s without a frame and
    never ask for a key frame: the first change after a pause then builds on what they have. Measured at 1080p, 4 Mbps, one
    changed line (still: megabytes an hour on the line, both ways; change: sent in the 2 s after it):

    | Codec          | Still, repeated | Still, no frames | Change, repeated | Change, no frames |
    |----------------|-----------------|------------------|------------------|-------------------|
    | AV1, NVENC     | 1.3             | 0.7              | 60 kB            | 430 kB            |
    | H.264, NVENC   | 1.3             | 0.7              | 105 kB           | 600 kB            |
    | VP9, VA-API    | 1.9             | 0.7              | 150 to 500 kB    | 420 to 490 kB     |
    | VP8, software  | 14              | 0.7              | 290 kB           | 640 kB            |

  - **`DETAIL` does not**: libwebrtc pads screen content for 2 s after every frame, so a repeated picture costs 50 MB an
    hour. Sending `DETAIL` in libwebrtc's video mode (hinted `motion`, still keeping resolution) ends the padding, and the
    pictures are as sharp from a GPU encoder, but it was tried and dropped: only screen content probes for bandwidth while
    little is sent. After a connection had narrowed to 300 kbit/s and opened again, a share in video mode was still held
    to about 300 kbit/s 15 s later and its next page was blurry for over 8 s; as screen content it was back over 5 Mbps
    and sharp within 1 to 2 s (AV1 and H.264 on NVENC, twice each). Software encoders also lose sharpness or frames in
    video mode, or send several times as much (AV1, VP8).
  - **Who holds it back.** The desktop's capturer hands over the same picture again and again, so its frames pass
    `JvmMediaNative.heldBack`, which compares their checksums (`PictureChanges`). Phones hand over only
    changes, so their capture offers its last frame again every second (`MediaConfig.stillPictureOfferAgain`), without which a
    picture would stay as blurry as it was first sent: iOS's in `BroadcastReader`, Android's in `DrawnFrames`.
    Anything that moves counts: a blinking cursor or a clock with seconds keeps a share going.
  - **Somebody new needs the picture.** The transport says when a connection takes a source it has nothing of
    (`MediaTracks.attached`), and the picture goes out again for the length of the wait.
  - **A renderer that starts meanwhile** (a stream moved to its own window) may get no frame from the connection. So `media`
    copies what a shared screen shows, ours or received, once a second (`KeptPicture`), and starts every renderer with it.
  - A camera is never still: its noise changes every frame.
- **A silent microphone sends next to nothing.** Muted, or with its voice gate closed, a microphone sends silence, which Opus
  still packs into 50 packets a second. `usedtx` (RFC 7587) makes it one every 400 ms: 2.7 MB an hour instead of 23.5 on
  the listener's line, headers included; speech stays about 30. The transport adds it to the Opus parameters of the
  descriptions it sends and of those it receives (`withMicrophoneTuned`), so one side that knows of it is enough for
  both directions and nothing on YapYap's own wire changes. Only microphones get it, told from a share's sound by the track
  id in the sender's description: Opus took the quiet end of piano notes (below about -55 dB) for silence too and cut up
  to half a second.
- **A voice can use less** (`Media.setVoiceLimit`, `VoiceLimit`), the user's one setting for what they send and hear. It
  travels as the silence does, as `maxaveragebitrate` and `ptime` in the same descriptions, each side keeping the lower of
  what it wants and what it is asked for; a change offers again on every connection with a microphone. Half of what a voice
  costs is headers, so a limited one also comes in packets of 60 ms (`MediaConfig.limitedVoicePacket`) instead of 20, which
  delays it by 40 ms more. Measured with speech that never stops, on the listener's line both ways with headers; how
  easy it is to understand is the STOI score of synthetic voices against the original (1 is the same; speech over 0.9 is
  commonly taken as fully understood):

  | Setting | Opus               | MB an hour | STOI  |
  |---------|--------------------|------------|-------|
  | Full    | 32 kbit/s, 20 ms   | 32         | 0.994 |
  | Less    | 16 kbit/s, 60 ms   | 15         | 0.967 |
  | Least   | 8 kbit/s, 60 ms    | 12         | 0.956 |
  | (none)  | 6 kbit/s, 60 ms    | not measured | 0.909 |

  Below 8 kbit/s it is mostly headers that are left, so there is no lower choice. A share's sound is not limited: it is
  mostly music, which needs the bitrate.
- **Upload budget** (`VideoSettings.uploadBudget`): an optional cap on all the video this device sends, split evenly between
  every camera and screen on every connection. The transport applies it again when a watcher comes or goes and when it
  changes (`MediaTracks.uploadBudget`). Without one, each viewer gets the full bitrate.
- **No video is held to less than 30 kbit/s** (`WebRtcBackendConfig.minVideoBitrateBps`), libwebrtc's own least, whether the
  sender's budget or the viewer's limit asks for less: a VP8 video held to 1 bit/s sent no frame at all. So in a crowded
  call a very low limit is passed.
- **Later:** encoded input, one encode shared by every viewer, through webrtc-java's encoder factory hook
  (`VideoEncoderFactory`); the Tablet project's capture (kmsgrab, x11grab, NvFBC, screen listing via
  `kscreen-doctor`, fallback chain) as a capture provider (§8.4). Not built until needed.

## 10. WebRTC health

Moved to [`../webrtc-health.md`](../webrtc-health.md): it is a transport and router concern of its own. What
calls rely on from it:

- broken sessions are repaired and a network change or a lasting disconnect restarts ICE on the live session, so
  media on that session survives a network change;
- the reach value and the public status built on it let the GUI warn before a call;
- the statistics parser (with this work) feeds the speaking indicator, quality caps and a connection-quality
  indicator.

## 11. Layer placement

| Layer        | Owns                                                                                                                                                                                                                                                                                             |
|--------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| protocol     | the `CallPresence` SYSTEM kind and the `Call` DAG node type, with their codecs                                                                                                                                                                                                                   |
| orchestrator | `CallService` (§12.2): presence state keyed by `(account, handle)`, authorization, ringing rule, single-device rule, `watching`, writing `Call` nodes, driving `CallMedia`, applying the volume and input settings the GUI hands it; source and remote stream ids per participant (never frames) |
| router       | new `calls` service (`CallCarrier`): presence fan-out, inbound with handles, link-up snapshots; per-participant media: handle → device, subscriptions from `watching`, attaching tracks; SIGNAL over WebRTC when open                                                                            |
| transport    | common Ktor-based `WebRtcBackend`: sessions, data channels, tracks and senders (through its `MediaTracks` port), stats; borrows the engine; no platform code                                                                                                                                     |
| `media`      | service between transport and orchestrator: common `DefaultMedia` (implements `MediaTracks`, offers `CallMedia` and `Media`, the mic test); per platform only `MediaNative` (§8.1)                                                                                                               |
| display side | device and window pickers, permissions, opening sources, auto-watching cameras in the call view, rendering, reading and rendering the call log                                                                                                                                                   |

No new tables: `Call` nodes are stored like every DAG node. `docs/guide.md` (§2 router services and the `media`
service, §3 its dependency row, §6 SYSTEM kinds and DAG node types, §8 status), `gui-api.md`, `ArchitectureTest`,
`PublicApiSurfaceTest` and `GuiApiBoundaryTest` (the `media` surface) change with the implementation.

## 12. Call and media API

Two new members of `OrchestratorRuntime`: `calls` (the call control lane, accounts and rooms) and `media` (the
devices and the media lane). Both follow the existing services: suspend calls with sealed refusals, `StateFlow`
state, ids instead of objects.

### 12.1 What Discord does, and where it lives

| Discord feature                                                                      | API                                                                                                               |
|--------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------|
| Call shown in a room's sidebar or DM header, with avatars and mute/camera/live icons | `calls.calls`                                                                                                     |
| Incoming call popup with accept/decline; "Ringing…"                                  | `calls.ringing`, `join`, `decline`, `current.ringOut`                                                              |
| Join, leave; one voice connection at a time                                          | `join(room)` leaves the current call first; `leave()`                                                             |
| "You're in this call on another device · Join here"                                  | the own account as a participant in `calls`; joining here makes the other device leave (§7.2)                     |
| Self mute and deafen, kept across calls                                              | `setMuted`, `setDeafened`                                                                                         |
| Camera with preview; Go Live with a source picker                                    | `media.open(device)` → `LocalSourceId`; `media.showVideo` for the preview; `publish(kind, id)`, `unpublish(kind)` |
| Watch stream / stop watching; "who's watching"                                       | `watch`, `stopWatching`; `watchers` on each participant                                                           |
| Speaking ring                                                                        | `audioLevels`; the GUI picks the threshold                                                                        |
| Per-user volume and local mute (per device when an account has several)              | `setUserVolume`, `setUserMuted` (volume 0 to 2: 200 %)                                                            |
| "RTC connecting", ping and quality                                                   | `connection` and `quality` per peer; the existing `directLinkStatus` for "your network blocks direct connections" |
| Input/output device; echo cancellation, noise suppression, AGC                       | `media.devices()`, `media.setPlayoutDevice`, `AudioOptions` on `open`                                             |
| Mic test ("Let's check")                                                             | `media.micTest`                                                                                                   |
| Push-to-talk                                                                         | `setTransmitting`                                                                                                 |
| Voice activity with automatic or manual sensitivity                                  | `setInput(…, gate)`; `AudioLevels.selfSpeaking`; `MicTest.speaking`                                               |
| Stream volume                                                                        | `setStreamVolume`                                                                                                 |
| Stream quality (resolution, frame rate) in Go Live                                   | `VideoFormat` and `VideoContent` on `media.open`                                                                  |
| Less video, or less data for it (not Discord's)                                      | `setReceiveLimit` for what is received, `media.setVideoSettings` and the formats opened for what is sent          |
| Focus a stream or camera, whole window, pop out to its own window                    | the GUI's (§12.4.10), on `watch` and `media.showVideo`                                                            |
| Call lines in the timeline, missed call                                              | `MessageDisplayItem.Call` in room windows and `RoomMessageWindow.calls`, read by the GUI's `CallLogReader`        |

### 12.2 `CallService`

```kotlin
public interface CallService {
    /** Every live call this device can see, from presence: sidebars, DM headers, "join" buttons. */
    public val calls: StateFlow<Map<RoomId, RoomCall>>

    /** The call this device is in, with its media side; null when not in one. */
    public val current: StateFlow<CurrentCall?>

    /** Rooms ringing on this device now (§5); a declined room drops out. */
    public val ringing: StateFlow<Set<RoomId>>

    public suspend fun join(roomId: RoomId): Outcome<JoinRefusal>  // Published | Refused(NotMember, RoomGone)
    public suspend fun leave()
    public suspend fun decline(roomId: RoomId)                     // stops ringing on all own devices

    public suspend fun setMuted(muted: Boolean)
    public suspend fun setDeafened(deafened: Boolean)              // deafen implies mute
    public suspend fun setTransmitting(on: Boolean)                // push-to-talk; not a presence flag

    public suspend fun publish(kind: SourceKind, source: LocalSourceId): Outcome<PublishRefusal>  // MIC | CAMERA | SCREEN
    public suspend fun unpublish(kind: SourceKind)

    public suspend fun watch(account: AccountId, kind: SourceKind)
    public suspend fun stopWatching(account: AccountId, kind: SourceKind)

    /** Account default, or an override for one of the account's devices. Held while the node runs; the GUI saves them. */
    public suspend fun setUserVolume(account: AccountId, volume: Double, device: PeerId? = null)
    public suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId? = null)

    /** The volume of [account]'s screen share sound, 0 to 2; held like [setUserVolume]. */
    public suspend fun setStreamVolume(account: AccountId, volume: Double)

    /** The most video this device receives (§9): each within the size and frame rate, all within the bitrate; at once. */
    public suspend fun setReceiveLimit(limit: VideoLimit)

    /**
     * The microphone, its processing for the next join (reopening the microphone when in a call), and when it
     * sends: on voice activity at a sensitivity, or on push-to-talk.
     */
    public suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions, gate: VoiceGate)

    /** Audio levels of the current call, 0..1, about 4× a second; apart from [current], which they would churn. */
    public val audioLevels: StateFlow<AudioLevels>
}

/** A call as every member sees it: participants merged per account. */
public data class RoomCall(val roomId: RoomId, val participants: List<CallParticipant>, val since: Instant)

public data class CallParticipant(
    val account: AccountId, val joinedAt: Instant,
    val muted: Boolean, val deafened: Boolean, val camera: Boolean, val streaming: Boolean,
    val watchers: Map<SourceKind, Set<AccountId>>,
)

/** The call this device is in: one peer per participant device, since media is per device. */
public data class CurrentCall(
    val roomId: RoomId, val self: SelfCallState, val peers: List<CallPeer>,
    val ringOut: RingOut?,                            // CONNECTING | RINGING | UNANSWERED; null once answered (§5)
)

public data class CallPeer(
    val account: AccountId, val device: PeerId,       // identity, for display and per-device settings (§4.3)
    val connection: PeerConnectionState,              // CONNECTING | CONNECTED | FAILED
    val quality: CallQuality?,                        // later: with quality caps (§9)
    val streams: Map<SourceKind, RemoteStreamId>,
)

/**
 * Our microphone's level, whether voice activity hears us speak, and each peer device's received audio level; empty
 * peers when not in a call.
 */
public data class AudioLevels(val self: Float, val selfSpeaking: Boolean, val peers: Map<PeerId, Float>)

/** When the microphone sends, besides mute. In `media`, since the mic test takes it too. */
public sealed interface VoiceGate {
    /** While both checks asked for agree: the voice detector hears a voice, the level is at or above [loudness]. */
    public data class VoiceActivity(val voice: Boolean = true, val loudness: Double? = null) : VoiceGate
    /** While the push-to-talk key is held (`setTransmitting`). */
    public data object PushToTalk : VoiceGate
}
```

- `joinedAt` and `since` are converted once from `joinedAgo` on arrival.
- `SelfCallState` holds muted, deafened, transmitting, the published source per kind and whether a microphone is open.
- Volumes are 0 to 2, 1 as received; mute stays apart from them, so unmuting restores the volume.
- `join` and `publish` share the runtime `Outcome` vocabulary; `publish` refuses when not in a call or the
  source is closed.

### 12.3 `Media`

```kotlin
public interface Media {
    public val devices: StateFlow<List<MediaDevice>>        // id, kind (MIC, SPEAKER, CAMERA, SCREEN), label
    public val stalled: StateFlow<Boolean>                    // a native call stopped returning (§8.1): restart
    public suspend fun listScreens(): List<MediaDevice>       // screens and windows, listed on each call
    public suspend fun open(device: MediaDeviceId, format: VideoFormat, content: VideoContent): OpenResult  // camera, screen, window
    public fun showVideo(source: LocalSourceId, frames: (VideoFrame) -> Unit): VideoSubscription?  // previews (§8.5)
    public fun showVideo(stream: RemoteStreamId, frames: (VideoFrame) -> Unit): VideoSubscription? // renderers
    public fun close(id: LocalSourceId)
    public fun setPlayoutDevice(device: MediaDeviceId?)        // null: the system's default
    public suspend fun micTest(audio: AudioOptions, gate: VoiceGate): MicTest?  // the chosen input; null: no microphone
    public fun setVideoSettings(settings: VideoSettings)                // codecs, upload budget (§12.4.11)
    public fun setVoiceLimit(limit: Bitrate?)                           // each voice, both ways (§9); null: no limit
}

public interface MicTest : AutoCloseable {
    public val level: StateFlow<Float>     // 0..1, for the meter beside the sensitivity slider
    public val playbackAvailable: StateFlow<Boolean>   // the loopback call delivered the microphone (§13.3)
    public val speaking: StateFlow<Boolean>            // the gate is open; playback lets through only that
    public fun setPlayback(on: Boolean)    // off at start
}
```

- `OpenResult` is sealed: `Opened(LocalSourceId)`, `DeviceGone` or `Failed` (the device is there but would not
  open, e.g. another program holds it); screen share adds `PermissionDenied` and `Cancelled` (the portal or consent
  dialog was dismissed). The microphone is never opened here: joining opens it (§12.4.2), with the input settings.
- `VideoFormat` is a size cap (null: the source's own size) and a frame rate (§9): a camera's closest format at or
  below it, a screen's largest frame size and frame rate. Presets name the camera's (360p, 720p) and the screen's
  choices.
- Screens and windows are not in `devices`: windows come and go without a device event, so the GUI lists them
  with `listScreens` each time its picker opens. On Wayland the library lists one placeholder per kind
  (`MediaDevice.systemPicker`, kinds `SCREEN` and `WINDOW`): opening it shows the portal dialog, which picks.
- `AudioOptions`: echo cancellation, noise suppression, automatic gain control.

### 12.4 Rules

1. **`CallService` drives the tracks.** Mute must flip the presence flag and the mic together, so the GUI never
   toggles a track: it calls `setMuted`, `setDeafened`, `setTransmitting`, `setUserVolume`, `setUserMuted`, and
   `CallService` applies them through `media`'s `CallMedia` (§8.1), by id.
2. **Publishing hands the source to the call.** After `publish`, `unpublish`, `leave` and switching calls close
   the source through `CallMedia`. A source opened only for a preview is the GUI's to close. The microphone needs
   no publish: joining opens it through `CallMedia` (with the saved input settings), and a device without one
   joins listen-only.
3. **Id lifetimes.** A `LocalSourceId` lives from `open` until it is closed. A `RemoteStreamId` lives as long as one
   inbound track: a reconnect or a new track gives a new id in `current`, and the GUI's renderer, keyed by the id,
   re-attaches. Leaving removes it. Ids are never reused.
4. **Cameras are watched while they show.** As in Discord, cameras show without asking: the GUI calls
   `watch(account, CAMERA)` for every camera while its call view is on screen, split, full or over the whole window,
   and for the one in the small window elsewhere ([`gui/12-call-screen.md`](../gui/12-call-screen.md)). It stops for
   the rest, and for all while the app is off screen, which saves the senders' upload. Screens stay an explicit "Watch
   stream", which closing the small window ends, together with their sound: the two are watched as one.
5. **Speaking** is the GUI's call for others: the core reports levels, the GUI picks the threshold. Our own ring
   follows voice activity (`AudioLevels.selfSpeaking`) while the mode is voice activity, and the key while it is
   push-to-talk (its key heard anywhere on the desktop while in a call: the portal's global shortcuts on Wayland, a
   global keyboard hook elsewhere, the window's own keys as the fallback; docs/modules/gui/05-settings.md); a gated peer
   sends silence, so a fixed threshold on received levels stays right. The transport reads `audioLevel` about 4× a
   second while in a call, the router
   reports it per participant, `CallService` publishes it in `audioLevels`. The own level comes from the local
   source's stats. The GUI's first pick: a level of 0.015 (about -36 dBov) or more, held 500 ms so a ring stays
   lit between words; our own ring only while unmuted and transmitting. What voice activity checks is an input
   setting (rule 6): the voice, the loudness or both. The loudness threshold is a slider on a decibel scale
   (−60 dB to 0 dB, all the way left sending always) with the microphone's live level behind it, green while it
   would send, from a mic test the settings pane runs (playback off) while loudness is checked.
6. **Settings are the GUI's; applying them is the core's.** Per-user volume and local mute (per account, with an
   optional override per peer device) and the input settings (device, processing options and the voice gate; later gain, per input
   device) are display preferences: the GUI saves them with its own
   preferences and hands them to `CallService` at start and on every change. `CallService` holds them in memory (like
   mute and deafen) and applies them whenever that account's or device's audio appears, since stream ids
   change on every reconnect without the GUI taking part. The input settings are used on the next join, and
   reopen the microphone when in a call.
7. **The core hands over call log nodes; the GUI reads them.** The core owns which nodes a room has, their order
   and visibility, not how they read as calls. A `Call` node becomes `MessageDisplayItem.Call` with only its facts:
   the account, the device, `JOINED` or `LEFT`, and the `first`/`last` flag. A main chat's window places them among
   its items and also offers the room's whole log as `RoomMessageWindow.calls`, since reading a call takes nodes
   outside the loaded page. The GUI's `CallLogReader` groups devices, finds the calls and their duration,
   `ongoing` (from the call presence it already watches) and `missed` (§6.2), and picks how much to show: one
   Discord-style line in DMs, nothing in voice channels for now.
8. **Joining is never refused for a missing direct connection.** The user is in the call and visible; peers
   show `CONNECTING` or `FAILED`, and the GUI shows the network warning it already has.
9. **Mic test** is a local loopback call in `DefaultMedia`, common code on every platform: two throwaway peer
   connections on `MediaNative`'s engine, connected in-process with no ICE servers (like the reachability probe).
   The mic, opened with the chosen `AudioOptions`, goes into A; B receives it and the native audio module plays
   it, so the user hears the same processed audio peers would, within the voice limit (§9), also when that changes. `level` comes from A's media-source `audioLevel`
   (~10× a second); playback off disables B's remote track. It tests the input chosen through
   `CallService.setInput` (the audio module has one input, §8.3), so `micTest` takes only the options. B's
   stream is registered like a call's, so a playout switch during the test restarts playout. Unchecked: libwebrtc
   ignores the loopback interface
   by default, so a machine with no network interface up may not connect the two.
10. **Stream viewer** is the GUI's, as Discord's: a watched stream or camera can be focused (large, the others
    beside or below it), the whole call view shown over the window, or a stream popped out to its own OS window with
    fullscreen ([`gui/12-call-screen.md`](../gui/12-call-screen.md)). Watching is held by
    the GUI's call controller, not by a view, so a popped-out stream stays watched while the call view is away; the
    window closes when the stream ends or the call is left. Mobile has no windows of its own and no pop-out; the small
    window over the rest of the app is on every platform, and Android's own takes over off screen.
11. **Video settings** are the GUI's, applied by the core like the input settings. The size, frame rate and data limit are
    one set for both directions (§9): the GUI opens cameras and screens within the size and frame rate, hands the data limit
    over as the upload budget (`Media.setVideoSettings`, at once), and all three as what this device takes
    (`CallService.setReceiveLimit`, at once). What a voice may use is a choice of its own (`Media.setVoiceLimit`, §9), also
    for both directions. The share picker may pick another size and frame rate for one share; those are
    not saved, since they would change what is received too, while its priority (detail or motion) is. The advanced settings
    have the camera and screen codec preferences (Auto: the GPU's, §9), which apply to the next attached track.

### 12.5 Left out

Server mute, move and disconnect (needs wire and RBAC), voice channel user limits, stage channels, soundboard and
similar extras, raising a share's quality while it is live.

## 13. Open

1. **Own track ids at the receiver (§7.3): decided.** A track created as `mic` arrives as `mic` only when the
   receiver has no transceiver of its own to reuse; when both sides send audio (every call), the receiver's own
   transceiver takes the remote m-line and keeps the random track id it was created with (seen in the two-node
   audio test, 3.9a). The receiver therefore reads the sender's track id from the remote description, by the
   received track's transceiver `mid` (`senderTrackId` in the transport; one platform function, `receiverMid`,
   through Ktor's `getNative()` on desktop and Android, none on iOS yet). Ktor exposes no stream ids or
   transceivers, and webrtc-java no receiver streams, so the SDP is the one place the role survives; announcing
   the mid in presence would add a wire field for the same lookup. The two-node audio test checks both sides read
   `mic`. **The sender must not reuse a transceiver either:** the `a=msid` track id is the `RtpSender`'s id, and
   `addTrack` reuses a transceiver libwebrtc created while answering the peer's offer, whose sender was created
   with a random id (`rtc::CreateRandomUuid`). The first sender of a role therefore goes on a transceiver of its
   own (`addTransceiver`; `addTrackOnOwnTransceiver` in the transport), which takes the track's id as the sender
   id. Without that, a peer that answers our video and then publishes its own sends a random id and its video is
   dropped (`MediaTrackIntegrationTest.attachTrack_firstVideoAfterPeerVideo_keepsTheSendersOwnId`).
2. **Desktop details to verify on webrtc-java 1.0.2 (plan 3.14, 3.16):** a codec preference reaching the
   negotiated SDP, what `VideoDesktopSource` reports as content, live frame-rate and size changes, hardware encoder
   choice and fallback. Of our 0.16 workarounds, the lock around a pushed audio source's sinks went (1.0.2 guards
   them); the guard against disposing a track a sender still holds stays (1.0.2 still refuses it).
3. **Mic test on a machine without a network interface** (§12.4.9).
4. **Encoder tuning:** TODO [AV tuning] (§9), plan 3.16.
5. **TODO [iOS screen share]:** stubbed for now; iOS work is far off. It uses a pushed source (§8.4); a ReplayKit
   broadcast extension runs in its own process with a ~50 MB memory cap, so its frames either cross IPC into the
   app or the extension runs its own peer connection.
6. **Per-user volume: decided.** webrtc-java 1.0.2 exposes libwebrtc's per-stream gain (`AudioTrack.setVolume`);
   Android and iOS have it too. Plan 3.14.
7. **Android's transceiver list: decided.** `PeerConnection.getTransceivers()` (and `getSenders()`,
   `getReceivers()`) in the Android library disposes every wrapper it returned before, the transceiver and sender
   `addTransceiver` returned included, so the transport's held sender would throw on its next `replaceTrack` (a
   microphone reopened, a second call on the same link). `receiverMid` and the codec order read the list through
   the private `nativeGetTransceivers` instead (`transport/webrtc/backend/Transceivers.kt`, reflection), whose fresh
   wrappers they dispose after use; nothing else may call those getters. A device test checks the sender survives.

## 14. Order of work

The AV steps, after the refactors and WebRTC health, are phase 3 of [`plan.md`](../../history/av/plan.md), in small steps that
each leave the app working: SIGNAL over WebRTC, the call wire types, presence, the call log, the call GUI without
media, the `media` skeleton, the statistics parser, the first media test (a track from `MediaNative`'s factory
reaching a second peer with its own id), audio, the mic test, camera, screen share and its sound; then webrtc-java
1.0.2 with per-user volume, the stream viewer, encoder tuning and voice activity.
