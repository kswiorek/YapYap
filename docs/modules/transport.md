# Transport & links

How devices hold connections to each other and how bytes cross Tor and WebRTC. The layer rules (what the transport may
and may not know) are in [`guide.md`](../guide.md); this file covers how it works.

## Sessions (links)

Tor delivers over long-lived streams, not one connection per packet. Tor runs many streams concurrently, but
setting one up to an onion takes seconds, and to an offline peer it can hang for minutes. So connections are
kept open in the background, and sends only use connections that are already open.

- Both session transports implement one contract (`SessionTransport<K>` in `transport/session`): per-remote
  `sessionStates` where `CONNECTED` holds iff `hasSession`, plus idempotent, asynchronous
  `openSession`/`closeSession`. WebRTC keys sessions by device id, Tor by onion endpoint.
- The router sees them per device through `PeerLinks` (`routing/link`); Tor's endpoint-keyed sessions are
  re-keyed by device id in `TorPeerSessions`, which owns the endpoint bindings (resolved from the routes
  table, or proven by authenticated traffic) and is also where sends resolve a device's endpoint. Transport choice
  (`OutboundPolicy`)
  takes the most preferred open link (`RouterConfig.linkPreference`: WebRTC, then Tor). A link in doubt
  (`SessionTransport.isInDoubt`: WebRTC lost its connection, which shows 5–7 s after the peer is gone and some 15 s
  before the session fails) is passed over while another is open. Among the rest each retry takes the next one in turn,
  since nothing confirmed what the last one was given. With no link, outbox
  entries wait (deferred without counting an attempt) and relay deposits plus the pull path cover delivery;
  system traffic has Tor dial a stream on demand. Any link coming up wakes the peer's outbox entries, also one
  that replaces a link still looking open (`SessionStatus.connection`; the peer started again without a goodbye).
- Relays (store-and-forward copies of a message, so delivery doesn't need sender and recipient online at the
  same time) are used only when the direct path looks doubtful: no open link when the message is sent or when
  it comes due, no ACK within `relayBackupAfter` of a send over a link, a retry, or the router stopping with the
  message unconfirmed (a dead link can look open for minutes). Each outbox entry records
  its backup state (`relay_backup`), so copies are made at most once, across restarts too; with no relay to use
  the backup stays owed. A peer just met counts with a neutral reliability until it is measured. While a link
  delivers, relays carry nothing.
- `LinkKeeper` keeps links open to a target set over any session transport, with per-peer exponential
  backoff, capped concurrent opens, prompt reopen when a link drops, and a readiness gate. The router runs two:
  one for Tor (all active peers, those seen last first since only `torLinkMaxConcurrentOpens` are dialed at once;
  gated on `TorHealth.Ready`) and one for WebRTC (only peers that sent us
  traffic within the freshness window — sure-online and expected traffic; its opens cost Tor signaling
  round-trips and ICE). A caller that explicitly needs a WebRTC link (a large fetch, a call) uses
  `LinkKeeper.await`, which bypasses the target set and backoff for that peer. Links are never closed by a
  keeper: each transport owns its sessions' lifetime. When Tor reaches our own onion again (`publishState` turns
  PUBLISHED, after a start, a network change or a wake-up), both keepers forget earlier failures, also of opens still
  under way: `TorHealth` stays `Ready` through a sleep, so the readiness gate alone would leave every peer to its backoff.
- Pings go only to linked peers. A successful link open pings the peer, which exchanges frontiers on connect.
  A failed open counts as an unanswered probe for availability scoring.

## Tor

### Wire

- A connection starts with a magic int. Every connection we dial to a peer is a stream (`TOR_STREAM_MAGIC`):
  a hello naming the dialer's endpoint, then records (`ACCEPT`, `DATA`, `KEEPALIVE`; unknown types are
  skipped). The self-reachability probe (`TOR_PROBE_MAGIC`) is a connection to our own onion whose nonce our
  listener echoes back. One-shot frames (`TOR_TRANSPORT_FRAME_MAGIC`: one frame, then close) are no longer
  sent but still accepted from older builds; receiving them can be dropped once no such builds remain. Older
  builds can't accept streams, so to them mixed-version devices rely on relays and the pull path.
- An accepted connection that breaks off early or starts with something unknown is logged and closed, and the
  listener goes on: a network change on either side cuts connections at any point (`handleTorConnection`).

### Streams

- A send with no session dials a stream on demand (bootstrap targets, system traffic to an unlinked peer). A stream
  the peer opens meanwhile carries it as soon as it is adopted; the dial goes on by itself.
  Streams nobody asked to keep — dialed on demand, or inbound and not adopted — are transient: they close after
  `transientLinkIdleTimeout` without envelopes. Unadopted inbound streams have their own cap (`maxUnadoptedInbound`).
- A stream we dialed is a session once the far end's app sends `ACCEPT`. A stream someone else dialed only
  carries replies (ACK/NACK go back on the stream the packet arrived on) until the router adopts it. It adopts
  a stream once an authenticated ping from the claimed device arrives on it: pings are never relayed, so this
  proves who dialed. When both sides dial each other, the side with the higher onion closes its own dialed
  stream after adopting the other. The other side keeps its own, unless that stream brought nothing since the far end
  dialed: the far end may have started again, so sends take the new stream until the old one answers an `ECHO`.
- Idle streams exchange keepalives, and a stream with nothing received for `sessionIdleTimeout` is closed:
  Tor gives no timely signal when the far end disappears. A stream carrying our envelopes is held to the much
  shorter `sessionResponseTimeout`: each burst of envelopes ends with an `ECHO` record the far end answers at
  once, so a peer that vanished is noticed within seconds of sending to it.

### Backend lifecycle and health

- `TorBackend.start()` returns once the daemon's SOCKS listener is up and the onion is added; it does not wait
  for bootstrap. Bootstrap progress, Tor's own stall reason (`STATUS_CLIENT` `REASON`/`HOSTADDR`) and network
  liveness are reported through `TorBackend.health` (`TorHealth`). Callers must not dial an onion (including
  their own) before it is published: Tor caches a failed descriptor lookup and holds or refuses the stream for
  minutes. kmp-tor returns the same runtime per data directory for the life of the process, so observers bound
  to a backend instance are subscribed when the daemon is launched and removed in `stop()`, never registered in the
  builder.
- `TorBackend.startAhead()` begins that launch in the background, and `start()` then waits for the rest of it. The vault
  calls it before it opens the database ([`startup.md`](startup.md)). It does nothing on a device without an onion key:
  that one has never run a node. A peer that dials in before `start()` returns waits in the listener's backlog. A network
  change since the launch refreshes Tor as soon as `start()` watches the network. A boot that ends without a node
  (setup, reset, a failure) calls `stop()`.
- Network changes reach Tor from a process-wide `NetworkMonitor`. Every platform runs `PollingNetworkMonitor`: it
- `publishState` turns PUBLISHED on the first proof that our onion can be reached (`awaitReachabilityProof`): a
  self-probe that gets its answer, or a stream a peer opens to us while the probe runs. The probe shares this Tor's
  client state and can hang for its full `probeTimeout` (2 min) while peers get through; "Warming up" would stay on
  screen that long. A peer's stream took the same way in, so it proves as much. Streams from before a restart or network
  change don't count. Links we open prove nothing about our address, and after a start they are nearly always the only
  ones: contacts who are linked have no reason to dial. So `LocalTransportStatus.WarmingUp` says whether any link is
  open, and the app shows its notice only without one; inviting somebody still waits for PUBLISHED.
- Network changes reach Tor from a process-wide `NetworkMonitor`. Both platforms run `PollingNetworkMonitor`: it
  reads the usable networks' keys every 2 s (an interface and its IPv4 address or IPv6 /64), settles a change over
  two polls, and reports a wake-up when its sleep clock jumps by more than 30 s. The desktop's `JvmNetworkMonitor`
  reads the keys from the interfaces, with the wall clock; Android's `AndroidNetworkMonitor` reads the default
  network's link addresses as `ConnectivityManager`'s default-network callback leaves them, with
  `SystemClock.elapsedRealtime` (which counts deep sleep, so a Doze gap shows); `IosNetworkMonitor` reads the interfaces (`getifaddrs`), with a
  monotonic clock that counts sleep. They reach Tor two ways. Online/offline goes through kmp-tor's `NetworkObserver`
  (`TorNetworkObserver`, process-wide) as `DisableNetwork`. A switch or wake-up keeps the device online, so
  `KmpTorBackend` cycles `DisableNetwork` itself, drops cached onion lookups and re-verifies publication.
  Setting `DisableNetwork` closes Tor's SOCKS listener and re-enabling reopens it on a new port; the backend
  re-reads the port (`GETINFO net/listeners/socks`) when a local SOCKS connect fails, and a dial waits, within its
  budget, while there is none.
- A computer that wakes up counts as online before its Wi-Fi carries anything, and a refresh made then is wasted: Tor
  retries only after its own backoff. Until Tor connects to a relay after a refresh (`ORCONN … CONNECTED`), the backend
  repeats it every `networkRefreshRetryDelay` (15 s), up to `networkRefreshRetries` (12) times
  (`refreshUntilWorking`). The first relay connection comes early in the bootstrap, so a Tor that is starting up is left
  alone.
- The transport publishes its own onion endpoint as `localTorEndpoint` (null before `start`, cleared on
  `stop`); the router's `Presence.localTorEndpoint()` reads it there instead of caching a second copy.
- Status path to the GUI: `TorHealth` (incl. `NoNetwork` from the monitor), `TorPublishState` and the current
  `TorRecoveryStep` go from the transport to the router, which folds them into one `Presence.localTransportStatus`
  (`LocalTransportStatus`, in `routing/router/LocalTransportStatus.kt`: precedence, recovery steps, and which bootstrap
  `REASON` codes mean "relays unreachable"). It is the public type itself: the orchestrator and the GUI use it as is, no
  mapping. Tor types stop at the router. Tor's stall reason travels as problem detail, never as
  headline.

### Recovery

- A daemon that quits while it comes up is launched again (`startAttempts`, 2 in all) before the start fails, and
  the last `startTranscriptLines` messages exchanged with it are logged with "Tor failed to come up" at WARN: kmp-tor
  launches Tor with its output discarded, so nothing else says why it quit.
- `TorSupervisor` (inside `KmpTorBackend`) recovers a Tor that is stuck while the network is fine: no bootstrap
  progress for `bootstrapStallTimeout` (2 min; Tor can stall silently and also recovers from many stalls on its
  own), or publication DEGRADED. It escalates one `TorRecoveryStep` per incident — cycle DisableNetwork, restart
  the daemon, restart with a purged directory cache (`tor/cache/cached-*`), restart with reset guard state
  (`tor/work/data/state`, at most once per `guardResetMinInterval`, recorded in `tor/guard_reset_at`) — and
  starts over once Tor is up and published. Past the ladder it keeps restarting with a backed-off stall
  timeout. While healthy it silently re-proves reachability every `reachabilityRecheckInterval`. No step
  touches the onion key. The current step reaches the GUI as `LocalTransportStatus.Recovering`.
- Stale onion lookups: Tor remembers "descriptor not found" for minutes, and a directory relay that never
  answers holds a stream for Tor's full two-minute SOCKS timeout. The backend tracks unanswered `HS_DESC`
  fetches per onion (`DescriptorFetchTracker`) and ends a send attempt or self-probe stuck on one for
  `descriptorFetchStallTimeout` (20 s). SOCKS code 4 surfaces as `TorException.OnionNotFound`, a dial
  that ran out its budget as `DialTimedOut`: after a peer changes network Tor still tries the relays of its old
  descriptor. When a dial fails either way (`lookupMayBeStale`) for a peer the availability registry says is online, the
  router's `StaleLookups` asks `TorTransport.refreshOnionLookups()` to drop the cached lookup and the dial is repeated
  after `onionRefreshRetryDelay`. Once per sign of life from that peer: one that just vanished fails the same way.
  NEWNYM is global (it also discards warm circuits to every other peer), so refreshes requested from outside
  the backend's own recovery are throttled (`onionLookupRefreshMinInterval`, 30 s).

## WebRTC

- `DefaultWebRtcBackend` is one common backend on the Ktor WebRTC client (`ktor-client-webrtc`): offer/answer,
  trickle ICE and data channels through Ktor's common API, so Ktor types stop inside it. It never builds its
  engine and never closes it: it borrows the engine of the node's media stack (`MediaNative`, a `Platform`
  primitive; on the JVM `JvmMediaNative`, Ktor's JVM engine on a webrtc-java factory it owns, opening no audio or
  video device yet), which lives as long as the node and is closed after the router stops. `stop` closes only the
  backend's own connections.
- One peer connection per device carries the envelope channel and the per-fetch file channels. Perfect
  negotiation: the device with the larger id is polite and rolls back its own offer on glare; the impolite one,
  ignoring the polite one's offer, sends its own again, so a glare whose impolite offer was lost still settles.
  A remote offer on a live session renegotiates it: an open envelope channel survives the rollback, the session
  stays `CONNECTED`, and its file channels are untouched.
- Each side names each of its sessions with a `WebRtcSessionId` (a UUIDv7, so a device's ids order by time), and
  every signal carries its sender's session id and the peer session it is meant for (none on a session's first
  offer and its candidates). A session pairs with the first peer session whose SDP it applies. An offer for a
  session the receiver doesn't have, or one it cannot apply, gets a `REFUSAL`, which fails the offerer's session
  at once; a first offer from a newer peer session replaces the session paired with an older one (the peer
  restarted); other signals for a session the receiver doesn't have are dropped. The sender drops them too: the
  router sends a signal only if `WebRtcTransport.isCurrent` still holds when its turn comes, since a
  peer's signals leave one at a time and one can wait behind another's Tor dial ([`webrtc-health.md`](webrtc-health.md) §1).
- Ktor reports a channel the remote opened only by its `Open` event, so an `Open` for a channel the backend
  does not hold is an inbound one. Each channel's messages wait in Ktor's unbounded receive buffer (never
  dropped) and one reader per channel takes them in order; file channels feed `FileChannelInbox`, which emits
  a channel's `Removed` only after its last received frame.
- Native objects: a Ktor channel or connection reads its native object on every getter, and closing one frees
  it. So every native call on a session's channels and connection runs under the session's lock (sends
  included); a channel closed while its session lives is only shut (`closeTransport`) and freed under the lock
  once its `Closed` event arrived; the event handler reads only the label and open state the session cached;
  and a session is freed only after its collectors stopped. A channel created on a connection whose transport
  is up is open inside the create call (no `Open` event follows), so the backend reads its state once there.
- ICE candidates sent with a peer session's first offer that no session has paired with yet (they overtook the
  offer, or came in a glare) are kept by that peer session's id for `earlyIceWindow` (30 s, at most
  `earlyIceMaxPerPeer` = 32 per peer) and applied by the session that pairs with it, never by another.
- Engine limits to keep in mind: the JVM engine has no `DataChannelEvent.Error` (a failed send throws) and no
  ICE candidate pool. Every data channel, envelope and file alike, is reliable (`reliableChannel()`: ordered, no
  retransmit or lifetime limit), as the protocol assumes; its largest message is `WEBRTC_MAX_PAYLOAD_BYTES`, and a
  Tor stream's largest record `TOR_MAX_PAYLOAD_BYTES` (protocol constants, not config).
- Signaling: the transport emits outgoing signals and accepts incoming ones; the router protects them and
  carries them as envelopes. Each outgoing signal says whether its own session can carry it (`overSession`):
  true when the envelope channel is open, the connection is `CONNECTED` and no ICE restart is in flight. The
  router then sends it on that envelope channel, otherwise (a new session, a failed direct send) over Tor, so
  renegotiating a live session never waits for a Tor round trip. An ICE restart, ours or the remote's (seen as
  an offer with new ICE credentials), keeps the session's signals on Tor until its envelope channel receives a
  frame again: the old path may be dead. The WebRTC transport never talks to Tor itself.
- Session state contract: the shared `SessionTransport` one (`CONNECTED` iff the envelope data channel is
  open); the backend is the single writer of state, so subscribers may treat replayed states as ground truth.
  `LinkKeeper.await` is event-driven on this stream (with a slow re-open safety net for
  silently lost signaling).
- Health: a broken session is forgotten so it reopens fresh; a lasting disconnect or a network change
  (`NetworkMonitor`) restarts ICE on live sessions, keeping their channels; a session whose offer has no answer within
  `answerTimeout` (40 s), or is refused, fails, so the next open sends a fresh one. A reachability probe (a throwaway
  connection that only gathers candidates) reports which candidate kinds this network yields
  (`WebRtcTransport.reachability`), on start, on network changes and every 10 min; the router folds it into
  `DirectLinkStatus`. `WebRtcStatsParser` reads the engine's statistics; nothing polls them yet. See
  [`webrtc-health.md`](webrtc-health.md).
- Media ([`av/design.md`](av/design.md) §7.3, §8.1) rides the same connection. The backend never holds a track
  itself: it asks its `MediaTracks` port (implemented by the media service) for a local track by `LocalSourceId`
  and sends it with `attachTrack` (the first attach adds a sender and renegotiates; `detachTrack` pauses the
  sender with `replaceTrack(null)`, and a later attach resumes it without renegotiating). Every track a peer
  sends is handed to the port, which names it with a `RemoteStreamId`, and reported upward as
  `WebRtcRemoteStreamEvent` with that id, its kind and the sender's own track id. A removed track, and every
  stream of a closing session, is ended at the port before the connection (which frees the native track) is
  closed. The transport passes `attachTrack`, `detachTrack` and `remoteStreamEvents` through; the router's
  `CallMediaRouter` drives them for calls.
- Out-of-order signals: signals ride Tor or the session's channel, so an offer the remote rolled back (the polite
  side of a glare) can arrive after the exchange that replaced it, and an answer to a local offer rolled back on
  the polite side can arrive after its replacement offer. A stale offer (same SDP session id, version not newer
  than the applied remote description) and a stale answer (its `m=` kinds and `a=mid`s do not match the current
  local offer) are ignored instead of failing the session.

## Testing

- Integration tests include a live loopback Tor test, a local two-peer WebRTC test and a live Tor + WebRTC
  test (opt-in via `-PintegrationTests=true`). The WebRTC ones are common tests: each target supplies its
  engine (`testWebRtcEngine()`), so far only the JVM.
- Some live/native WebRTC tests can be flaky with thread-attach warnings from the native WebRTC library.
