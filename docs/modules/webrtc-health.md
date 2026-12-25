# WebRTC health

Status: steps 1 and 2 implemented (2026-12-03); an unanswered offer fails its session, and signals name their
session, since 2026-12-14 (mobile finish Phases A and B); statistics come with the AV work. Calls make WebRTC health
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
  connection, it fails and the first rule takes over; if its offer is never answered, the next rule fails it.
- **An offer with no answer fails its session.** An offer goes over Tor once, with no retry (`WebRtcSignaler`: "the
  session attempt fails and the opener retries"), and it or its answer can be lost: written into a Tor link that
  died with the peer's network, or dropped when a dial runs out of its budget. Setting a local offer (a session's
  first, or a renegotiation's such as an ICE restart) starts the session's answer watch, a child of the session's
  scope. An applied answer or a rollback (the polite side of a glare) stops it; the session's end cancels it. After
  `WebRtcBackendConfig.answerTimeout` (40 s) it fails the session, channels included, as the first rule does for
  FAILED, so the keeper's next open builds a fresh session with a fresh offer. This also ends a glare stuck on a dead
  offer, where the impolite side, waiting on its own lost offer, ignores every offer the peer sends. A file transfer
  on the failed session fails over as on any dropped session: the pull goes back to PENDING and resumes from its
  checkpoint (`docs/modules/file/design.md` §6.6). `wiring/ConfigInvariants` keeps the timeout below the router's
  `sessionAwaitTimeout` (45 s), so a keeper's open that times out finds its session already failed. Before this
  (found in the mobile plan's Phase 9 soak, fixed in `docs/modules/mobile/plan.md` Phase A, both 2026-12-14) such
  a session stayed NEGOTIATING, every later `openSession` returned at once for it, and the link stayed down until a
  node restarted: a message waited 22 minutes after a Wi-Fi → cellular switch, a 60 MB file 25 minutes after
  airplane mode.
  - *The value.* Offer → answer times from the logs of the mobile plan's Phase 7–9 runs: over a live Tor link
    0.1–5 s (about 20 offers; an ICE restart's 0.3 s); with a Tor dial or a cold-starting peer first 9.4, 14.6, 17.4
    and 22.8 s. Two outliers, 56 and 61 s, were each a node just started whose offer sat in its first Tor dial; such
    an offer now fails and is retried over the Tor that is up by then. 40 s is about 1.7 times the slowest other
    answer, under the 45 s cap.
  - *Late signals.* A signal can wait in a Tor dial for the dial's whole budget (`TorBackendConfig.sessionDialBudget`,
    60 s), longer than the timeout, so a failed session's signals may still arrive. Before mobile finish Phase B a
    late offer was answered by a session that failed by ICE (17 s in the soak below). Now every signal names its
    session (next rule): a late answer or candidate for a failed session is dropped on arrival, a late renegotiation
    offer is refused, and a late first offer from a session older than the paired one is ignored. Only a late first
    offer that finds no session at all still gets an answerer, whose answer the offerer drops; the offerer's next
    first offer, from a newer session, replaces it.
  - *Soak* (mobile finish Phase A, `yapyap_phone` against a desktop node over real Tor). *Wi-Fi → cellular:* the
    phone restarted ICE; the desktop's answer, 5 s later, went into its Tor link to the phone, which had died with the
    Wi-Fi. A message sent then was ACKed in 0.1 s over the direct link's old path. 40 s after its offer the phone's
    session failed and both sides opened afresh at once (the link had been up past `stableLinkAfter`). Those offers
    and the next ones were lost too: for 7.5 minutes the desktop's dials to the phone's onion each ran out their 60 s
    budget, its Tor keeping the descriptor from before the switch (it fetched a new one only then), and the phone's
    signals reached the desktop over streams the phone dialed, which carry no replies. Each unanswered session failed
    after 40 s. The link came back 5 min 25 s after the switch, 10 s after a stream from the phone became the
    desktop's Tor link. A message sent while no link of any kind was up took 59 s, over Tor. Back to Wi-Fi: the same,
    1 min 55 s. So after a network switch the direct link now waits only for Tor to carry signals both ways again,
    plus at most a timeout; the stale descriptor is Tor's own gap ([issue 8](https://github.com/kswiorek/YapYap/issues/8)). *Airplane mode, 40 s:*
    both sessions failed by ICE while offline; Tor's return to `Ready` cleared the keeper's backoff, and the direct
    link was back 25 s after the network. A 60 MB file sent then went over it in 12 s. *Desktop restart:* the phone's
    session closed and the phone offered at once into the stopped desktop. The restarted desktop's first offer reached
    the phone, which ignored it (the impolite side, waiting on its lost offer). Both sessions failed after 40 s, and
    the phone's retry 29 s later connected: 63 s from the desktop's first offer to the link.
- Tests (opt-in, two real peers): a network switch renegotiates with a fresh ufrag while the session stays
  `CONNECTED` and a file channel opened before carries frames after; a session the remote closed reopens as a
  fresh connection. With the answer watch: a first offer dropped fails its session after the timeout and the next
  open connects; an ICE restart's offer dropped fails the session, and a fresh one carries an envelope; a glare
  with both offers dropped recovers on both sides, and the sessions it then forms (one offer answered, the other
  rolled back) stay up past the timeout. With session ids (the next rule; a second backend for the same device
  stands in for a restarted process): a peer replaced mid-session refuses the old session's ICE restart, so the
  offerer fails at once and its next open connects, envelopes going both ways; the replaced peer's first offer
  replaces the old session, and the old side's ICE restart arriving after it changes nothing; an offer naming a
  session the receiver no longer has is refused while the receiver has another; a late first offer, from an older
  session or the paired one, leaves the live session up (the same connection); a glare whose impolite offer was
  lost connects on the offer sent again, well before the answer timeout; a late answer to a rolled-back offer
  arrives while its replacement offer's answer is in flight, is ignored, and the real answer connects and
  delivers the late side's added microphone track. Unit: the SIGNAL header's codec (every kind, with and without
  a target session, truncated, trailing, an unknown kind, a session id that is not a UUIDv7), the ids' order, and
  that an answer matches an offer's media sections (kind and `a=mid` in order, ports ignored).

- **Signals name their session.** Each side gives each session a `WebRtcSessionId` when it creates it: a UUIDv7,
  so one device's ids order by when it made them. Every signal carries its sender's session id and the id of the
  peer's session it is meant for, or none while the sender's session has not heard from the peer (a session's first
  offer, and the candidates sent with it). A session is *paired* with a session of the peer's the first time it
  applies an SDP from it: the offer it answers, or the answer to its own. In `DefaultWebRtcBackend`:
  - A signal naming one of our sessions belongs to it only if it comes from the peer's session paired with it (or
    from any, before pairing). An ANSWER, ICE candidate or REFUSAL that belongs to no current session is dropped, so
    a failed or replaced session's late signals find nothing.
  - An OFFER naming a session we don't have gets a REFUSAL: a renegotiation (an ICE restart, say) of a session that
    died with our process or that we already ended. So does an offer that fails to apply. A REFUSAL fails the
    offerer's session at once, as the answer watch would after its timeout, and the link keeper opens afresh.
  - An OFFER naming none while we have a session: if our session is not paired yet, the two sides' first offers
    crossed (a glare), and perfect negotiation settles it. If our session is paired with an older session of the
    peer's, the peer has started a new one (it restarted, or its old session ended without our noticing): our old
    session ends, reported `Failed`, and a new one answers. A first offer from a session older than the paired one
    is a dead session's late signal and is ignored, so it never tears a live link down.
  - ICE candidates from a peer session that has not heard from us wait in the early-ICE buffer under that
    session's id, for the session that pairs with it; no other session takes them.
  - In a glare the impolite side, ignoring the peer's offer, sends its own pending offer again. The polite side
    settles the glare on it, and a copy it has already applied is stale there and ignored. So a glare whose
    impolite offer was lost (a fast restart: the side that stayed up offers into the stopped peer) no longer waits
    out the answer watch.
  - A polite side that rolled back its offer and immediately offered again can still receive an ANSWER to the
    rolled-back offer (it names the same session). Its media sections are the rolled-back offer's; an answer whose
    `m=` kinds or `a=mid`s do not match the current local offer is ignored as stale instead of failing the session
    with "The order of m-lines in answer doesn't match order in offer" (desktop v0.3.1 call logs, 2026-12-18:
    repeated failures and reconnects around joining a call).
  - A signal is sent only while its session is live. A peer's signals leave one at a time (`WebRtcSignaler`), so one
    can wait behind another's Tor dial for that dial's whole budget (60 s); no peer's wait behind another peer's. When its
    turn comes the router asks the transport (`WebRtcTransport.isCurrent`), and one whose session has failed, closed or
    been replaced since is not sent. A late *first* offer is the one the receiver cannot tell from a live one: it would even make a polite
    receiver roll its own live offer back for it (seen in the soak below). A refusal is always sent.
  - Both shapes of the restart gap (below) end in one exchange. A restarted peer refuses the old side's ICE restart,
    and the old side's keeper opens afresh. Or its first offer, from a session newer than the one the old side is
    paired with, replaces that session; the old side's ICE restart, if it was on its way, is refused, and the
    refusal names a session that is gone.
  - *Wire:* the SIGNAL routing header is the kind, the source session and the target session (optional).
    `REFUSAL` is the fourth kind; its payload is empty. A plain pre-fleet change (no compatibility path).
  - *The alternative weighed:* the offerer reads a changed DTLS fingerprint in an answer as a new peer. It needs no
    wire change, but covers only the first shape: in the second the restarted side's offer is applied to the old
    session and fails there, and the restarted side waits out its answer watch, longer still if it is the impolite
    side of a glare. It also leaves a dead session's late signals to be applied. Session ids cover both shapes, drop
    late signals on arrival, and make the refusal explicit, at the cost of 33 bytes per signal.
  - *Soak* (mobile finish Phase B, `yapyap_phone` against a desktop node over real Tor, the desktop's onion the
    lower so its own Tor stream wins). *Desktop killed and restarted at once* (back in 2 s): its first offer
    replaced the phone's old session in one exchange; the link was up 11 s after the kill, the desktop's message
    reached the phone in 11 s and the phone's reply came back over WebRTC in 2 s. *Phone process killed in the
    background* (`kill -9`; the service was back in 2 s): the desktop's message arrived over Tor in 8 s, and the
    phone's first offer replaced the desktop's old session 7 s after the kill. The link took 72 s: the desktop's
    answer waited behind a Tor dial to the phone's republished onion, which ran its 60 s budget though the phone's
    new stream was already adopted, so the phone's answer watch failed its session. The desktop's ICE restart was
    then refused and the next open connected. *App reinstalled during a live session*, three runs. 28 s to the
    message: the desktop's ICE restart went down its own Tor stream to the dead process, which Tor had not closed,
    so no refusal came; the session failed by ICE and the next open connected in 0.6 s. 66 s: the desktop replaced
    its session on the phone's first offer, 7 s after the reinstall, but its answer went down that same dead stream
    (closed 24 s later, after 20 s with no answer to a send), and so did the message's retry. 139 s (before the
    send-time check above): the desktop's dials to the restarted phone's onion ran out their budget three times in
    a row; when signals moved again, the first offers of two of the desktop's failed sessions, queued
    behind those dials, reached the phone 151 s and 83 s late and made it roll its own live offer back; the link
    formed on the next open, 35 s after that offer. No case needed a restart, and no half-open link stayed (before
    Phase B the killed process held a message 11 minutes). What still slows the phone's restart is Tor's: a dial
    that waits out its budget while the peer's new stream is up, our own stream to a dead process kept as the
    session (the lower onion's stream wins), and Phase A's late descriptor fetch, issues
    [6](https://github.com/kswiorek/YapYap/issues/6), [7](https://github.com/kswiorek/YapYap/issues/7) and [8](https://github.com/kswiorek/YapYap/issues/8).

- **The restart gap, fixed by the rule above** (found 2026-12-14 in the mobile plan's Phase 7 checks, fixed in
  mobile finish Phase B). The Android app was reinstalled while its session with a desktop was up. Five seconds later
  the desktop, still DISCONNECTED, restarted ICE and sent the renegotiation offer over Tor; the new process had come
  online meanwhile and answered it as a fresh session. The desktop took that answer as its ICE restart's and kept the
  session CONNECTED with its old channels, while the phone's side never opened (it gave up after 98 s). The desktop
  then wrote envelopes into that link and nothing reached the phone: a message and a ping reply from the desktop went
  nowhere, while the phone's own sends over Tor arrived. The link stayed so for seven minutes, until the phone's
  process was stopped; the desktop's session then failed and the next one worked. A desktop that restarts fast hits
  the same. The answerer could not tell a renegotiation from a new session; now the offer names the session it
  renegotiates, and a peer that does not have it refuses it.
  A second shape of it (mobile plan Phase 8 checks, 2026-12-14): the reinstalled phone offered a fresh session before
  the desktop's ICE restart, the desktop applied that offer to its old session and failed it ("the order of m-lines in
  subsequent offer doesn't match"), so the phone's offer was never answered; the phone, the impolite side of the
  glare, ignored the desktop's offers meanwhile, and after that neither backend sent another offer: both routers' link
  opens failed on backoff (30 s up to 4.5 min) for the nine minutes watched. Now the phone's first offer, from a newer
  session, replaces the desktop's old session instead of being applied to it, and an offer that fails to apply is
  refused. Phase 9's soak hit the first shape when Android killed the
  app's process (the service came back in 2 s): the desktop's message waited 11 minutes, until the desktop restarted.
  The answer watch (above) ended the shapes whose offer goes unanswered after `answerTimeout`, but not the first,
  whose offer *was* answered by the wrong session. Session ids end both.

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
- **Router reach value** (`DirectLinkStatus`, `Presence.directLinkStatus`): the best kind of link the probe allows. A
  stable public mapping is `DIRECT`; else a relay is `RELAYED_ONLY`; else a symmetric NAT or host-only is
  `RESTRICTED` (peers on the same network, or ones that are themselves open, still connect); no
  candidate at all is `UNAVAILABLE`; not probed yet is `UNKNOWN`.
- **Keeper readiness:** `webRtcLinkKeeper.ready = torReady && reach != UNAVAILABLE` (signaling rides Tor).
  `UNKNOWN` counts as ready: the probe only ever takes readiness away.
- **Public status:** the orchestrator exposes the same value as `Orchestrator.directLinkStatus`
  (`DirectLinkStatus`, a public type of `routing.router`: `UNKNOWN`, `DIRECT`, `RESTRICTED`, `RELAYED_ONLY`,
  `UNAVAILABLE`) beside
  `transportStatus`. While Tor is online the GUI's transport banner warns on `UNAVAILABLE` (large files wait,
  since they only travel over direct links) and notes `RESTRICTED`.
- **Flap backoff** (`LinkKeeper`, both transports): a link that drops after staying up for `stableLinkAfter`
  (60 s) is re-opened at once with its backoff cleared, as before; one that drops sooner counts as a failed
  open, so a flapping peer backs off instead of being re-opened every few seconds. Being connected clears
  failures only once the link has been up that long. Becoming ready, Tor working again and the user
  coming online (`forgetFailures`) still clear backoff, also for an open already under way. A session failed by the answer watch (§1) counts the same way. A Wi-Fi ↔
  cellular switch keeps Tor `Ready` and the probe's verdict, so it clears no backoff. In mobile finish Phase A's
  soak it had none to clear: the backoff never passed its first step (24–35 s), and recovery waited on Tor's signal
  paths and on the WebRTC keeper's targets (peers heard from within `proactiveSessionFreshness`, 60 s), not on it.
- STUN servers: the defaults are Google's STUN servers in `WebRtcBackendConfig.iceServers`. The WebRTC config is not
  wired to the user settings yet, so its defaults apply until it is. Devices can offer STUN and TURN servers on
  the chain, used after these ([`headless/plan.md`](headless/plan.md) §9.2).
- Tests: the candidate classifier and the reach fold (unit), the keeper's flap backoff, the status mapping,
  and an opt-in probe on this machine that finds its host candidates.

## 3. Statistics (with calls)

Periodic statistics per connection (selected candidate pair type, RTT, available bitrate, loss) feed quality
caps, a connection-quality indicator and logging. They arrive as untyped maps (`WebRtc.Stats.props`), so a
small common parser reads them; every non-web engine runs libwebrtc, so the field names should match across
platforms. Their main consumer is the media path, so they come with the AV work ([`av/plan.md`](../history/av/plan.md)).

The parser is `transport/webrtc/stats/WebRtcStatsParser`: one snapshot into `WebRtcConnectionStats` (the selected
pair with its candidate types, RTT and available outgoing bitrate; inbound and outbound RTP with loss counters and
the receiver-reported fraction lost; local sources with their `audioLevel`). Counters are cumulative, so rates
come from comparing snapshots. Value types differ per field even on one engine (a counter may be a Long, an Int or
a BigInteger on the JVM), so every number is read as a `Number`; malformed values read as absent. The backend reads a
session's snapshot on demand (`stats(peer)`); the router's call media reads it about 4× a second while a call
carries media, for the audio levels behind the speaking indicator.
