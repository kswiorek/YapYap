# WebRTC health

Status: steps 1 and 2 implemented (2026-12-03); statistics come with the AV work. Calls make WebRTC health
user-visible, but it is a transport and router concern of its own: it was moved out of the AV design ([
`av/design.md`](av/design.md)), which relies on it.

Everything here is common code on Ktor's common API: ICE restart, the connection and ICE state flows, the
`iceCandidates` flow and statistics.

## 1. Session repair (done)

In `DefaultWebRtcBackend`, the single writer of WebRTC session state:

- **A broken session is forgotten.** A connection that enters FAILED or CLOSED, or loses its envelope channel,
  is torn down and removed, and reported as `Failed`/`Closed`. The next `openSession` (the link keeper re-opens a
  dropped link at once, unless it is flapping: see the flap backoff in §2) builds a fresh connection. Before this, the
  dead session stayed in the map and
  `openSession` returned early for it, so a link lost to a network change never came back until a restart. Link
  keepers still never close links: the backend ends its own sessions.
- **A disconnect gets a grace, then an ICE restart.** A connection that stays DISCONNECTED for
  `WebRtcBackendConfig.disconnectedGrace` (5 s) gets `restartIce()`; reconnecting within the grace cancels it.
- **A network change restarts ICE on every live session.** The backend takes the platform's `NetworkMonitor`
  (the same one the Tor backend uses). Each new generation that is not OFFLINE (online again, switched, woke
  from sleep) restarts ICE; going offline does nothing, since there is no network to restart over.
- An ICE restart is a renegotiation of the live session (new ICE credentials in the next offer, signaled over
  Tor, glare settled by perfect negotiation): the session stays `CONNECTED` and its envelope and file channels
  survive, so a file fetch running across a Wi-Fi change keeps going. If the restart does not recover the
  connection, it fails and the first rule takes over.
- Tests (opt-in, two real peers): a network switch renegotiates with a fresh ufrag while the session stays
  `CONNECTED` and a file channel opened before carries frames after; a session the remote closed reopens as a
  fresh connection.

## 2. Reachability (done)

Before this, the WebRTC link keeper's `ready` was Tor's, and nothing told the user that direct links were
impossible on their network.

- **Local reachability probe** (transport, `probeReachability`): a throwaway peer connection with a probe data
  channel gathers its candidates against the configured ICE servers for at most `reachabilityProbeTimeout`
  (10 s), and `classifyCandidates` reads them into facts (`WebRtcReachability`): host, server-reflexive,
  symmetric NAT, relay. A symmetric NAT shows as one local socket (the candidate's `raddr`/`rport` base) mapped
  to more than one public port: the stack drops a reflexive candidate equal to one it has, so a second mapping
  means two STUN servers saw different ports (this needs two STUN servers, as the defaults are). It runs on
  start, on every network change and every `reachabilityProbeInterval` (10 min), and the latest result is
  `WebRtcTransport.reachability` (null until the first probe ends).
- **Router reach value** (`DirectReach`, `Presence.directReach`): the best kind of link the probe allows. A
  stable public mapping is `DIRECT`; else a relay is `RELAYED_ONLY`; else a symmetric NAT or host-only is
  `DIRECT_RESTRICTED` (peers on the same network, or ones that are themselves open, still connect); no
  candidate at all is `UNAVAILABLE`; not probed yet is `UNKNOWN`.
- **Keeper readiness:** `webRtcLinkKeeper.ready = torReady && reach != UNAVAILABLE` (signaling rides Tor).
  `UNKNOWN` counts as ready: the probe only ever takes readiness away.
- **Public status:** the orchestrator lifts the reach value to `Orchestrator.directLinkStatus`
  (`DirectLinkStatus`: `UNKNOWN`, `DIRECT`, `RESTRICTED`, `RELAYED_ONLY`, `UNAVAILABLE`) beside
  `transportStatus`. While Tor is online the GUI's transport banner warns on `UNAVAILABLE` (large files wait,
  since they only travel over direct links) and notes `RESTRICTED`.
- **Flap backoff** (`LinkKeeper`, both transports): a link that drops after staying up for `stableLinkAfter`
  (60 s) is re-opened at once with its backoff cleared, as before; one that drops sooner counts as a failed
  open, so a flapping peer backs off instead of being re-opened every few seconds. Being connected clears
  failures only once the link has been up that long. Becoming ready and fresh evidence of the peer (a nudge
  with reset) still clear backoff.
- STUN servers: the defaults are Google's STUN servers in `WebRtcBackendConfig.iceServers`. The WebRTC config is not
  wired to the user settings yet, so its defaults apply until it is. TURN on relay nodes is future work.
- Tests: the candidate classifier and the reach fold (unit), the keeper's flap backoff, the status mapping,
  and an opt-in probe on this machine that finds its host candidates.

## 3. Statistics (with calls)

Periodic statistics per connection (selected candidate pair type, RTT, available bitrate, loss) feed quality
caps, a connection-quality indicator and logging. They arrive as untyped maps (`WebRtc.Stats.props`), so a
small common parser reads them; every non-web engine runs libwebrtc, so the field names should match across
platforms. Their main consumer is the media path, so they come with the AV work ([`av/plan.md`](av/plan.md)).

The parser is `transport/webrtc/stats/WebRtcStatsParser`: one snapshot into `WebRtcConnectionStats` (the selected
pair with its candidate types, RTT and available outgoing bitrate; inbound and outbound RTP with loss counters and
the receiver-reported fraction lost; local sources with their `audioLevel`). Counters are cumulative, so rates
come from comparing snapshots. Value types differ per field even on one engine (a counter may be a Long, an Int or
a BigInteger on the JVM), so every number is read as a `Number`; malformed values read as absent. The backend reads a
session's snapshot on demand (`stats(peer)`); the router's call media reads it about 4× a second while a call
carries media, for the audio levels behind the speaking indicator.
