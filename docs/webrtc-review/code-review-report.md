# Code Review Report

**Date**: 2026-12-03 **Path**: `webrtc-rewrite` vs `master` (`git diff master...HEAD` + uncommitted working tree +
untracked files)
**Scope**: all (quality, security, performance, best practices, standards in `.maister/docs/standards`)
**Status**: ⚠️ Issues Found (no critical issues)

## Summary

- **Critical**: 0 issues
- **Warnings**: 11 issues
- **Info**: 17 issues

Overall the rewrite is in good shape. The common Ktor backend is well structured: one writer of session state,
event handlers only `trySend` into queues drained by one coroutine each, `dispose()` cancels the session scope
before closing anything, `stop()` joins the drainers before it purges the queues, and the probe loop is tied to the
backend scope. The AV stub is gone from code: no `inviteCall`, `AvControlMessage`, `AV_DATA`, `addAvChannel` or
`WebRtcAvTypes` reference is left in `core/` or `composeApp/`. What is left falls into four groups:

1. One session-state contract bug (W1): a `CONNECTING` connection state on a live session.
2. Types and vocabulary from the old backend and AV era that lost their purpose (`WebRtcDataType`,
   `WebRtcDataFrame.source/target/dataType`, `WebRtcFileChannelEvent.Failed`, REJECT/CANCEL).
3. Standards: star imports, a hard-coded `stableLinkAfter`, and the test-task filter.
4. Stale docs and standards text.

---

## Critical Issues

None.

---

## Warnings

### W1. A `CONNECTING` connection state on a live session moves the transport to NEGOTIATING, and nothing moves it back

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/DefaultWebRtcBackend.kt:690`
- **Description**: The `pc.state` collector emits `WebRtcSessionEvent.Connecting` for every `CONNECTING` state,
  even when the envelope channel is already open. `Connected` comes only from the envelope channel's `Open`
  event (line 763), and that event does not fire again while the channel stays open. Two health paths can produce
  this sequence:
    - DISCONNECTED → `restartIce()` → CONNECTING → CONNECTED
    - network change → ICE restart → checking

  In both cases the transport records `NEGOTIATING` while `hasSession(peer)` is still true. This breaks the
  `WebRtcSessionState` contract (CONNECTED iff the envelope channel is open; replayed states are ground truth).
- **Impact**:
    - `disconnectedKeys()` sees CONNECTED → NEGOTIATING and calls `LinkKeeper.linkDropped`. With the new flap
      backoff, this records a failure for a link that is up.
    - Link-up reactions keyed on transitions to CONNECTED (outbox acceleration) never fire again for that session.
    - `sessionStatesOf(peer)` subscribers see a non-CONNECTED value. `handleRemoteOffer` already guards the same
      emit with `envelopeIsOpen()` (line 451); this collector does not.
- **Fix**: Guard the emit the way `handleRemoteOffer` does:
  `WebRtc.ConnectionState.CONNECTING -> if (!session.envelopeIsOpen()) emitSessionEvent(WebRtcSessionEvent.Connecting(peer))`.
  Optionally re-emit `Connected` on `ConnectionState.CONNECTED` when `session.envelopeIsOpen()`, so the state
  converges either way. Add a regression assertion to
  `networkSwitch_restartsIce_andKeepsTheSessionAndItsChannels`: the peer's state never leaves CONNECTED.

### W2. `WebRtcDataType` and `WebRtcDataFrame.dataType/source/target` lost their purpose

- **Locations**:
    - `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/types/WebRtcDataTypes.kt:5-15`
    - `DefaultWebRtcBackend.kt:290-291, 827, 1057-1068`
    - `DefaultWebRtcTransport.kt:240-246, 316-341`
- **Description**: With `AV_DATA` gone, `WebRtcDataFrame` only ever carries `ENVELOPE_BINARY`. File bytes use
  `WebRtcFileFrame` and never reach this type:
    - `dataType` is constant. `sendData` has to `require` it, and the transport keeps a dead `FILE_DATA` branch
      that logs "Ignoring FILE_DATA on the envelope data path".
    - On send, `source` is always the local device, and `sendData` only `require`s that. On receive, `target` is
      always the local device.
    - `WebRtcDataType` is also used as the channel-kind selector for `applyKind`, which is a different concept (channel
      options, not frame type).
    - `WebRtcDataFrame` is a `data class` with a `ByteArray` field and no `equals`/`hashCode`, unlike
      `WebRtcFileFrame`.
- **Fix**:
    - Replace `sendData(WebRtcDataFrame)` with `sendEnvelope(target: PeerId, payload: ByteArray)`.
    - Make `incomingDataFrames` a `Flow<WebRtcEnvelopeFrame(source, payload)>`, or emit `(PeerId, ByteArray)`
      straight to the transport.
    - Delete `WebRtcDataType`. Turn `applyKind` into two small functions (`envelopeChannelOptions(config)` /
      `fileChannelOptions()`) or a private `ChannelKind` enum inside the backend file.
    - Drop the `FILE_DATA` branch in `DefaultWebRtcTransport.handleIncomingFrame`.
    - Update `FileChannelInboxTest`, `FileChannelTransportTest` and `WebRtcTransportAndBackendSmokeTest`.

### W3. Star imports of `io.ktor.client.webrtc.*` in nine new or changed files

- **Locations**:
    - `DefaultWebRtcBackend.kt:3`
    - `core/src/commonMain/kotlin/org/yapyap/wiring/Platform.kt:3`
    - `core/src/jvmMain/kotlin/org/yapyap/transport/webrtc/engine/JvmDataWebRtcEngine.kt:4`
    - `core/src/jvmMain/kotlin/org/yapyap/wiring/OrchestratorFactory.jvm.kt:3`
    - `core/src/jvmTest/kotlin/org/yapyap/orchestrator/TestPlatform.kt:5`
    - `core/src/commonTest/kotlin/org/yapyap/testfixtures/PlatformTestFixtures.kt:3`
    - `core/src/jvmTest/kotlin/org/yapyap/testfixtures/PlatformTestFixtures.jvm.kt:3`
    - `core/src/iosTest/kotlin/org/yapyap/testfixtures/PlatformTestFixtures.ios.kt:3`
    - `core/src/androidUnitTest/kotlin/org/yapyap/testfixtures/PlatformTestFixtures.android.kt:3`
    - `core/src/commonTest/kotlin/org/yapyap/transport/webrtc/backend/FileChannelInboxTest.kt:3`
- **Description**: `standards/global/coding-style.md` ("No star imports in Kotlin") requires fully explicit
  imports. `.editorconfig` sets `ij_kotlin_name_count_to_use_star_import = 2147483647`, so these were typed by
  hand or pasted, not produced by the IDE. Most files only need `WebRtcEngine`.
- **Fix**: Replace each with explicit imports, e.g. `import io.ktor.client.webrtc.WebRtcEngine`. In the backend
  that means `WebRtc`, `WebRtcEngine`, `WebRtcPeerConnection`, `WebRtcDataChannel`, `WebRtcDataChannelOptions`,
  `DataChannelEvent` and `binaryOrNull`; in the JVM engine, `JvmWebRtc`, `MediaTrackFactory` and `WebRtcMedia`.

### W4. A session's open-waiters are never released when the session is disposed

- **Location**: `DefaultWebRtcBackend.kt:1005-1017` (`Session.dispose`), used by `awaitOpen` at `:880-883`
  from `sendData` (`:295-297`) and `sendFileFrame` (`:364-366`)
- **Description**: `dispose()` closes everything but leaves `envelopeChannelOpen` incomplete, and only resets the
  `fileChannelOpens` map (`fileChannelOpens.value = emptyMap()`) without completing its deferreds. A
  `sendData`/`sendFileFrame` waiting for a channel to open on a session that fails or closes then waits the full
  `channelOpenTimeout` (30 s). It finally fails with a misleading "did not open within" error, when the real
  failure (session gone) was known at once. For a large-file fetch this also delays the block list and the stall
  trigger.
- **Fix**: In `dispose()`:
    - `envelopeChannelOpen.completeExceptionally(IllegalStateException("Session closed for $remotePeer"))`
    - complete every deferred in `fileChannelOpens.getAndUpdate { emptyMap() }.values` the same way

  `awaitOpen` then rethrows at once. Alternatively, re-check `session.disposed` after the wait.

### W5. A glare rollback replaces `envelopeChannelOpen`, stranding anyone already waiting on it

- **Location**: `DefaultWebRtcBackend.kt:443-446`
- **Description**: After a polite rollback, a not-yet-open envelope channel is disposed and
  `session.envelopeChannelOpen` is replaced with a fresh `CompletableDeferred`. `awaitOpen` captured the old
  instance when it was called, so a send already waiting can never be released by the inbound channel's `Open`.
  It times out instead. The replacement is also unnecessary: the old deferred cannot be complete, because a
  completed deferred means the channel opened, and a closed open channel ends the session.
- **Fix**: Delete line 445 (`session.envelopeChannelOpen = CompletableDeferred()`) and keep the existing deferred;
  the inbound channel's `Open` completes it (line 760). Then `envelopeChannelOpen` can become a `val`.

### W6. `stableLinkAfter` is a literal inside `RouterConfig`'s keeper derivations, not a `RouterConfig` field

- **Location**: `core/src/commonMain/kotlin/org/yapyap/routing/router/RouterConfig.kt:319, 333`
- **Description**: `standards/architecture/config-and-limits.md` ("Four kinds of number") says local mechanics
  (timeouts, windows) are plain `RouterConfig` fields, outside the settings `FIELDS`. Every other
  `LinkKeeperConfig` value here comes from a field (`linkKeeperMinWait`, `linkKeeperRetryJitter`, …). This one is
  an inline `60.seconds`, duplicated in both keepers, and tests cannot override it.
- **Fix**: Add `val linkKeeperStableLinkAfter: Duration = 60.seconds` (KDoc: why 60 s) next to the other
  `linkKeeper*` fields, plus a `require(... > Duration.ZERO)`. Reference it from both `torLinkKeeperConfig` and
  `webrtcLinkKeeperConfig`.

### W7. A link that came up without the keeper noticing counts as "stable" when it drops

- **Location**: `core/src/commonMain/kotlin/org/yapyap/routing/link/LinkKeeper.kt:215-227` (`linkDropped`),
  `:240-245` (`seenConnected`)
- **Description**: `connectedAt` is set only from `open()`'s connected path or from a pass that happens to see
  `hasSession`. If the peer dialed us (an inbound WebRTC offer or Tor stream) and the link dropped before the next
  keeper pass, `connectedAt` is null. `linkDropped` treats null as stable and clears the backoff. An inbound link
  that flaps faster than `recheckInterval` is then re-opened at once, every time: the flap backoff
  (docs/webrtc-health.md §2) does not apply to it.
- **Fix**: Record the up edge where the down edge is detected. Collect the CONNECTED transitions (a
  `connectedKeys()` twin of `disconnectedKeys()`, or one collector over `sessionStates` that diffs both ways) and
  set `connectedAt = now` there. In `linkDropped`, treat `upSince == null` as "not stable" (record a failure), or
  at least leave the backoff alone. Add a `LinkKeeperTest` case: a peer whose link comes up from the remote side and
  drops within `stableLinkAfter` backs off.

### W8. Integration-test exclusion does not cover Kotlin/Native test tasks, but the live tests are now `commonTest`

- **Location**: `core/build.gradle.kts:162-181`;
  `core/src/iosTest/kotlin/org/yapyap/testfixtures/PlatformTestFixtures.ios.kt`
- **Description**: The live tests moved to `commonTest`:
    - `WebRtcInMemorySignalingIntegrationTest`
    - `DefaultRouterLiveIntegrationTest`
    - `FileSmallPushLiveIntegrationTest`

  They therefore compile for iOS too, where `testWebRtcEngine()`, `openTestMemoryDatabase()` and
  `testFileAccess()` are `TODO()`. The filter is `tasks.withType<Test>()`, which matches JVM and Android unit-test
  tasks but not `KotlinNativeTest` (`iosSimulatorArm64Test`, …). On macOS, `./gradlew check` would run them and
  fail with `NotImplementedError`. The KDoc also says "every Test task: jvmTest, android unit tests", which is
  accurate but misses this gap. The governance standard (testing/governance-tests.md) says live tests are opt-in
  everywhere.
- **Fix**: Configure the filter on `tasks.withType<AbstractTestTask>()` (it has `filter` via
  `AbstractTestTask.filter`), or add a second block for
  `tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>()`. Update the KDoc.

### W9. A malformed envelope frame kills the transport's WebRTC data collector for good (pre-existing, still present)

- **Location**:
  `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/transport/DefaultWebRtcTransport.kt:91-95, 316-323`
- **Description**: `handleIncomingFrame` throws `TransportException.WebRtcException.DecodeError` from inside the
  `backend.incomingDataFrames.collect { }` launched in `backendDataJob`. The exception ends that coroutine, which
  is a SupervisorJob child, so the scope survives but the collector does not. From then on, no envelope arriving
  over any WebRTC session reaches the router until the transport restarts. One buggy or malicious peer, or one
  truncated frame, is enough. This predates the branch, but the branch rewrote the surrounding code and this file
  is in scope.
- **Fix**: Catch inside the collector, log at `warn` with the source peer, and drop the frame:

  ```kotlin
  val envelope = try {
      BinaryEnvelope.decode(frame.payload)
  } catch (e: Exception) {
      AppLog.warn(...)
      return
  }
  ```

  Drop the now-unused `DecodeError` if nothing else throws it. Optionally close the session to the offending peer.

### W10. `start()` leaves the backend half-started if the engine factory throws

- **Location**: `DefaultWebRtcBackend.kt:120-126`
- **Description**: `this.localDevice = localDevice` is set before `engineFactory()`. If engine creation throws (missing
  natives, an unsupported platform), `localDevice` stays non-null. Every later `start()` then fails with
  "WebRTC backend is already started", and `stop()` has no scope to cancel. The backend cannot recover without a
  new instance.
- **Fix**: Build the engine and scope first, assign `localDevice` last, or reset `localDevice = null` in a
  `catch`/`finally` when `start` fails.

### W11. `stop()` racing a concurrent `openSession`/inbound offer can leak a session into the next start

- **Location**: `DefaultWebRtcBackend.kt:165-192` vs `:194-200`, `:398-410`, `:651-669`
- **Description**: `stop()` empties `sessions` with `getAndUpdate { emptyMap() }`, then later cancels the scope.
  Meanwhile a `createSession` already past its `requireNotNull(scope)` check can still add a session to the map.
  That session belongs to the cancelled scope, is never disposed, and its peer connection belongs to the engine
  being closed. After a restart, `openSession(peer)` returns early because `containsKey(peer)` is true, and the
  peer is unreachable over WebRTC until that stale entry is removed. The window is narrow, but restarts happen on
  reset and network recovery.
- **Fix**: Take `sessionCreation` in `stop()` around the swap
  (`sessionCreation.withLock { sessions.getAndUpdate { emptyMap() } }`).
  Add a `stopping` flag that `createSession` checks under the same lock. Also clear `sessions` again after
  `cancelAndJoin`, disposing anything left.

---

## Informational

### I1. `WebRtcFileChannelEvent.Failed` is never emitted

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/types/WebRtcFileTypes.kt:51-54`;
  consumer `routing/file/large/LargeFileMux.kt:69`
- **Description**: The new backend reports every file-channel end as `Removed`. `Failed(reason)` is dead
  vocabulary that only the consumer matches.
- **Suggestion**: Delete the variant and the `is ... Failed` arm, or emit it where a reason exists (a send failure
  on a file channel). Per `standards/global/minimal-implementation.md`, deleting is preferable.

### I2. REJECT/CANCEL signals and `WebRtcSessionEvent.Rejected` have no sender

- **Location**: `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/WebRtcSignal.kt:17-18`;
  `DefaultWebRtcBackend.kt:231-237, 526-542`; `DefaultWebRtcTransport.kt:152-166, 292-299`;
  `types/WebRtcSessionTypes.kt:127`
- **Description**: Nothing in `commonMain` emits `WebRtcSignalKind.REJECT` or `CANCEL` (`closeSession` does not
  signal the remote), so `Rejected`/`SessionPhase.REJECTED` for WebRTC is reachable only from a hand-crafted
  signal. Before the stub was deleted, this was the call-reject path in spirit; now it is receive-only.
- **Suggestion**: Decide whether `closeSession` should send CANCEL (it would speed up the remote's teardown over
  DTLS close). If not, remove REJECT/CANCEL from the wire enum, which is a plain pre-fleet wire change per
  `standards/protocol/envelope.md`, with a codec test update. Remove `WebRtcSessionEvent.Rejected` and the
  transport's REJECT logging with them.

### I3. Unused or unexercised envelope-channel reliability knobs in `WebRtcBackendConfig`

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/WebRtcBackendConfig.kt:25-27`
- **Description**: `orderedDataChannel`, `maxRetransmits` and `maxPacketLifeTimeMs` only shape the envelope
  channel. No code path or setting sets them; only `FileChannelInboxTest` does. They come from the webrtc-java
  backend's per-kind options. An unordered or lossy envelope channel buys nothing here (the outbox retries, and
  ACK means processed), and a user flipping them in TOML degrades delivery.
- **Suggestion**: Remove the three fields and the `init` check, and make the envelope channel reliable and ordered
  like the file channels. If they stay, add KDoc that states why.

### I4. Stale "JVM" wording in a now-common test

- **Location**: `core/src/commonTest/kotlin/org/yapyap/transport/webrtc/WebRtcInMemorySignalingIntegrationTest.kt:50`
- **Description**: The KDoc says "Two JVM peer stacks…", but the test is in `commonTest` and runs on whichever
  engine `testWebRtcEngine()` supplies.
- **Suggestion**: Change it to "Two peer stacks on the target's engine (`testWebRtcEngine()`)…".

### I5. The reachability-probe test sits in the signaling test class

- **Location**: `WebRtcInMemorySignalingIntegrationTest.kt:584-596` (`reachabilityProbe_findsHostCandidates`)
- **Description**: The probe has nothing to do with in-memory signaling. It is in this class only because this
  class is on the integration exclude list.
- **Suggestion**: Move it to a `ReachabilityProbeIntegrationTest` (opt-in, added to the exclude list) next to
  `ReachabilityProbeTest`.

### I6. "Native callback" wording in FileChannelInbox and its test

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/FileChannelInbox.kt:66-67`;
  `FileChannelInboxTest.kt:32, 142`
- **Description**: This is webrtc-java-era vocabulary. The backend now reacts to Ktor's
  `DataChannelEvent.BufferedAmountLow` and reads `WebRtcDataChannel.bufferedAmount`.
- **Suggestion**: Say "the channel's `BufferedAmountLow` event" and "the channel's live `bufferedAmount`". In the
  test KDoc, "driven the way the backend's channel event handlers drive them".

### I7. "Never polls" KDoc contradicts FileChannelInbox's 250 ms re-read

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/transport/WebRtcTransport.kt:74-75`;
  `backend/WebRtcBackend.kt:61`
- **Description**: The KDoc says the wait is backed only by the low-threshold callback and "the transport never
  polls". `FileChannelInbox.awaitBufferedBelow` also re-reads the live amount every `RECHECK` (250 ms), on purpose
  (FileChannelInbox.kt:65-70).
- **Suggestion**: Say "woken by the channel's `BufferedAmountLow` event, with a periodic re-read as a safety net
  (`FileChannelInbox`)".

### I8. Probe logs use session log events

- **Location**: `DefaultWebRtcBackend.kt:252-257, 261-271`
- **Description**: A failed probe logs as `LogEvent.SESSION_FAILED`, and a reachability change as
  `SESSION_STATE_CHANGED`. Per `standards/global/logging.md`, `LogEvent` is a typed closed vocabulary, and these
  are not session events, so operators filtering for session failures see probe noise.
- **Suggestion**: Add `LogEvent.REACHABILITY_PROBED` / `REACHABILITY_PROBE_FAILED`, or reuse a generic
  health/diagnostic event if one exists.

### I9. Unused loop variable and duplicated ICE-server mapping

- **Location**: `DefaultWebRtcBackend.kt:145` (`for (request in probeRequests)`), `:247` and `:655`
- **Suggestion**: Use `for (unused in probeRequests)` or `probeRequests.consumeEach { probeOnce() }`. Extract
  `private fun WebRtcBackendConfig.ktorIceServers() = iceServers.map { WebRtc.IceServer(it.urls, it.username, it.password) }`.

### I10. Symmetric-NAT detection groups reflexive candidates with no `raddr` together

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/ReachabilityProbe.kt:52, 70`
- **Description**: `base` is null when a srflx line has no `raddr`/`rport`. All such candidates fall into one
  `null` group, so two interfaces (e.g. Ethernet and Wi-Fi) with different public ports read as a symmetric NAT.
  The same happens when an engine reports `raddr 0.0.0.0 rport 0` (privacy-masked).
- **Suggestion**: Only group candidates with a real base:
  `reflexive.filter { it.base != null && !it.base.startsWith("0.0.0.0") }.groupBy { it.base }`. Add a
  `ReachabilityProbeTest` case for two srflx without `raddr`.

### I11. A rolled-back local offer can lose its renegotiation

- **Location**: `DefaultWebRtcBackend.kt:417-447, 571-578`
- **Description**: `maybeRenegotiateLocked` clears `renegotiationPending` when it creates an offer. If that offer
  is then rolled back (polite glare), and the offer carried an ICE restart or a new channel's SCTP need, the
  backend relies on the engine re-firing `negotiationNeeded` after returning to STABLE. The spec requires that,
  but it is unverified on Ktor's JVM engine. `handleRemoteOffer` never calls `maybeRenegotiateLocked` after
  answering.
- **Suggestion**: After a successful rollback, set `session.renegotiationPending.value = true`. At the end of
  `handleRemoteOffer`, once the answer is set and the state is STABLE, call `maybeRenegotiateLocked(session)`. It
  is a no-op when nothing is pending.

### I12. `renegotiationPending` is commented "guarded by signalMutex" but written outside it

- **Location**: `DefaultWebRtcBackend.kt:950-952, 721`
- **Suggestion**: Move the `renegotiationPending.value = true` at line 721 inside the `withLock` on line 722, then
  make it a plain `var` (it is only read and written under the lock), or fix the comment.

### I13. `JvmDataWebRtcEngine` imports webrtc-java through a transitive dependency

- **Location**: `core/src/jvmMain/kotlin/org/yapyap/transport/webrtc/engine/JvmDataWebRtcEngine.kt:3`;
  `core/build.gradle.kts:125-128`; `gradle/libs.versions.toml:26-27`
- **Description**: The code uses `dev.onvoid.webrtc.PeerConnectionFactory` directly, but webrtc-java is only on the
  compile classpath transitively through ktor-client-webrtc. The natives jar version (`webrtcJava = "0.16.0"`) is
  pinned by hand and must equal whatever Ktor resolves. A Ktor bump that moves webrtc-java silently mismatches the
  Java classes and the natives.
- **Suggestion**: Either declare `implementation(libs.webrtc.java)` (catalog entry with `version.ref = "webrtcJava"`)
  so Gradle aligns both, or add a dependency constraint / `strictly`. Mention the coupling in the catalog comment.

### I14. Long functions in DefaultWebRtcBackend

- **Location**:
    - `DefaultWebRtcBackend.kt:398-474` (`handleRemoteOffer`, ~77 lines)
    - `:735-795` (`onDataChannelEvent`, ~60)
    - `:672-728` (`subscribe`, ~57)
- **Description**: These exceed the ~50-line guideline (`standards/global/coding-style.md`, focused functions).
  The file is 1,096 lines.
- **Suggestion**:
    - Extract `rollbackForGlareLocked(session)` and `answerOfferLocked(session, offer)`.
    - Split `onDataChannelEvent` into `onChannelOpen`/`onChannelClosed`.
    - Consider moving `Session` to its own file (`WebRtcSession.kt`) and the ICE codec to `IceCandidateCodec.kt`, per
      `standards/backend/structure.md`.

### I15. ICE candidates that arrive before the offer are dropped

- **Location**: `DefaultWebRtcBackend.kt:506-509`
- **Description**: `handleRemoteIce` returns when no session exists. If the router ever delivers an ICE signal
  ahead of its OFFER (separate envelopes; ordering is not a documented guarantee), the candidate is lost. The
  connection usually still forms from later candidates or peer-reflexive ones.
- **Suggestion**: Document the ordering assumption, or buffer early candidates per remote for a short TTL.

### I16. Stale docs

- **`docs/av/design.md:25-27`**: "The transport has a call lifecycle stub (…) It is deleted". The stub is deleted
  on this branch. Rewrite in the past tense: "The transport had a call lifecycle stub …; it was deleted with the
  rewrite."
- **`docs/av/design.md:292-294`**: "webrtc-java 0.14 on Linux…". The engine now runs on webrtc-java 0.16.0.
  Re-check the encoder list and update the version.
- **`docs/av/plan.md:31, 36, 50`**: describes `JvmWebRtcBackend` and "Current backend (webrtc-java)" in the
  present tense. Fine as plan history, but the phase 2 heading should carry "(done)", matching the status line.
  The line "The direct `webrtc-java` dependency goes" should note that the natives stay as a `runtimeOnly`
  classifier dependency.
- **`docs/webrtc-health.md:15-16`**: "(the link keeper re-opens a dropped link at once)". With flap backoff that is
  only true for a link that was up ≥ `stableLinkAfter`. Point to §2 "Flap backoff".

### I17. Stale .maister docs and standards

- **`.maister/docs/standards/architecture/composition-root.md:24`**: "each platform … gives it a `Platform`
  (keyring, database driver, Tor and WebRTC backends, logger, config watcher)". This contradicts the new "Platform
  supplies primitives" section in the same file. Change it to "(keyring, database driver, network monitor, WebRTC
  engine, logger, config watcher, file access)", as guide.md §5 now says.
- **`.maister/docs/standards/build/gradle-conventions.md:7`**: "the few that exist (… webrtc-java 0.14.0) mirror
  catalog entries". The inline version is gone (`libs.versions.webrtcJava.get()`, 0.16.0). Remove webrtc-java from
  the list of hard-coded versions.
- **`.maister/docs/project/roadmap.md:48`**: "real WebRTC health (`TODO [Finishing touches]` in `DefaultRouter`)".
  The TODO is removed in the working tree and health steps 1–2 are implemented. Move it to done, or narrow it to
  statistics (webrtc-health.md §3).
- **`.maister/docs/project/roadmap.md:52`**: "AV/media: WebRTC session contracts exist; media tracks do not". The
  AV session contracts were deleted. Say "designed in docs/av/design.md; the transport has data channels only".
- **`.maister/docs/INDEX.md`**: the Tech Stack / Roadmap summaries should mention WebRTC health and
  `DirectLinkStatus` once the working-tree changes are committed (same-change rule,
  `standards/global/documentation.md`).
- **`.maister/docs/standards/testing/governance-tests.md` and `docs/transport.md` (Testing)**: the wording about
  thread-attach warnings still applies (Ktor's JVM engine wraps the same native library). No change needed.

---

## Metrics

- Max function length: ~77 lines (`DefaultWebRtcBackend.handleRemoteOffer`)
- Largest file in scope: `DefaultWebRtcBackend.kt`, 1,096 lines
- Max nesting depth: 4 levels (`onDataChannelEvent` → `when` → `when` → `if`)
- Potential vulnerabilities: 1 (W9: remote-triggerable denial of WebRTC envelope intake)
- N+1 query risks: 0
- Files reviewed: ~45 (wiring, transport/webrtc main + jvm engine, routing link/presence/router, orchestrator
  status, GUI banner, tests and fixtures, docs and .maister standards)

## Verified clean (focus areas with nothing to report)

- No remaining references to `JvmWebRtcBackend`, `inviteCall`/`acceptCall`/…, `AvControlMessage`, `AV_DATA`,
  `addAvChannel`/`removeAvChannel`, `WebRtcAvTypes`, `WebRtcBackendException`, or `avChannelEvents` in
  `core/`, `composeApp/` or the catalog. `webrtc-java` library alias removed from the catalog.
- Event handlers never suspend: `onDataChannelEvent` and the `pc.state` collector only `trySend` into
  `Channel.UNLIMITED` queues or launch on the session scope. Ordering is preserved by one drainer per queue.
- Teardown ordering: `Session.dispose` cancels its scope before closing channels and the connection, so explicit
  teardowns do not self-report. `stop()` drains envelope channels, disposes sessions, closes the inbox, then
  `cancelAndJoin`s the drainers before purging the queues, then closes the engine after the probe loop is
  cancelled.
- `sessions` copy-on-write map with `sessionCreation` serialising get-or-create; `endSession` removes only the same
  instance (`===`).
- Platform refactor: `Platform` holds only primitives (`keyringSessionFactory`, `networkMonitor`, `driverFactory`,
  `webRtcEngine`, `logger`, `configFileWatcher`, `fileAccess`). Backends and loopback choice are in common wiring
  (`TransportBackends.kt`), and `LoopbackTransport` is threaded through `DefaultNodeAssembler` → `VaultGraph` →
  `NodeGraph`, matching guide.md §5 and composition-root.md.
- Public API: `DirectLinkStatus` is added to both `PublicApiSurfaceTest` and `GuiApiBoundaryTest`. The GUI's
  `when` over it is exhaustive with no `else`, and it is reset on `DefaultOrchestrator` reset.

## Prioritized Recommendations

1. W1: guard the `CONNECTING` emit for live sessions. This is a session-state contract bug that also feeds false
   flaps into the new backoff.
2. W9: stop a malformed frame from killing WebRTC envelope intake.
3. W4 + W5: release open-waiters on dispose; drop the deferred replacement on rollback.
4. W7: record the CONNECTED edge so inbound flaps back off too.
5. W2 + I1 + I2 + I3: remove the old-era vocabulary (`WebRtcDataType`, frame source/target/dataType, file
   `Failed`, REJECT/CANCEL, reliability knobs).
6. W3, W6, W8: standards compliance (explicit imports, a `RouterConfig` field, a native test filter).
7. W10, W11: make start/stop robust.
8. I4–I17: wording, docs and .maister standards cleanup.
