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

- **Open gap: a peer that restarts within the grace** (found 2026-12-14 in the mobile plan's Phase 7 checks, not
  fixed). The Android app was reinstalled while its session with a desktop was up. Five seconds later the desktop,
  still DISCONNECTED, restarted ICE and sent the renegotiation offer over Tor; the new process had come online
  meanwhile and answered it as a fresh session. The desktop took that answer as its ICE restart's and kept the
  session CONNECTED with its old channels, while the phone's side never opened (it gave up after 98 s). The desktop
  then wrote envelopes into that link and nothing reached the phone: a message and a ping reply from the desktop
  went nowhere, while the phone's own sends over Tor arrived. The link stayed so for seven minutes, until the phone's
  process was stopped; the desktop's session then failed and the next one worked. A desktop that restarts fast hits
  the same. A fix needs the answerer to tell a renegotiation from a new session (an offer that names the
  session it renegotiates, answered with a refusal by a peer that does not have it, so the offerer tears down and
  opens afresh), or the offerer to treat an answer from a changed DTLS identity as a new peer. Either is a change
  to the signal; the owner put the fix on the backlog (2026-12-14, the roadmap's technical debt).
  A second shape of it (mobile plan Phase 8 checks, 2026-12-14): the reinstalled phone offered a fresh session
  before the desktop's ICE restart, the desktop applied that offer to its old session and failed it ("the order of
  m-lines in subsequent offer doesn't match"), so the phone's offer was never answered; the phone, the impolite side
  of the glare, ignored the desktop's offers meanwhile, and after that neither backend sent another offer: both
  routers' link opens failed on backoff (30 s up to 4.5 min) for the nine minutes watched. The fix above covers it
  too, as long as a failed answer also tells the offerer to start afresh. Phase 9's soak hit the first shape when
  Android killed the app's process (the service came back in 2 s): the desktop's message waited 11 minutes, until
  the desktop restarted.
- **Open gap: an offer that is lost is never answered, and nothing gives up on it** (found 2026-12-14 in the mobile
  plan's Phase 9 soak, not fixed; no restart needed). An offer goes over Tor once, with no retry
  (`WebRtcSignaler`), and its comment counts on "the session attempt fails and the opener retries". But no session
  fails for want of an answer: it stays NEGOTIATING. The link keeper's open times out, the session stays in the
  backend, and every later `openSession` returns at once because the peer already has a session. In a glare the
  impolite side, waiting on its lost offer, also ignores every offer the peer sends. Seen three ways, each lasting
  until a node restarted:
  - *Network switch* (phone Wi-Fi → cellular): both sides restarted ICE. The desktop's offer went into a Tor link
    that had died with the phone's old network. The desktop, impolite, ignored the phone's offer and went on
    writing into its half-open link. A message from the desktop waited 22 minutes.
  - *Airplane mode*: the desktop, its session failed, opened a fresh one while the phone was offline, and the
    offer was lost. When the phone came back online the desktop ignored the phone's offer. The text still went
    over Tor, but a 60 MB file waited 25 minutes for a direct link.
  - *Start*: a restarted desktop sent its first offer three seconds before its Tor link to the phone was up, and
    the offer was dropped.
  A fix: the backend fails a session whose offer (first or renegotiation) has had no answer within a timeout, so
  the keeper's next open builds a fresh session with a fresh offer, as the signaler's comment assumes. The
  timeout also ends a glare stuck on a dead offer. A cellular switch and airplane mode can happen many times a
  day on a phone, so this gap matters more there than the restart one. The owner put the fix on the backlog
  (2026-12-14, the roadmap's technical debt).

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
