# AV streams — implementation plan

Status: rough plan (2026-12-03); phase 1 and the phase 2 rewrite implemented on `webrtc-rewrite` (2026-12-03),
pending the manual desktop large-file run; WebRTC health implemented. How the codebase gets from today to the AV
design in [`design.md`](design.md).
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
- **WebRTC health**, once the rewrite is in ([`../webrtc-health.md`](../webrtc-health.md)): it concerns WebRTC
  itself, not AV, and is done before the AV work starts, which depends on it.
    1. **Session repair** (done): broken sessions are forgotten so they reopen; a lasting disconnect or a network
       change (`NetworkMonitor` now reaches the WebRTC backend) restarts ICE on live sessions, keeping their
       channels.
    2. **Reachability** (done): the local probe, the router's reach value and `webRtcLinkKeeper.ready`, the public
       status, failure backoff per peer.

## Phase 3 — AV

The design in [`design.md`](design.md), in this order; tests land with each step.

1. **SIGNAL over open WebRTC links** (design §7.3).
2. **Presence and the call log** (design §4–§6): settle the call API (design §12.1); `CallPresence` codec (with
   `watching`) and observability profile, `CallCarrier` fan-out/inbound/snapshot, `CallService` with
   ringing and the single-device rule; the `Call` DAG node (`Joined(first)`/`Left(last)`) written in every room.
3. **`media` package on desktop** (design §8): `Platform.webRtcEngine()` becomes `Platform.mediaNative()`, which
   owns the factory, the audio device module and the engine for the node's lifetime; the backend borrows the
   engine. Common `DefaultMedia` and the transport's `MediaTracks` port. First test: a track from `MediaNative`'s
   factory reaching a second peer with its own id (`camera`/`screen`), which proves the shared factory and the
   track ids. The statistics parser ([`../webrtc-health.md`](../webrtc-health.md) §3) comes with it.
4. **Audio**: native audio device module, local and remote audio tracks by id, per-user volume, speaking
   indicator, GUI call bar and ringing UI, call log rendering, voice channel view.
5. **Camera, then screen share**, with subscription from `watching` and the GUI renderers.
6. **Later**: TODO [AV tuning] (codecs, content hint, degradation, `maxBitrate`), the pushed video source with
   Tablet capture, mobile `media`, TODO [iOS screen share], encoded input and hardware encoding, TURN on relay
   nodes, SFU, stage channels.

Tests across phase 3: codec round-trips (`CallPresence`, `Call`), presence expiry/authorization/multi-device,
call-log reading (started/ended, crashed and missing nodes, missed call), a fake `MediaNative` for
`DefaultMedia`, an opt-in two-peer media integration test. Docs with the implementation: the guide (§2 router services
and
the `media` service, §3 dependency row, §6 SYSTEM kinds, §8 status), `gui-api.md`, `ArchitectureTest`,
`PublicApiSurfaceTest`, `GuiApiBoundaryTest`.
