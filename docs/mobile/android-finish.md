# Android — finishing plan

Status: planned 2026-12-14, after phases 1–9 of [`plan.md`](plan.md); Phases A–G done (A/B 2026-12-14, C–G 2026-12-18). This plan
takes the Android app from
"phases 1–9 done, with gaps" to a first tagged release. It covers what those phases left over: the two WebRTC
recovery gaps their soak found, the small fixes they backlogged, QR invites, an optional call integration, the
real-phone checks, and the release steps that only the owner can take. iOS (plan.md phases 10–13) is not covered
here. Each phase is its own change and is meant to be executed in a **fresh session** from this file and plan.md.

Session-start prompt (paste it, with X filled in):

> Execute Phase X of `docs/mobile/android-finish.md`. Read its Ground rules and Phase X first, then plan.md's
> Ground rules and Current state, follow CLAUDE.md, and update both status tables when done.

## Status

| Phase | Title                                                   | Who, where                             | Estimate                        | State   |
|-------|---------------------------------------------------------|----------------------------------------|---------------------------------|---------|
| A     | WebRTC: an unanswered offer fails its session           | Claude; emulator + desktop             | ½–1 day                         | done 2026-12-14; `answerTimeout` 40 s; a network switch still waits on a Tor gap (Outcome) |
| B     | WebRTC: signals name their session (peer restarts)      | Claude; emulator + desktop             | 1–2 days                        | done 2026-12-14; restarts recover in 11–72 s with no half-open link; two reinstall runs waited on Tor gaps (Outcome) |
| C     | Small fixes: apostrophes, notification bursts, a race   | Claude; desktop + emulator             | ½ day                           | done 2026-12-18 (Outcome) |
| D     | Our own speaking ring from the microphone's level       | Claude; emulator (judged in I)         | 2–3 h                           | done 2026-12-18 (Outcome; host-audio judgment in I) |
| E     | The invite shown as a QR code                           | Claude; desktop + emulator             | ½–1 day                         | done 2026-12-18 (Outcome) |
| F     | Scanning an invite QR on Android                        | Claude; emulator (final check in I)    | 1 day                           | done 2026-12-18 (code/build; camera check in I) |
| G     | Android's call integration (Telecom), optional          | Claude; emulator                       | 1–2 days                        | done 2026-12-18 (code/build; exits in I) |
| H     | The release key and a CI release build                  | **Owner**, guided; GitHub              | 30 min of the owner's           | planned |
| I     | Real-phone session: calls, soak, QR                     | **Owner** + Claude; a real phone       | 2–3 h of the owner's + a day    | planned |
| J     | Battery measurement                                     | **Owner** + Claude; a real phone       | 2 × 20 min of the owner's + 1–2 nights | planned |
| K     | The first tagged release, and F-Droid                   | **Owner**, guided; GitHub (+ F-Droid)  | 30 min (+ 1–2 h; weeks waiting) | planned |

Order: C at any time. A → B. D before I. E → F. G only if the owner wants it (decision 2). H at any time, ideally
before I, so that the phone in I and J runs the release build the owner keeps. I after A, B and D (and F, if
done). J after A and B: a link that never recovers costs battery too, and would skew the numbers. K last: plan.md
Phase 9's exit ("a tagged build produces signed APKs that pass the soak list") is met by H + I + K.

Claude's work adds up to 4–6 days (A–F), or 6–8 with G. The owner's hands-on time is about 3–4 hours (H, I, J, K)
over 2–3 day-long or overnight runs.

## Owner decisions

Open. Each one is asked at the start of the phase that needs it, unless it has been settled here first.

1. **The two WebRTC gaps come off the backlog** (phases A, B). The owner backlogged them on 2026-12-14 (the roadmap's
   technical debt) and asked for this plan to cover them the same day. **Settled 2026-12-14**: the owner had Phase A
   executed.
2. **Telecom integration** (phase G): build it now or leave it deferred. What it buys: the system's incoming-call
   screen on a locked phone, headset and car buttons, and a cellular call putting ours on hold. The cost is a
   jetpack dependency and 1–2 days.
3. **STUN defaults** (phase K): the defaults are Google's (`stun.l.google.com`, `WebRtcBackendConfig.iceServers`).
   F-Droid may tag the app `NonFreeNet` because of them. The choices: keep them and explain them in the listing,
   replace them with other public servers, or ship none and let the user configure them (direct links then work
   only on open networks).
4. **When `mobile` goes to GitHub and into `master`** (phase H). `origin` has no `mobile` branch, and a by-hand run
   of `android-release.yml` needs the workflow file on the default branch.
5. **F-Droid submission** (phase K): submit now, later, or not at all.

## Ground rules

- **plan.md's Ground rules hold here.** They cover the SDK and `-PenableAndroid=true`, the Android tasks, driving
  the emulator and the desktop app, the AVDs, two-node checks over real Tor, and same-change docs. Start every phase
  with the standard reading: `.maister/docs/INDEX.md`, then the standards the phase names.
- **Network events on the emulator.** Wi-Fi off and on: `adb shell svc wifi disable` / `enable` (the emulator's
  cellular stays up). Airplane mode: `adb shell cmd connectivity airplane-mode enable` / `disable`. Deep idle:
  `adb shell dumpsys deviceidle force-idle` with the screen off and `adb shell dumpsys battery unplug` (then
  `battery reset`). A killed process: `adb shell am kill org.yapyap` from the background, or `kill -9` under
  `adb root`. Each step's timings come from the two logs (`files/yapyap/logs/yapyap.log` on the phone through
  `run-as`, the desktop's under its data directory), not from the screen.
- **WebRTC integration tests** are opt-in (`-PintegrationTests`) and run two real peers over in-memory signaling
  on the desktop JVM (`core/src/commonTest/.../transport/webrtc/WebRtcInMemorySignalingIntegrationTest.kt`). A
  test that drops, delays or reorders signals belongs there. The natives can be flaky (testing standard), so rerun
  a failure once before reading anything into it.
- **A real phone** (phases I, J) is the owner's, on USB. List it with `adb devices` and pass its serial with `-s`
  (or `ANDROID_SERIAL`) once an emulator is up too. Touch only `org.yapyap` on it: no `pm clear` or uninstall
  without asking, since the owner's identity on it may be one they keep. A release build is not debuggable, so
  `run-as` fails on it and a retail phone has no `adb root`. Its log still reaches logcat (`FileAppLogger`'s
  console, tag `YapYap`, which R8 keeps), so run `adb logcat -v time -s YapYap > phone.log` for the whole session
  while the phone is on USB. Only the log file under `files/` needs the debug build. The two builds are signed by
  different keys, so switching between them means an uninstall, which loses the phone's identity: settle which build
  to use before onboarding.
- **Measured values, not invented ones.** Each new timeout or threshold is a local-mechanics config field
  (`architecture/config-and-limits.md`, kind 4). Its value comes from the logs of a real run, written down here with
  the numbers behind it.
- **Owner-led phases** (H, J, K): Claude prepares the exact commands, and checks the results after. The owner types
  anything that carries a secret (passwords, the keystore) themselves, with `! <command>` in the session when it
  should land in the conversation, or in their own terminal when it must not.

---

## Phase A — WebRTC: an unanswered offer fails its session

**Goal.** A lost offer no longer holds a link until a node restarts. A session whose offer (the first one, or a
renegotiation's) has had no answer within a timeout fails, so the link keeper's next open builds a fresh session
with a fresh offer. The timeout also ends a glare stuck on a dead offer.

**Who, where.** Claude; the desktop JVM for tests, then `yapyap_phone` against a desktop node over real Tor.

**Read first.** `docs/webrtc-health.md` §1 (both open gaps, the fix this phase builds) and §2 (the flap backoff),
`transport/webrtc/backend/{DefaultWebRtcBackend,WebRtcBackendConfig}.kt`, `routing/outbound/WebRtcSignaler.kt` (its
comment on retries), `routing/link/LinkKeeper.kt`, `routing/router/RouterConfig.kt` (`sessionAwaitTimeout` 45 s,
`linkKeeperStableLinkAfter`), plan.md Phase 9's soak outcome. Standards: `backend/transport.md`,
`backend/concurrency.md`, `architecture/config-and-limits.md`, `testing/governance-tests.md`.

**Steps.**

1. Confirm owner decision 1.
2. Measure before choosing a value. Take offer → answer times over Tor from the logs (plan.md Phase 9's runs, or a
   fresh two-node run): the first offer, and an ICE restart's. The timeout sits well above the slowest seen. It
   also sits below `sessionAwaitTimeout`, so that a keeper's open that times out finds the session already failed.
   Record the numbers and the value chosen in the Outcome.
3. `WebRtcBackendConfig.answerTimeout` (local mechanics). In `DefaultWebRtcBackend`, setting a local offer starts
   the session's answer watch, as a child of the session's scope (concurrency standard: structured children, not
   stored scopes). An applied answer, a rollback (the polite side of a glare) or the session's end cancels it. When
   it fires, `failSession(session, "offer unanswered for …")`: the session is torn down, removed and reported
   `Failed`, as §1's first rule already does for FAILED and CLOSED.
4. A renegotiation's offer on a live session fails the whole session too, channels included: §1's "if the restart
   does not recover the connection, it fails" made true. Running file transfers then fail over as they already do
   when a session fails. Check that against `docs/file/` and say so in the Outcome; don't add a rollback-and-retry
   path unless a test shows it is needed.
5. The flap backoff. A session failed by the timeout counts as a failed open (it was never up for
   `stableLinkAfter`), so the keeper backs off 30 s at first. Check from the logs that the recovery times below are
   acceptable with it. If a network change should clear the backoff and doesn't, fix that in `LinkKeeper` rather
   than shortening the timeout.
6. Integration tests (opt-in, in-memory signaling): the first offer dropped, so the session fails after the
   timeout and the next open connects; an ICE restart's offer dropped, so the session fails and a fresh one
   carries an envelope; both sides' offers dropped in a glare, so both recover. Unit-test the watch's cancel paths
   if the backend's structure allows it without the natives.

**Exit.** The three Phase 9 soak cases recover without a restart, in about the timeout plus one backoff: a
Wi-Fi → cellular switch (no message waits for the link), airplane mode for 40 s (a 60 MB file gets a direct link
again), and a desktop start whose first offer is lost.

**Verify.** `./gradlew check`; the WebRTC integration tests with `-PintegrationTests`; `:core:testAndroidHostTest`;
the three soak cases on `yapyap_phone` against a desktop node, with the times from both logs.

**Docs.** `docs/webrtc-health.md` §1 (the gap becomes a rule; numbers); the roadmap's technical-debt item closed;
guide §8 if it lists the gap; plan.md Phase 9's Outcome gets a one-line pointer to this phase.

**Outcome (2026-12-14).**

- **Decision 1** confirmed: the owner asked for this phase to be executed, so both WebRTC gaps are off the backlog
  (the restart gap is Phase B).
- **Measurements (step 2).** Offer → answer times from the logs of plan.md's Phase 7–9 runs. Over a live Tor link:
  0.1–5 s (about 20 offers; the one ICE restart, 0.3 s). With a Tor dial or a cold-starting peer first: 9.4, 14.6,
  17.4 and 22.8 s (the last a 3.6 s dial, then a phone starting cold that took 19 s to answer). Two outliers, 55.8
  and 60.6 s, were each a node just started whose offer waited in its first Tor dial (15.6 s for Tor, then 40 s to
  the answer; the dial's whole 60 s budget). A 36 s "answer" to an ICE restart came from a new process, the restart
  gap, and does not count. Several offers were never answered: the soak's lost ones. **`answerTimeout` = 40 s**:
  under `sessionAwaitTimeout` (45 s) and about 1.7 times the slowest normal answer. The start-time outliers now fail
  and are retried over the Tor that is up by then. A longer timeout would only slow the recovery from lost offers,
  which a phone meets several times a day.
- **Code (step 3).** `WebRtcBackendConfig.answerTimeout` (local mechanics, `require > 0`); `wiring/ConfigInvariants`
  refuses one that is not shorter than `sessionAwaitTimeout`. In `DefaultWebRtcBackend`, setting a local offer
  (`maybeRenegotiateLocked`, which makes a session's first offer and every renegotiation's) starts `watchForAnswer`:
  a job in the session's scope, held in `Session.answerWatch` under `signalMutex`. An applied answer
  (`handleRemoteAnswer`) and a polite rollback (`handleRemoteOffer`) stop it, and the session's end cancels its
  scope. When it fires it takes the lock, makes sure it was not stopped while it waited, and calls
  `failSession(session, "Offer unanswered for 40s")`.
- **Renegotiations (step 4).** An unanswered renegotiation fails the whole session, channels included. File
  transfers fail over as on any dropped session (`docs/file/design.md` §6.6: both ends forget the pull, the request
  goes back to PENDING, and the next pull starts from the checkpointed offset; small files ride envelopes). No
  rollback-and-retry path: no test or soak case needed one.
- **Flap backoff (step 5).** A link up past `stableLinkAfter` that the watch fails reopens at once (both sides did,
  in the network switch). A fresh session the watch fails backs off at the first step (24–35 s here). Airplane mode
  clears the backoff through Tor's health (NoNetwork → Ready). A Wi-Fi ↔ cellular switch keeps Tor `Ready` and the
  probe's verdict, so it clears nothing. In the soak there was nothing to clear: the backoff never passed its first
  step, and recovery waited on Tor's signal paths and on the WebRTC keeper's targets (peers heard from within
  `proactiveSessionFreshness`, 60 s). No `LinkKeeper` change. On a real phone, hours of flapping could grow the
  backoff (up to 10 min) before a switch; Phase I's soak should watch for it.
- **Tests (step 6).** Three opt-in integration tests in `WebRtcInMemorySignalingIntegrationTest`, with
  `answerTimeout` 3 s:
  - The first offer dropped: the session fails no earlier than the timeout, as "unanswered", and the next open
    connects and delivers.
  - An ICE restart's offer dropped: the offerer fails, the peer ends too, and a fresh session carries an envelope.
  - A glare with both offers lost: the relay drops one side's offer and holds the other's until the impolite side
    waits on its lost one. Both recover. The fresh glare is made deterministic by holding both new offers until both
    are sent, and both sessions are still up past the timeout. That checks the answered and rolled-back paths on the
    real natives; a logged run showed the rollback, the ignored offer and both watches firing.

  The backend has no unit-test seam without the natives, so the cancel paths are covered there. One unit test:
  `ConfigInvariantsTest.answerTimeout_mustBeShorterThanTheSessionAwaitTimeout`. `check`: core `jvmTest` 1798,
  composeApp `jvmTest` 472. Android host tests: core 1355, composeApp 324. The WebRTC integration tests passed
  11/11 with `-PintegrationTests`.
- **Soak (exit).** The debug APK on `yapyap_phone` (always-on mode) against a desktop node (a temporary harness on
  the GUI API, deleted after), over real Tor. Times are from both logs.
  - *Wi-Fi → cellular:* the phone restarted ICE. The desktop answered in 5 s, into its Tor link to the phone, which
    had died with the Wi-Fi. A message sent then was ACKed in 0.1 s over the direct link's old path. 40 s after its
    offer the phone's session failed, and both sides opened afresh at once (the link had been stable). Those offers
    were lost too, and so were the next ones: the desktop's dials to the phone's onion ran out their 60 s budget
    for 7.5 minutes (16:00:53–16:08:00), and the phone's signals reached the desktop over streams the phone dialed,
    which carry no replies. Each unanswered session failed after 40 s, and none held anything up. The link came
    back 5 min 25 s after the switch, 10 s after a stream from the phone became the desktop's Tor link. A message
    sent while no link of any kind was up took 59 s, over Tor. Back to Wi-Fi: the same, 1 min 55 s, and a message
    took 0.1 s. Phase 9's run held a message 22 minutes, until a restart.
  - *Airplane mode, 40 s:* both sessions failed by ICE while offline. The text sent meanwhile arrived over Tor 15 s
    after the network came back, and the direct link was up at 25 s, Tor's return to `Ready` having cleared the
    backoff. A 60 MB file sent then went over the file channel in 12 s, checksum identical. Phase 9's file waited 25
    minutes, until a restart.
  - *Desktop restart:* the phone's session closed, and the phone offered at once into the stopped desktop. The
    restarted desktop's first offer, 20 ms after its Tor was ready, reached the phone. The phone ignored it: as the
    impolite side it was waiting on its own lost offer (Phase 9's stuck glare). Both sessions failed after 40 s, and
    the phone's retry 29 s later connected: 63 s from the desktop's first offer to the link, 69 s from the phone's
    lost one. Messages then went both ways over WebRTC.
  - *Late signals:* a signal can wait in a Tor dial for the dial's whole budget (60 s), so signals can arrive after
    the watch has failed their session. The desktop's offer, answer and rollback offer from 16:07:11–13 reached the
    phone at 16:08:02, when the desktop's dial finally got through. The stale answer was ignored (the phone was in
    STABLE). The stale offer got an answerer session, which failed by ICE 17 s later, and the next fresh offer
    connected. Harmless here; Phase B's session names would drop such signals on arrival.
  - **So the exit is met for airplane mode and the desktop start, and in part for the network switch.** No message
    waited on a WebRTC link, and nothing needed a restart. But the switch's direct link took 5 min 25 s, not a
    timeout plus a backoff, because no Tor path carried the desktop's signals to the phone. That is a Tor gap,
    found here and not fixed. After a peer's network change, the desktop's Tor kept the descriptor of the phone's
    onion from before it: it fetched a new one only at 16:08:00, 5 minutes after the phone re-uploaded its own.
    Until then every dial ran out its budget (`TorBackendConfig.sessionDialBudget`). The router's
    `refreshOnionLookups` follows only a "not found" (SOCKS code 4), not a dial that runs out of budget.
    plan.md's Phase 2 notes saw the same Tor re-publication on the phone's side. Seen once, on the emulator; a
    possible fix is to refresh the lookups for an online peer whose dials run out of budget too. Backlogged by
    the owner 2026-12-14, after Phase B (the roadmap's technical debt; `docs/webrtc-health.md` §1, Soak).
- The emulator's YapYap was uninstalled, and the desktop node's data and keyring entries deleted.

## Phase B — WebRTC: signals name their session

**Goal.** A peer that restarts within the disconnect grace, or answers an old session's offer as a new one, no
longer leaves a half-open link. Each signal names the session it belongs to. An offer for a session the receiver
does not have is refused, and the refusal makes the offerer tear down and open afresh. The same goes for an offer
the receiver cannot apply.

**Who, where.** Claude; the desktop JVM for tests, then `yapyap_phone` against a desktop node over real Tor.

**Depends on.** Phase A (a refused session fails through the same path, and the keeper reopens it).

**Read first.** `docs/webrtc-health.md` §1 (the restart gap, both shapes), `protocol/envelopes/{WebRtcSignal,
SignalHeader}.kt`, `protection/envelope/WebRtcSignalProtection.kt`, `routing/outbound/WebRtcSignaler.kt`,
`DefaultWebRtcBackend.kt` (`handleRemoteOffer`, `handleRemoteAnswer`, `handleRemoteIce`, `isIceRestart`,
`isStaleOffer`, the early-ICE buffer), `docs/envelope-redesign.md` (the SIGNAL family). Standards:
`protocol/envelope.md` (plain pre-fleet wire changes), `protocol/delivery.md`, `backend/transport.md`,
`testing/governance-tests.md` (codec round-trips for every new wire type), `global/vocabularies.md`.

**Steps.**

1. Design, then write it into `docs/webrtc-health.md` §1 before coding. The starting point: each side gives each of
   its sessions a random tag when it creates it. Every signal carries the sender's tag and the tag it believes the
   receiver's session has (none for a fresh offer). The rules:
   - A fresh offer while a session exists means the peer restarted. Tear the old session down and answer, except in
     a glare of two fresh offers, which perfect negotiation still settles.
   - An offer naming a tag that is not the receiver's current one gets a refusal.
   - An offer that fails to apply (the "m-lines … don't match" shape) also gets a refusal.
   - A refusal (a new `WebRtcSignalKind`) fails the offerer's session through Phase A's path.
   - ICE candidates naming another session are dropped.
   Weigh the alternative named in §1 (the offerer reads a changed DTLS fingerprint in the answer as a new peer).
   It needs no wire change, but it covers only the first shape. Record the choice and why.
2. The wire change: the tags in the signal (header or payload, wherever the design of record puts per-signal
   metadata; `SignalHeader` carries only the kind today), the new kind, the codec and its round-trip tests. Plain
   pre-fleet change: no compatibility path.
3. The backend: the session's tag, checked on every inbound signal, and the rules above; the early-ICE buffer keyed
   so that candidates for a session that never comes are not applied to another.
4. Integration tests (opt-in): a peer replaced mid-session (a new backend for the same `PeerId`) gets a fresh
   session, and envelopes flow both ways within the grace plus one open; the second shape (the restarted side
   offers first, then the old side's ICE restart arrives) recovers; an offer for an unknown tag is refused and the
   offerer reopens.

**Exit.** The restart cases recover without a second restart: the phone's app reinstalled during a live session,
the phone's process killed in the background (plan.md Phase 9's 11-minute case), and the desktop restarted fast.
A message from the other side arrives within the grace plus one open, measured from both logs.

**Verify.** `./gradlew check` (the codec's round-trip and the governance tests); the WebRTC integration tests with
`-PintegrationTests`; `:core:testAndroidHostTest`; the three cases on `yapyap_phone` against a desktop node.

**Docs.** `docs/webrtc-health.md` §1; `docs/envelope-redesign.md` if it describes the SIGNAL family's fields; the
roadmap's technical-debt item closed; guide §8 if it lists the gap.

**Outcome (2026-12-14).**

- **Design (step 1)**, in `docs/webrtc-health.md` §1 ("Signals name their session"), written before the code. Each
  side names each session with a `WebRtcSessionId`, a UUIDv7, so one device's ids order by time. A signal carries
  its sender's session and the peer's session it is meant for (none on a session's first offer and its candidates).
  A session pairs with the first peer session whose SDP it applies. An offer naming a session the receiver doesn't
  have is refused, and so is one that fails to apply; the refusal fails the offerer's session at once. A first
  offer from a session newer than the paired one replaces the old session (the peer restarted); one from an older
  session is a dead session's late signal and is ignored. Other signals for a session the receiver doesn't have are
  dropped, and early ICE waits under its sender's session id. The DTLS-fingerprint alternative was weighed and
  dropped: it covers only the first shape and leaves late signals to be applied.
- **Wire (step 2).** The SIGNAL routing header is the kind, the source session and the optional target session, 33
  bytes per signal at most. The ids sit in the public header (like FILE's transfer ids), and protection opens the
  content with the header, so the kind and sessions are hop-signed and the ratchet carries only the payload.
  `REFUSAL` is the fourth kind, with an empty payload, still sealed. The observability profile lists both sessions
  as routing-visible. A plain pre-fleet change, `docs/envelope-redesign.md` §4 updated. `SignalHeaderCodecTest`
  (8): every kind, a first offer without a target, truncated and trailing bytes, an unknown kind, an id that is
  not a UUIDv7, the ids' order.
- **Backend (step 3).** `DefaultWebRtcBackend`: `Session.localId`/`remoteId`/`owns`, `sessionForOffer` (under
  `sessionCreation`, before `signalMutex`, never the reverse), `refuse`, `handleRemoteRefusal`, `pair`; answers and
  ICE that belong to no current session are dropped; the early-ICE buffer is keyed by the peer's session id. Two
  more, found while testing: a polite rollback stops the rolled-back offer's answer watch, and the impolite side
  in a glare sends its own pending offer again, so a glare whose impolite offer was lost (a fast restart) settles
  without waiting out the watch.
- **Found by the soak, fixed here: late first offers.** Signals leave the router one at a time, so one can wait
  behind another's Tor dial for that dial's whole budget. In the first reinstall run, the first offers of two of
  the desktop's sessions that had already failed reached the phone 151 s and 83 s late. The phone was the polite
  side with its own offer out, so it rolled its live offer back for a dead one, and the link needed one more open.
  A receiver cannot tell a late first offer from a live one, and the envelope's expiry is stamped when the router
  seals it, so the check is on the sending side: `WebRtcTransport.isCurrent` (from `WebRtcBackend`) says whether a
  signal's session is still the live one with its target, and `WebRtcSignaler` sends only those when their turn
  comes (a refusal always).
- **Tests (step 4).** Six new opt-in integration tests in `WebRtcInMemorySignalingIntegrationTest`, a second
  backend for the same `PeerId` standing in for a restarted process: a peer replaced mid-session refuses the old
  session's ICE restart and the next open connects, envelopes going both ways; the restarted side offers first,
  the old session is replaced, and the late ICE restart changes nothing; an offer naming a session the receiver no
  longer has is refused while it has another; a late first offer, from an older session or the paired one, leaves
  the live session up; a glare with the impolite offer lost connects on the offer sent again; a session's signals
  stop being current once it ends, and a refusal always is. Unit: the codec above,
  `WebRtcSignalProtectionTest` (the kind and sessions come from the header, an empty refusal round-trips),
  `WebRtcSignalerTest` (the header names both sessions; a signal whose session ended while it waited is not sent,
  and the next one is). `check`: core `jvmTest` 1809, composeApp `jvmTest` 472. Android host tests: core 1366,
  composeApp 324. The WebRTC integration tests passed 17/17 with `-PintegrationTests`.
- **Soak (exit).** The debug APK on `yapyap_phone` (always-on mode) against a desktop node (a temporary harness on
  the GUI API, run with plain `java` for the fast restart, deleted after), over real Tor. Times are from both logs.
  The desktop's onion was the lower one, so its own Tor stream to the phone wins as the session link.
  - *Desktop killed and restarted at once* (back in 2 s): once its Tor link to the phone was up, 8 s later, its
    first offer replaced the phone's old session in one exchange. The link was up 11 s after the kill; the
    desktop's message reached the phone in 11 s, and the phone's reply came back over WebRTC in 2 s.
  - *Phone process killed in the background* (`kill -9` under `adb root`; the service was back in 2 s): the
    desktop's message arrived over Tor in 8 s. The phone's first offer replaced the desktop's old session 7 s after
    the kill, but the desktop's answer waited 53 s in the signal queue, behind a dial to the phone's republished
    onion that ran its 60 s budget though the phone's new stream had been adopted at once. The phone's watch failed
    its session, the phone refused the desktop's ICE restart, and its next open connected: the link in 72 s.
    Phase 9's run held a message 11 minutes, until a restart.
  - *App reinstalled during a live session* (`adb install -r`), three runs. 139 s to the message (before the
    send-time check): the desktop's dials to the restarted phone's onion ran out their 60 s budget three times in a
    row (the phone's own self-dial probe timed out after 2 minutes), and then the late first offers above cost one
    more open; the link was up at 198 s. 66 s:
    the desktop replaced its session on the phone's first offer 7 s after the reinstall, but its answer went down
    its own Tor stream to the phone's dead process. Tor had not closed that stream, and it stayed the session link
    until 20 s passed with no answer to a send; the message's retry went the same way. The phone's watch failed
    its session, the desktop's ICE restart was refused, and the next open connected. 28 s: the desktop's ICE
    restart went down that dead stream, so no refusal came, and the session failed by ICE; the next open connected
    in 0.6 s.
  - **So the exit is met for the desktop restart and the killed process, and in part for the reinstall.** No case
    needed a restart and no half-open link stayed; a message from the other side arrived within the grace plus one
    open in all but two reinstall runs. Those two waited on Tor, not WebRTC. Found here and not fixed, all in the
    Tor transport, backlogged by the owner 2026-12-14 (the roadmap's technical debt; `docs/webrtc-health.md` §1,
    the Phase B soak): a send waiting on
    a dial does not move to a stream from the peer adopted meanwhile; after a peer's process dies, our own stream
    to it can stay open and keeps winning `sessionLinkLocked` over the peer's new one (the lower onion's stream
    wins) until a send goes 20 s unanswered; and Phase A's late descriptor fetch after a peer re-publishes.
- guide §8 does not list the gap; nothing to change there.
- The emulator's YapYap was uninstalled, and the desktop node's data, keyring entries and the harness copies
  deleted.

## Phase C — Small fixes: apostrophes, notification bursts, a test-double race

**Goal.** Three backlogged papercuts gone.

**Who, where.** Claude; the desktop for the first and third, `yapyap_phone` for the second.

**Read first.** `frontend/resources.md`, `composeApp/build.gradle.kts` (`checkComposeStringValues`),
`gui/state/MessageNotifier.kt` and its test, `gui/session/NotificationSink.kt` and
`NotificationSink.android.kt`, `core/src/commonTest/.../routing/router/RouterTestFixtures.kt`
(`TrackingPacketOutbox`), plan.md Phase 4's Outcome ("Found for later") and Phase 9's ("Tests").

**Steps.**

1. **`\'` in strings.** 31 values write `\'` and show the backslash: 15 in `strings_copy.xml`, 6 in
   `strings_shell.xml`, 5 each in `strings.xml` and `strings_chat.xml`. Write a plain `'` in each.
   `checkComposeStringValues` then refuses `\'` as it refuses `%%`.
2. **A backlog sync alerts once per room.** Today a sync that pulls a backlog posts each message to its room's
   notification in turn, and each post may alert. The change goes in `MessageNotifier` (common, so the desktop gets
   it too): the first message in a burst alerts and the rest update the notification silently (the sink's
   `silent`). A burst is defined by the sync itself if the core says when a sync settles, or else by a window taken
   from a measured backlog (rules: no invented values). Unit tests in `MessageNotifierTest`.
3. **The race in `TrackingPacketOutbox.setDueForTarget`.** Its call is recorded outside its lock from
   `Dispatchers.Default`, and the exception leaked into the next test (`SyncHandlerTest`). Record it under the lock.
   Check `FileJvmFixtures.kt`'s double for the same shape.

**Exit.** No `\'` left and the check refuses one; a backlog of ten messages in one room alerts once on the phone;
the race is gone.

**Verify.** `./gradlew check`; on `yapyap_phone` in the periodic mode, ten messages sent from the desktop while the
phone's node is stopped, then a forced sync (`adb shell cmd jobscheduler run -f org.yapyap <job-id>`): one alert.

**Docs.** `frontend/resources.md` (the check now refuses `\'`, via `/maister:standards-update`); the roadmap's
`\'` debt item closed; `docs/gui/05-settings.md` or `10-windows.md` where they describe how notifications alert.

**Outcome (2026-12-18).**

- **Apostrophes and quotes.** All 50 values carrying `\'` across the five `composeResources/values` files write a
  plain `'`; `checkComposeStringValues` now refuses `\'` and `\"` and checks `<string>`, named `<item>` and
  `<plurals><item quantity>` values (a plural key is reported as `name[quantity]`). `search_none_body` lost its
  `\"`; `.maister/docs/standards/frontend/resources.md` and `INDEX.md` record the rule.
- **Notification burst.** `MessageNotifier` keeps one last-notified time per room: the first message alerts and
  messages within 2 s update silently; the window is measured from the emulator's 2026-12-18 log (72
  `MESSAGE_INGESTED` events: synced clusters of 12, 25 and 32 messages had intra-burst gaps up to 0.686 s, while the
  next separate send came 5.38 s later; later gaps were 17, 26, 41 and 120 s), leaving ~3x headroom over the slowest
  synced message. `NotificationRaising` takes `alert`; desktop libnotify replacement maps each room to a
  `replacesId` and sends the `suppress-sound` hint when silent (the AWT tray fallback has neither). Tests cover the
  silence, the window boundary and independent rooms.
- **Race.** `TrackingPacketOutbox.setDueForTarget` records under its lock; the other recording doubles in the same
  fixture (`RecordingPacketDeduplicator` and both identity resolvers) were locked too. `FileJvmFixtures`' outbox
  double has no recording lists. `./gradlew check` and the Android host tests pass.

## Phase D — Our own speaking ring from the microphone's level

**Goal.** On Android our own speaking ring lights while we speak, not whenever the microphone is unmuted.

**Who, where.** Claude; `yapyap_phone` (the emulator's microphone can take the host's with `-allow-host-audio`).
Whether it looks right is judged on a real phone in Phase I.

**Read first.** The roadmap's technical-debt item on the speaking ring; plan.md Phase 8's Outcome (no voice detector
on Android); `orchestrator/runtime/call/CallServiceTypes.kt` (`AudioLevels`), `DefaultCallService.kt`
(`selfSpeaking`), `gui/state/{CallController,SpeakingDetector}.kt` (`SPEAKING_THRESHOLD`, `SPEAKING_HOLD`),
`gui/capabilities/Capabilities.kt` (`voiceDetection`). Standards: `frontend/state.md`, `frontend/gui-boundary.md`.

**Steps.**

1. Where the platform has no voice detector (the `voiceDetection` capability is off), `CallController` lights our
   ring through the same `SpeakingDetector` it uses for the peers, over `levels.self`, gated by
   unmuted-and-transmitting as now. Where there is a detector, nothing changes. This reuses the peers' threshold
   and hold, so no new value is introduced.
2. Check that `levels.self` is the level of what is sent (after the phone's processing), not of the raw input. If it
   is the raw input, say so in the Outcome; Phase I judges it either way.
3. Tests in `CallControllerTest`: no detector and a quiet microphone gives no ring; a loud one gives a ring for the
   hold; with a detector the ring follows `selfSpeaking` as before.

**Exit.** On the emulator the ring follows speech into the host microphone and goes out in silence.

**Verify.** `./gradlew check`; `:composeApp:testAndroidHostTest`; a call between `yapyap_phone` and the desktop.

**Docs.** The roadmap's debt item (closed, or left with "threshold to judge on a phone" until Phase I);
`docs/av/design.md` §8.3 if it describes the ring.

**Outcome (2026-12-18).**

- `CallController` takes whether the platform has a native voice detector (`Capabilities.voiceDetection`, passed from
  `MainShell`). With one, the self ring follows `AudioLevels.selfSpeaking` as before; without one (Android), the same
  `SpeakingDetector` used for peers runs over `levels.self`, with the same threshold and hold, gated by
  unmuted-and-transmitting. The detector is cleared while not transmitting so an old loud level cannot leak across a
  brief mute.
- `levels.self` is read by `CallMediaRouter.readLevels` from the outgoing audio track's `audioLevel` in the WebRTC
  statistics, so it is the level of the track being sent rather than raw input; the device-side judgment stays for
  Phase I. Tests cover quiet, loud/hold and the native-detector path in `CallControllerTest`.
- The emulator run used `-no-audio` (host audio is a Phase I check); `./gradlew check` and the Android host tests
  pass. `CallController`/`SpeakingDetector` comments no longer describe the ring as the native detector alone.

## Phase E — The invite shown as a QR code

**Goal.** The newcomer's invite overlay shows the invite as a QR code in place of the "QR coming soon" placeholder,
on every platform.

**Who, where.** Claude; the desktop, then `yapyap_phone` (Compact) and the tablet AVD.

**Read first.** `gui/screens/shell/PendingInviteOverlay.kt` (the white `QR_SLOT_SIZE` slot), `gui/screens/setup/
{SponsorDialog,SponsorController,Base64Encoder}.kt` (how the code is pasted), `protocol/envelopes/BootstrapHeader.kt`
(`Invite`, its decode comment: "paste/QR"), `docs/gui-api.md` (`SetupResult`, the sponsor QR), `docs/Onboarding diagram.mmd`,
`gradle/libs.versions.toml`. Standards: `global/conventions.md` (minimal
dependencies), `frontend/components.md`, `frontend/resources.md`.

**Steps.**

1. Measure an invite's size: bytes, and the text the overlay shows. Pick the QR's content from that: the same text
   the user copies (one code, two ways to carry it), unless the size forces binary. Record the QR version it needs
   at error correction M.
2. Choose the generator. It must be multiplatform (commonMain: the desktop, Android and later iOS draw it), under a
   permissive licence, with no Google Play Services, and small. Check a Compose Multiplatform QR library against
   porting a small generator (Nayuki's is MIT, one file). Record why.
3. Draw it in the slot on white in both themes, with a quiet zone, sized so that a phone can scan it off a laptop
   screen. Remove `invite_qr_soon` and the `SoonChip` there.
4. A test that decodes what is drawn back to the invite text, where a decoder is available on the JVM (ZXing core as
   a test dependency).

**Exit.** The overlay shows a QR on the desktop and on Android, and a phone's stock camera app reads it as the same
text as the copied code.

**Verify.** `./gradlew check`; screenshots of the overlay on the desktop (Xwayland) and on `yapyap_phone`; the decode
test.

**Docs.** `docs/gui/08-feature-readiness.md` (the invite QR); `docs/gui-api.md` if it says the QR is to come;
`.maister/docs/project/tech-stack.md` if a dependency is added.

**Outcome (2026-12-18).**

- The QR encodes the same base64 text the overlay shows and copies (one code, two ways to carry it); a 300-byte
  invite sample is 400 base64 characters and encodes at error correction M. **Generator:** `io.github.g0dkar:qrcode-kotlin`
  4.5.0 (MIT, commonMain plus all targets here, no transitive dependencies) rather than porting Nayuki's generator:
  it is smaller to maintain and has no JVM-only classes. `InviteQr` draws the modules with a four-module quiet zone
  on white in a 280 dp slot (crisp whole-pixel cells); `invite_qr_soon` and the `SoonChip` placeholder are gone.
- `InviteQrTest` builds the module bitmap and decodes it with ZXing core to the invite text. Docs: `04-screens.md`
  (280 dp), `08-feature-readiness.md`, `tech-stack.md`.

## Phase F — Scanning an invite QR on Android

**Goal.** The sponsor's dialog on a touch device can scan the newcomer's QR instead of pasting the code.

**Who, where.** Claude; `yapyap_phone`. The emulator's camera is a virtual scene, so the final check on a real
camera is in Phase I.

**Depends on.** Phase E.

**Read first.** `gui/screens/setup/{SponsorDialog,SponsorController}.kt`, `gui/platform/PermissionRequests.kt` (androidMain, the
runtime-permission bridge from Phase 8), `gui/platform/LocalFiles.kt` and `DocumentRequests.kt` (the
process-level result bridge), `frontend/state.md` (system-screen results through a process-level bridge),
`global/release-build.md`, plan.md Phase 7's step 4 and Outcome, owner decision 4 in plan.md (no Play Services).

**Steps.**

1. A `scanQr()` platform member in `gui/platform`, common: null where there is no camera or no scanner (the
   desktop, iOS for now), so the dialog shows a Scan button only where it can work.
2. Android: a full-screen scanner on CameraX (preview and image analysis) with ZXing core decoding, both Apache 2.0
   and without Play Services. ML Kit is out: it is proprietary, which F-Droid refuses. `CAMERA` through
   `PermissionRequests`; refused means a toast, and paste still works. A scanned code fills the dialog's field as a
   paste would, and goes through the same decode and errors.
3. R8: check the scanner in a release build (release-build standard: a dependency reached by name is checked on a
   release build).
4. Tests: the controller takes a scanned code like a pasted one; a host test decodes a generated QR bitmap through the
   same ZXing call the analyzer makes.

**Exit.** On the emulator the scanner opens, asks for the camera, and decodes a QR shown in the virtual scene, if
the emulator's scene can show an image (the emulator's extended controls let one be added). If it cannot, the
exit is the host decode test plus the scanner opening, and the camera check moves to Phase I.

**Verify.** `./gradlew check`; `:composeApp:testAndroidHostTest`; `:androidApp:assembleRelease` and a scan on the
release build.

**Docs.** plan.md Phase 7's QR note (done, pointer here); `docs/gui/08-feature-readiness.md`; tech-stack (CameraX,
ZXing).

**Outcome (2026-12-18).**

- `gui/platform/QrScanner.kt` exposes `scanQr(): QrScanner?`, null on the desktop and iOS; the Sponsor dialog shows a
  Scan button only when it is present. Android checks `FEATURE_CAMERA_ANY`, asks for `CAMERA` through the same
  `PermissionRequests` bridge as the microphone (a denial is a toast and paste still works), then starts
  `QrScanActivity` through the process-level `QrScanRequests` bridge.
- The full-screen scanner uses CameraX 1.5.3 (preview + `ImageAnalysis` on the back camera) and ZXing core 3.5.3 for
  decoding, both Apache-2.0 with no Play Services; `QrCodeAnalyzer` feeds the Y plane to `QrCodeDecoder.decodeQr`,
  the same function the `androidHostTest` decodes a generated invite bitmap with. A scanned code fills the dialog's
  field and goes through `SponsorController.codeChanged` like a paste. The manifest declares `CAMERA` as an optional
  feature and the scanner activity survives configuration changes; the release `assembleRelease` build passes R8
  (APKs built for arm64-v8a, x86_64 and universal, unsigned locally).
- Camera content on the emulator/real phone is judged in Phase I (the emulator's virtual scene can be supplied an
  image); `./gradlew check`, `:composeApp:testAndroidHostTest` and `:androidApp:assembleRelease` pass.

## Phase G — Android's call integration (Telecom), optional

**Goal.** Calls go through Android's Telecom framework as a self-managed calling app. The system's incoming-call
screen shows on a locked phone; headset, Bluetooth and car buttons answer and hang up; a cellular call puts ours
on hold.

**Who, where.** Claude; `yapyap_phone` (the emulator can place a cellular call through its extended controls, or
`adb emu gsm call <number>`).

**Depends on.** Owner decision 2.

**Read first.** plan.md Phase 8 (Telecom deferred in Phase 8 and added here, the call notification,
`AndroidCallSink`, the call audio mode and focus, `NodeService`'s `microphone` type), `gui/session/{CallSink,AndroidCallSink}.kt`,
`gui/state/{CallController,CallNotifier}.kt`, `CallDeclineReceiver.kt`, the manifest. Standards:
`frontend/state.md`, `architecture/composition-root.md`, `global/minimal-implementation.md`.

**Steps.**

1. Choose between androidx `core-telecom` (a jetpack wrapper, Apache 2.0, no Play Services; check its minimum API
   level against ours) and a hand-written `ConnectionService` with a self-managed `PhoneAccount`
   (`MANAGE_OWN_CALLS`). Record why.
2. `AndroidCallSink` adds the ringing call to Telecom and keeps the full-screen notification as Telecom's UI, as
   the framework requires of self-managed apps. Answer, decline, hold and end from the system map to the call
   service's existing operations. Audio mode, focus and routing stay in `AndroidMediaNative` (M3), the single audio
   owner; Telecom endpoints must not create a second one.
3. A cellular call during ours: ours holds (the microphone off, sound muted) and resumes after.

**Exit.** On a locked emulator an incoming call shows the system's call screen and answers; a cellular call puts
ours on hold and back; the Phase 8 checks still pass.

**Verify.** `./gradlew check`; `:composeApp:testAndroidHostTest`; two-node calls on `yapyap_phone`.

**Docs.** `docs/av/design.md` §13; plan.md Phase 8's Telecom note; roadmap's future considerations.

**Outcome (2026-12-18).**

- **Choice:** a hand-written self-managed `ConnectionService`/`PhoneAccount` (`YapTelecomService` + `AndroidTelecom`)
  over androidx `core-telecom`: only the standard `TelecomManager`/`Connection` APIs are needed, no new Jetpack
  artifact or coroutine call-session runtime, and the ringing UI stays ours. `MANAGE_OWN_CALLS` and the
  `BIND_TELECOM_CONNECTION_SERVICE`-guarded service are in the manifest.
- `AndroidCallSink` still owns the ringing notification (the full-screen incoming-call UI a self-managed app
  provides) and hands the ringing/active call to `AndroidTelecom`; `YapTelecomService` maps Telecom's answer,
  reject, disconnect, hold and unhold to the session's answer/decline/leave and to muting/deafening while held
  (restoring the previous flags). The connection carries the room title as its caller display name and advertises
  hold/unhold only. `AndroidMediaNative` stays the single owner of the call audio mode, focus, routing and proximity
  lock (M3); this deliberately deviates from step 2's "audio routing moves to Telecom endpoints", since Telecom's
  self-managed callbacks must not create a second audio owner. All `AndroidTelecom` state and every
  `TelecomManager`/`Connection` call are confined to the main looper; hold/unhold requests are consumed one at a time
  in order; a pending incoming call is correlated with its room id so a cancelled or answered ring cannot create a
  stale connection. `CAPABILITY_SELF_MANAGED` draws a deprecation warning on newer compile targets, but self-managed
  accounts still require it.
- **Not yet verified on hardware:** the locked-emulator call screen, a cellular call holding ours (`gsm call`) and
  headset/car controls need a two-node emulator call and are included in Phase I's real-phone session; the build,
  `./gradlew check`, Android host tests and release R8 build pass.

## Phase H — The release key and a CI release build

**Goal.** The release key exists, held by the owner, and the repository's secrets carry it. A by-hand run of
`android-release.yml` produces signed APKs that phases I and J install.

**Who, where.** **The owner**, with Claude preparing each command and checking the run.

**Depends on.** Owner decision 4 (the workflow must be on the default branch for a by-hand run).

**Read first.** `README.md` (Releasing), `.github/workflows/android-release.yml`, `androidApp/build.gradle.kts`
(signing), plan.md Phase 9's Outcome (signing, versions, the workflow).

**Steps.**

1. The owner pushes `mobile` and merges it into `master`, as they decide (decision 4). Claude does not push unless
   asked.
2. The owner makes the keystore with `keytool -genkeypair` (Claude gives the exact line: RSA 4096, a long
   validity, the alias), in their own terminal, and keeps it and its passwords in their password manager. The key
   signs every future update: a lost key means users must uninstall to update.
3. The owner sets the four secrets with `gh secret set` (`ANDROID_KEYSTORE_BASE64` from `base64 -w0`,
   `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`), typed or piped in their terminal.
4. Optionally the same four as `yapyap*` Gradle properties in `~/.gradle/gradle.properties`, for local signed builds.
5. A by-hand run (`gh workflow run android-release.yml`). Claude checks the run: the APKs, `apksigner verify`, the
   checksums file, and the artifact downloaded.

**Exit.** A green by-hand run whose artifact holds three signed APKs (arm64-v8a, x86_64, universal) and
`SHA256SUMS-android.txt`.

**Verify.** The run's log and artifact; `apksigner verify --print-certs` on a downloaded APK shows the owner's
certificate.

**Docs.** README (Releasing) if a step differed; plan.md Phase 9's "not run on GitHub" note.

## Phase I — Real-phone session: calls, soak, QR

**Goal.** What the emulator could not judge, judged on the owner's phone: how a call sounds, the earpiece,
headsets, the speaking ring; real networks and hours of Doze; the phone maker's background limits; the camera
scanning a QR.

**Who, where.** **The owner** with their phone on USB, and Claude driving adb and reading the logs. A desktop node
on the owner's machine. Best with a second person on the desktop for the calls.

**Depends on.** A, B, D (and F, if done); H, ideally, so the phone runs the release build it keeps.

**Read first.** plan.md Phase 8's "Left for the owner" and Phase 9's soak and "Left for the owner"; this file's
Ground rules (a real phone); `docs/webrtc-health.md` §1 as A and B left it.

**Steps.** Write each result into the Outcome as it comes.

1. **Install.** The release APK from H (or the debug build, said so); onboard against the desktop node, in a room
   with it; start the logcat capture (Ground rules). Note the phone's model, Android version and maker.
2. **Calls (30–60 min).** Earpiece: is the echo cancelled on the desktop's side, does the screen go off at the ear
   and come back. Speaker. Wired headset and Bluetooth, including switching mid-call and a headset that reconnects.
   Mute and deafen. The speaking ring (Phase D) while talking and silent: if it is wrong, the threshold is judged
   here and changed in a follow-up, with the levels seen. A call that rings with the phone locked, and in the
   periodic mode. Then the call's sound, judged by both sides.
3. **QR (if F is done).** Scan a desktop invite off the laptop screen with the phone's camera; onboard a second
   desktop instance with it.
4. **Soak, active (about an hour).** Walk out of Wi-Fi range and back (Wi-Fi → cellular → Wi-Fi), airplane mode for
   a minute, an app swipe-away from recents, and a reboot. After each one, a message both ways and a large file
   from the desktop, timed from the logs.
5. **Soak, passive (a day).** The owner uses the phone normally with the app always on. The desktop sends a
   message every hour or so, and the owner notes when each notifies. Then: did anything arrive late, did the
   service survive, and did the phone maker's battery manager kill the app (some makers do despite the exemption;
   see dontkillmyapp.com for the phone's maker).

**Exit.** The call items judged and written down; each soak case recovers without a restart; a list of what failed,
each either fixed in a follow-up phase added to this file or backlogged by the owner.

**Verify.** The Outcome's notes and the log extracts behind them.

**Docs.** This file's Outcome; plan.md Phases 8 and 9 (the owner's items done, pointing here); the roadmap's mobile
item; issues found go to the roadmap's technical debt with the owner's say.

## Phase J — Battery measurement

**Goal.** The always-on mode's battery cost is known (plan.md Phase 4's TODO), and so is whether each resume from
suspend reports `WOKE` and refreshes Tor (plan.md Phase 3's open question).

**Who, where.** **The owner**'s phone, overnight, unplugged. Two short sessions with Claude: one to set up in the
evening, one to read the results in the morning. Each is a fresh session working from this file.

**Depends on.** A and B (see Order). The phone may be the one from Phase I.

**Read first.** plan.md Phase 4's "Battery measurement (TODO)" procedure. This phase runs it as written there.

**Steps.**

1. **Evening.** The app installed and onboarded, a room open, always-on mode, the battery exemption granted.
   `adb shell dumpsys batterystats --reset`, then unplug, screen off, leave it. If someone can, the desktop sends
   now and then; note the times.
2. **Morning.** Plug in, and at once: `dumpsys batterystats > all.txt`, `dumpsys batterystats org.yapyap >
   yapyap.txt`, `dumpsys battery`. Claude reads them: hours on battery and the level drop, the app's estimated
   mAh and share, its CPU time, wake locks, Wi-Fi and mobile bytes, and time in deep idle. Then the night's
   `NETWORK_CHANGED` lines, looking for `change=WOKE` on resumes. Logcat's buffer won't hold a night unplugged, so
   this reads the log file: `run-as org.yapyap` on a debug build. On the release build, step 1 runs
   `adb logcat -G 16M` first (where the phone allows it) and step 2 dumps the buffer at once, or the `WOKE`
   question waits for a debug-build night.
3. If `WOKE` shows on most resumes, each one refreshes Tor, and the 30 s wake gap in `NetworkStateTracker` needs a
   rethink. Write that down as a follow-up phase here; don't fix it in this one.
4. Optional, another night: the periodic mode, for comparison.
5. Tune ping or keepalive cadence only on this evidence, and as its own follow-up phase.

**Exit.** The numbers recorded in plan.md Phase 4 (replacing the TODO) and here, with a verdict: acceptable, or a
follow-up phase named.

**Verify.** The dumps kept outside the repository; the numbers in the doc match them.

**Docs.** plan.md Phase 4 (the TODO resolved) and its status row; the roadmap's mobile item; `docs/transport.md`
if the `WOKE` finding changes what it says.

## Phase K — The first tagged release, and F-Droid

**Goal.** A tagged release on GitHub carries the signed Android APKs beside the desktop's, and the F-Droid
question is settled.

**Who, where.** **The owner**, with Claude preparing the commands, the release notes and any F-Droid metadata.

**Depends on.** H, and I passed (plan.md Phase 9's exit). Owner decisions 3 and 5.

**Read first.** `README.md` (Releasing), `.github/workflows/{android-release,desktop-release}.yml`,
`gradle.properties` (`appVersion`), plan.md Phase 9's Outcome (F-Droid readiness, the release race).

**Steps.**

1. Decision 3 (STUN). If the defaults change, that is a small change to `WebRtcBackendConfig` with its doc, made
   and checked before the tag.
2. `appVersion` bumped as the owner chooses, on `master`. The owner tags `v<appVersion>` and pushes the tag. Both
   release workflows run. If one fails on the release already existing (the race plan.md Phase 9 names), rerun it.
   Optionally fix the race: one workflow makes the release and the other waits for it.
3. Claude checks the release: the APKs, the checksums, and an install of the arm64 APK on the phone over the H build
   (same key, higher or equal `versionCode`).
4. Decision 5 (F-Droid). If yes: the metadata recipe for `fdroiddata` (one ABI per build, the `versionCode`
   scheme, the commit, the STUN explanation if kept, the prebuilt natives named). The owner opens the merge request
   from their GitLab account and answers the reviewers. Expect weeks; record the request's link here.

**Exit.** A public release with signed APKs that install over the H build; the F-Droid decision recorded, and the
merge request open if it was yes.

**Verify.** The release page; `apksigner verify` on a downloaded APK; the install on the phone.

**Docs.** README (install from releases); `.maister/docs/project/{roadmap,vision}.md` (the mobile item's state);
plan.md's status (phases 1–9 closed); this file's status.

---

## Not in this plan

- iOS: plan.md phases 10–13, on a Mac.
- Push wake-ups (UnifiedPush, FCM, APNs) and mobile video and screen share: plan.md §Future.
- Running the `:core` device tests (`androidDeviceTest`, 18) in CI on an emulator: possible with an emulator action,
  not asked for yet.
