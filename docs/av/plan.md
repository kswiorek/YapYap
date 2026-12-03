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

1. **SIGNAL over open WebRTC links** (design §6.3).
2. **Presence** (design §4–§5): `CallPresence` codec and observability profile, `CallCarrier`
   fan-out/inbound/snapshot, `CallService` with ringing and the single-device rule.
3. **`media` package on desktop** (design §7): `Platform.webRtcEngine()` becomes `Platform.media()`, which owns
   the engine. First test: a pushed video source reaching a second peer, which proves `media` builds tracks on the
   engine's own native factory. The statistics parser ([`../webrtc-health.md`](../webrtc-health.md) §3) comes
   with it.
4. **Audio**: `CallAudioDevice`, local and remote audio tracks by id, GUI call bar and ringing UI, voice channel
   view.
5. **Camera, then screen share**, with watch-to-subscribe and sender caps.
6. **Later**: mobile `media`, encoded input and hardware encoding, TURN on relay nodes, SFU, call log, stage
   channels.

Tests across phase 3: codec round-trips, presence expiry/authorization/multi-device, a fake `Media` for common
tests, an opt-in two-peer media integration test. Docs with the implementation: the guide (§2 router services and
the `media` service, §3 dependency row, §6 SYSTEM kinds, §8 status), `gui-api.md`, `ArchitectureTest`,
`PublicApiSurfaceTest`, `GuiApiBoundaryTest`.
