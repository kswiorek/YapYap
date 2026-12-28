## Transport

The Tor and WebRTC transports. This file derives from docs/modules/transport.md (the authoritative transport design document)
and docs/modules/router.md.

### One SessionTransport contract; sends use only open sessions

Both session transports implement one contract (`SessionTransport<K>` in transport/session): per-remote `sessionStates`
where CONNECTED holds iff `hasSession`, plus idempotent, asynchronous `openSession`/`closeSession` (WebRTC keys sessions
by device id, Tor by onion endpoint). Connections are kept open in the background and sends only use connections that
are already open; with no link, outbox entries wait (deferred without counting an attempt).

Sources: docs (transport.md; guide.md §2) · confidence 88.
Evidence:

- transport.md (Sessions): "Both session transports implement one contract (`SessionTransport<K>` in
  `transport/session`): per-remote `sessionStates` where `CONNECTED` holds iff `hasSession`, plus idempotent,
  asynchronous `openSession`/`closeSession`."
- transport.md: "So connections are kept open in the background, and sends only use connections that are already open."
- guide.md §2 (Transports): "Implement `SessionTransport<K>`: per-remote session states, idempotent open/close, send on
  an open session."

### Links are never closed by a keeper; pings only to linked peers

`LinkKeeper` keeps links open to a target set but never closes them: each transport owns its sessions' lifetime. Pings
go only to linked peers; a successful link open pings the peer, exchanging frontiers on connect; a failed open counts as
an unanswered probe for availability scoring. The WebRTC transport never talks to Tor itself — signaling goes over Tor
via the router's protected envelopes.

Sources: docs (transport.md) · confidence 87.
Evidence:

- transport.md (Sessions): "Links are never closed by a keeper: each transport owns its sessions' lifetime."
- transport.md: "Pings go only to linked peers. A successful link open pings the peer, which exchanges frontiers on
  connect. A failed open counts as an unanswered probe for availability scoring."
- transport.md (WebRTC): "Signaling goes over Tor: the transport emits outgoing signals and accepts incoming ones; the
  router protects them and carries them as envelopes. The WebRTC transport never talks to Tor itself."

### Backend is the single writer of session state; observers subscribed in start ()

The WebRTC backend is the single writer of session state, so subscribers may treat replayed states as ground truth.
Observers bound to a backend instance are subscribed in `start()` and removed in `stop()` — never registered in the
builder (kmp-tor returns the same runtime per data directory for the life of the process).

Sources: docs (transport.md) · confidence 87.
Evidence:

- transport.md (WebRTC): "the backend is the single writer of state, so subscribers may treat replayed states as ground
  truth."
- transport.md (Backend lifecycle and health): "kmp-tor returns the same runtime per data directory for the life of the
  process, so observers bound to a backend instance are subscribed in `start()` and removed in `stop()`, never
  registered in the builder."

### Never dial an unpublished onion; publish localTorEndpoint once

Callers must not dial an onion (including their own) before it is published — Tor caches a failed descriptor lookup and
holds or refuses the stream for minutes. The transport publishes its own onion endpoint as `localTorEndpoint` (null
before start, cleared on stop); the router's `Presence.localTorEndpoint()` reads it there instead of caching a second
copy (`DefaultRouter` likewise reads from `TorTransport.localTorEndpoint` and caches no copy). No Tor recovery step
touches the onion key.

Sources: docs (transport.md; router.md) · confidence 87.
Evidence:

- transport.md (Backend lifecycle and health): "Callers must not dial an onion (including their own) before it is
  published: Tor caches a failed descriptor lookup and holds or refuses the stream for minutes."
- transport.md: "The transport publishes its own onion endpoint as `localTorEndpoint` (null before `start`, cleared on
  `stop`); the router's `Presence.localTorEndpoint()` reads it there instead of caching a second copy."
- transport.md (Recovery): "No step touches the onion key." / router.md: "read the Tor endpoint from
  `TorTransport.localTorEndpoint`; it caches no copy."

### On Android, read a connection's transceivers only through `withTransceivers`

On Android never call `PeerConnection.getTransceivers()`, `getSenders()` or `getReceivers()` directly:
stream-webrtc-android first disposes every wrapper such a call handed out before, the transceiver and sender
`addTransceiver` returned included, so a sender the transport holds throws "RtpSender has been disposed" at its next
`replaceTrack` (a deafen, a reopened microphone, the next call on the link). Read them inside
`withTransceivers(connection) { … }` (`transport/webrtc/backend/Transceivers.kt` in `androidMain`), which reads fresh
wrappers through the library's private `nativeGetTransceivers` and disposes only those after the block; nothing read in
the block is kept beyond it. This governs every Android actual of the WebRTC backend that looks at a connection's
transceivers, such as finding a received track's mid or ordering a sender's codecs.

Sources: code, device test · confidence 90.
Evidence:

- `SenderTrackId.android.kt` (`receiverMid`) and `SenderTuning.android.kt` (codec order) read through
  `withTransceivers`; before, the first received track disposed the held microphone sender.
- `AndroidTransceiversTest` (core `androidDeviceTest`): the sender stays usable after `receiverMid`.
- docs/modules/av/design.md §13 (Android's transceiver list).

```kotlin
withTransceivers(connection.getNative()) { transceivers ->
    transceivers.firstOrNull { it.receiver?.track()?.id() == trackId }?.mid
}
```

### Give viewers with different limits a video source each

Never send one video source to viewers who are held to different sizes or frame rates: give each distinct limit a source
of its own, fed the same frames (`MediaNative.limitedTrack`, asked for through `CallMedia.limited`). libwebrtc hands every
sender's limits to the source, which turns itself down to the most limited one, so a viewer held to 360p at 5 fps takes
everybody else's picture down too. Limiting the sender alone (`maxFramerate`, `scaleResolutionDownTo`) is right only when
the source has no other viewer. This governs anything that makes one viewer's video smaller or slower than another's.

Sources: code, live test · confidence 95.
Evidence:

- `VideoSenderTuningIntegrationTest.attachTrack_limitedViewer_shrinksOnlyTheirPicture`: with one shared source the
  unlimited viewer got the limited one's 160 pixels at 5 fps; with a source each they keep the whole picture.
- `DefaultMedia.limited`, `JvmMediaNative.limitedTrack`, `AndroidVideo.limited`, `IosMediaNative.limitedTrack`.
- docs/modules/av/design.md §9 (how a viewer gets less than others).
