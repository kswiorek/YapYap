# Code Review Report: AV streams (`av-streams` vs `master`, plus working tree)

**Date**: 2026-12-04 **Path**: `git diff master...HEAD` (151 files) + uncommitted changes (10 files) + untracked
`GlibMainLoop.kt`, `NativeFailureTest.kt`
**Scope**: all (quality, security, performance), with emphasis on native lifetimes/concurrency, layering, call service,
WebRTC backend, DefaultMedia, Compose call views **Status**: ⚠️ Issues Found (one critical native-lifetime defect class)

Grounded in `.maister/docs/INDEX.md`, `standards/backend/concurrency.md` (native teardown rule),
`standards/frontend/gui-boundary.md`, `standards/frontend/state.md`, `standards/architecture/*`, `docs/modules/av/design.md`.
webrtc-java 0.16.0 and ktor-client-webrtc 3.6.2 sources were checked where a finding depends on library behaviour.

## Summary

- **Critical**: 1
- **Warnings**: 10
- **Info**: 9

What is good: the layering holds (media sits between transport and orchestrator; ArchitectureTest, PublicApiSurfaceTest
and GuiApiBoundaryTest were updated together); the GUI goes through `runtime.calls` / `runtime.media` only; received
streams start disabled and are switched on only for call members we hear or watch; `CallPresence` decode has bounds
and `requireFullyRead`; one sender per role (the uncommitted change) fixes the msid-randomisation and the
detach-after-replace problem cleanly; `DefaultMedia.stop()` and `DefaultMicTest.release()` follow the
join-before-dispose rule.

---

## Critical Issues

### C1. Statistics poll races native `peerConnection.close()` (exactly the crash class the concurrency standard names)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/DefaultWebRtcBackend.kt:449-452`
  (`stats`), called from `core/src/commonMain/kotlin/org/yapyap/routing/call/CallMediaRouter.kt:117-120,136`;
  teardown at `DefaultWebRtcBackend.kt:1255-1272` (`Session.dispose`).
- **Description**: `stats()` reads `session.disposed` and then calls `session.peerConnection.getStatistics()` with no
  lock. The caller is the router's audio-level loop (every `callStatsInterval`, for every connected call peer), a
  coroutine outside the session's scope. `Session.dispose()` cancels and joins only the session scope, then closes the
  connection under `signalMutex` — which `stats()` never takes. A session that fails/closes/is replaced while a poll is
  in flight (ICE failure, link keeper repair, `stop()`) calls `close()` on one thread while `getStatistics()` runs in
  libwebrtc on another. The check-then-act on `disposed` does not help (TOCTOU).
- **Risk**: native abort/segfault (`audio_send_stream.cc` race checker, as already seen with the mic test), during
  ordinary call teardown and network flaps. The standard: "stop and join every coroutine that may call into it from
  another thread, such as a statistics poll; cancelling alone is not enough".
- **Fix**: make the read and the close mutually exclusive. Simplest: take the session lock in `stats`:
  ```kotlin
  override suspend fun stats(peer: PeerId): WebRtcConnectionStats? {
      val session = sessions.value[peer] ?: return null
      val report = session.signalMutex.withLock {
          if (session.disposed.value) null else session.peerConnection.getStatistics()
      } ?: return null
      return WebRtcStatsParser.parse(report)   // parse outside the lock
  }
  ```
  If holding `signalMutex` during a stats read is too coarse, give `Session` a small read/close guard (in-flight counter
  or a dedicated `nativeMutex`) that `dispose()` acquires before `peerConnection.close()`. Add a live test that polls
  stats while a session is torn down repeatedly.

---

## Warnings

### W1. Remote tracks: queued native calls and GUI sinks can outlive the connection that owns the track

- **Location**: `DefaultWebRtcBackend.kt:1259-1272`;
  `core/src/commonMain/kotlin/org/yapyap/media/DefaultMedia.kt:193-195,255-266`;
  `composeApp/src/jvmMain/kotlin/org/yapyap/gui/media/VideoView.jvm.kt:32-49`.
- **Description**: The stated contract (DefaultMedia KDoc, `MediaTracks.remoteEnded` KDoc) is that a remote track is
  freed with its connection and `remoteEnded` is called "before the connection is freed". But `remoteEnded` only
  removes the map entry; it does not wait for (a) `track.enable(...)` calls already queued on the media queue by
  `setStreamEnabled`/`remoteAdded`, nor (b) the GUI's `VideoView`, whose sink stays on the native track until the
  `Ended` event travels backend queue → `CallMediaRouter.inboundStreams` → `DefaultCallService.recompute` →
  `current` → recomposition → `onDispose { removeSink }`. `dispose()` closes the connection immediately after.
  If `close()` frees receiver tracks (as the code assumes), queued `enable` and the GUI's `removeSink` hit freed native
  memory. If it does not (ktor wraps a fresh `receiver.track` per event and never disposes it), each remote track is a
  native leak instead. Either way the ownership is not what the KDoc says.
- **Fix**: make `remoteEnded` a barrier: `suspend fun remoteEnded(stream)` that removes the entry under the lock, then
  queues a no-op marker and awaits it (so every earlier native call on that track has run) before the backend closes
  the connection. For the GUI, do not hand raw remote tracks to composition without a lifetime signal: e.g. have
  `Media` own the sink (`Media.render(stream, onFrame)` returning a handle the media service detaches in
  `remoteEnded`), or let `remoteEnded` detach all sinks it registered. Decide (and document) whether remote wrappers
  must be `dispose()`d.

### W2. Local self-view sink vs `track.dispose()` on two threads (unsynchronised `IdentityHashMap`)

- **Location**: `VideoView.jvm.kt:47-48`; `core/src/jvmMain/kotlin/org/yapyap/media/JvmMediaNative.kt:212-224`;
  triggered by `CallViews.kt:197,352-354` (camera self-view, the new screen-share preview) and `VoicePane` camera test.
- **Description**: webrtc-java's `VideoTrack.dispose()` iterates its `sinks` `IdentityHashMap` and calls
  `removeSinkInternal` for each; `removeSink` removes from the same map. Turning the camera/share off queues the close
  on the media queue (IO thread) while recomposition removes the `VideoView` on the UI thread. The map is not
  synchronised: concurrent use can double-`removeSinkInternal` the same native sink (double free) or throw
  `ConcurrentModificationException` inside `dispose()` (caught by the queue as an `Exception`, so `super.dispose()`
  never runs and the track leaks). Usually dispose wins by a frame, so this is intermittent.
- **Fix**: same remedy as W1: sinks attached and removed on the media queue (or under DefaultMedia's lock), and
  `closeSource` detaches them before `track.close()`.

### W3. Cancelled opens leak a live camera/microphone (privacy)

- **Location**: `DefaultMedia.kt:89-119` (`openMic`), `121-154` (`open`); callers `VoicePane.kt` `CameraTestSection` /
  `MicTestSection` (`LaunchedEffect(wanted, …)`), `CallController.toggleCamera/shareScreen`.
- **Description**: the open runs on the queue and registers the source (`addLocal`) regardless of the awaiting caller.
  If the caller is cancelled while awaiting (user presses Stop, leaves the settings pane, changes camera/quality, the
  controller scope ends), `opened.await()` throws and nobody ever learns the `LocalSourceId`: the camera (LED on) or
  microphone stays open until node stop.
- **Fix**: on cancellation of the await, close whatever the queue produces:
  ```kotlin
  try { opened.await() } catch (e: CancellationException) {
      opened.invokeOnCompletion { (opened.getCompleted() as? OpenResult.Opened)?.let { closeSource(it.source) } }
      throw e
  }
  ```
  (likewise for `openMic`).

### W4. Mic test connects off the media queue and may be released after the engine is disposed

- **Location**: `DefaultMedia.kt:211-243`.
- **Description**: `DefaultMicTest.connect` (two `createPeerConnection`s, `addTrack`, full negotiation) runs in
  `withContext(nativeContext)`, i.e. concurrently with the queue, not on it. A concurrent `stop()` can set `closed`,
  drain the queue and call `native.close()` (engine + factory dispose) while `connect` is creating connections on that
  engine. Then `kept == false` and `test.release()` is called on the caller's thread after the engine is gone, closing
  two connections on a disposed factory. `release()`'s own KDoc says it runs "once, from media's native queue".
- **Fix**: run `connect` as a queued call (it is native work), and on `!kept` queue the release instead of calling it
  directly — or check `closed` under the lock before connecting and have `stop()` wait for in-flight mic-test setups.

### W5. A non-`Exception` failure kills the media queue and hangs its awaiters

- **Location**: `DefaultMedia.kt:55-68` (catches `Exception` only), `89-108`, `121-142`, `156-175`.
- **Description**: webrtc-java reports native failures as a plain `java.lang.Error`. `nativeFailureAsException` wraps
  only `source.start()`; `createAudioSource`, `createVideoTrack`, `setEnabled`, `setRecordingDevice` etc. can still
  throw `Error`. That escapes the per-call `try`, so the `CompletableDeferred` is never completed (caller of
  `openMic`/`open`/`listScreens` suspends forever — `join` would hang holding `ownMutex`), and the queue coroutine
  ends: every later `later{}` still returns `true` but nothing ever runs (mute silently stops working). The failure
  also propagates into the node scope.
- **Fix**: complete the deferreds in `finally`/`catch (Throwable)` paths, and have the queue loop catch the plain
  `Error` class the same way `nativeFailureAsException` does (or wrap every native call in it).

### W6. Mute and remote-disable share a serial queue with slow device opens

- **Location**: `DefaultMedia.kt:183-195,255-261`, `JvmMediaNative.kt:101-157,169-190`.
- **Description**: `setSourceEnabled` (mute, push-to-talk release) and the initial `enable(false)` of a newly received
  track wait behind any queued camera open, screen listing, portal-backed screen open, or recording-device restart.
  During that time a muted microphone keeps transmitting and a newly received track (enabled by libwebrtc by default)
  plays — including while deafened. `remoteAdded` is called by the backend, never by the GUI, so the "never on the
  caller's thread" reason does not apply to it.
- **Fix**: disable a received track synchronously in `remoteAdded` (`MediaStreamTrack.setEnabled` is cheap and
  thread-safe), and give enable/disable a fast path (apply immediately under the lock, still ordered relative to
  close via a per-source state check), keeping only open/close/device switches on the slow queue.

### W7. Call-media reconcile can miss a session replacement and never re-attach

- **Location**: `CallMediaRouter.kt:84-90,196-206`.
- **Description**: `attached` is keyed by `PeerId` and invalidated only when a device drops out of the CONNECTED set.
  `sessionStates` is a `StateFlow` and the pipeline adds `conflate()`, so a fast close → re-open → CONNECTED (session
  repair, link keeper) while a reconcile is running (e.g. `attachTrack` waiting on a busy `signalMutex`) is seen as
  "still connected": the router believes the sources are attached on the new session, which has no senders. Audio
  silently stops one way until routes change.
- **Fix**: key `attached` by session identity — expose a session generation/epoch in `WebRtcSessionState` (or have
  the backend emit a per-session id) and drop `attached[device]` when it changes.

### W8. `GlibMainLoop.close()` can hang node stop forever

- **Location**: `core/src/jvmMain/kotlin/org/yapyap/media/GlibMainLoop.kt:19-33,36-44` (untracked file).
- **Description**: `g_main_loop_run` sets `is_running = TRUE` on entry, so a `g_main_loop_quit` issued before the new
  thread reaches `run` is lost. `start()` returns as soon as the thread is started; a `close()` right after (screen
  open fails, or node stops shortly after the first share) quits too early and `thread?.join()` (no timeout) blocks
  `JvmMediaNative.close()` — and with it `NodeGraph.stop()` — indefinitely.
- **Fix**: quit from inside the loop's context (`g_main_context_invoke`/`g_idle_add` a quit callback), or wait in
  `start()` until `g_main_loop_is_running` is true before returning; and `join` with a timeout as a backstop.

### W9. Recording/playout device switch leaves capture stopped on failure

- **Location**: `JvmMediaNative.kt:169-190`.
- **Description**: with `active`, the module is stopped, the device set, then `initRecording()/startRecording()`
  called. If init/start throws (device busy, unplugged between listing and use), the exception is logged by the queue
  and recording stays stopped: the call goes silent with no user-visible state. Same for playout.
- **Fix**: on failure, restore the previous device and restart, and surface the failure (return a result the GUI can
  toast, per the "refusals are values" rule).

### W10. Call log re-reads the whole room history on every page build and every call change

- **Location**: `core/src/commonMain/sqldelight/org/yapyap/persistence/Message.sq:172-192`
  (`selectRenderableCallNodes`), `MessageRepository.kt:504-507`, `DefaultMessagingService.kt` `callLog`/`refreshCalls`
  (called from `buildItems`, on every local/remote `Call` node, and on every live-call set change).
- **Description**: no `LIMIT`/window, and no index on `(room_id, payload_type)`, so each read scans every message of
  the room via `messages_room_display_order_idx` plus the recursive removal-era CTE, then parses every `Call` node.
  Every device join/leave appends a node, so a busy voice room grows without bound and every page load pays for all of
  it.
- **Fix**: bound the read to the loaded window plus the call that straddles its edges (the reader only needs nodes back
  to the opening `Joined(first)` of the earliest visible line), and add a partial index
  `CREATE INDEX messages_room_calls_idx ON messages(room_id, created_at_epoch_seconds, message_id) WHERE payload_type = 'CALL'`.

---

## Informational

1. **Room-switch races in auto-leave** — `DefaultCallService.kt:446-449` (`onRoomChange`) and `434-438`
   (`enforceSingleDevice`) check the current room outside `ownMutex`, then `leaveLocked`/`leave` leave whatever call is
   current; if the user joined another room in between, the new call is left. Re-check `own.roomId` inside `ownMutex`.
2. **Unbounded/poisonable presence fields** — `SystemPayload.CallPresence` (`SystemPayload.kt`) bounds only signs:
   `intervalMillis` up to `Int.MAX` makes a participant unexpirable (~62 days × 2.5), and one presence with a far-future
   `sentAtMillis` makes all later presence from that device "stale" (`DefaultCallService.kt:383-386`) — also after a
   real clock step backwards. Clamp the interval on receipt (e.g. ≤ a config max) and reset `lastSentAt[handle]` on
   `LoggedOff` and on expiry.
3. **`CallLogWriter.write` is not isolated per member** — `CallLogWriter.kt:54-56`: one failing `sendMessage` cancels
   the other members' sends (unlike `CallPresenceService.sendPresence`). The pull path recovers, but wrap each send.
   It also runs under `ownMutex` in `join`/`leave` together with `openMic`, so a slow DB/queue delays leave.
4. **Stored scope** — `DefaultCallService.start(scope)` keeps `scope`, `jobs`, `refreshJob` as fields
   (`DefaultCallService.kt:132-151,195`), which the concurrency standard ("structured children, not stored scopes")
   discourages. `join` before `start` silently gets no refresh job (peers expire us). Consider a `runIn`-style
   child-of-scope shape like the router services.
5. **`CallController.showCameras` diffing a stale snapshot** — `CallController.kt:201-206`: each call launches a
   separate
   coroutine that diffs against `current.value`; quick successive calls (camera on/off, view closing) can interleave
   and leave a camera watched that is no longer shown (the peer keeps sending video). Feed a `MutableStateFlow` and
   apply it in one collector, as already done for `transmit`.
6. **Per-frame allocation in `VideoView`** — `VideoView.jvm.kt:34-46`: a new `ByteArray(w*h*4)` plus a Skia image per
   frame on libwebrtc's decode thread (~250 MB/s of garbage at 1080p30) and no drop when the UI is behind. Reuse a
   buffer (double-buffer) and skip conversion while the previous frame has not been drawn.
7. **Ended events lost on backend stop** — `DefaultWebRtcBackend.stop()` disposes sessions (queueing `Ended` events),
   cancels the drainers, then discards `remoteStreamQueue`; `CallMediaRouter.inboundStreams` keeps stale entries if
   the transport ever restarts without the router. Emit them before cancelling the drainers, or clear inbound streams
   when the transport stops.
8. **Media leaks on failed construction / failed stop** — `NodeGraph.kt:123-124` builds `JvmMediaNative` (factory +
   audio module) in a field initializer; an exception later in construction, or `router.stop()` throwing before
   `media.stop()` (`NodeGraph.kt:484-490`), leaves the native stack undisposed. Use `try/finally` in `stop()`.
9. **`Media` hands raw ktor tracks to the GUI** — `Media.localTrack/remoteTrack` return `WebRtcMedia.Track`, making
   `:composeApp` depend on ktor-client-webrtc internals (`getNative()`) and putting native lifetimes in composition
   (root cause of W1/W2). Accepted by design §8.5, but worth revisiting with the sink-handle API suggested in W1.

### Style nits (brief)

- `DefaultMedia.kt:3`, `MediaNative.kt:3`, `Media.kt:3`, `DefaultMicTest.kt:3`, `MediaTracks.kt:3`,
  `JvmMediaNative.kt:19-20`, `TransportBackends.kt:3`: star imports (`io.ktor.client.webrtc.*`) — coding-style
  standard bans them (existing backend file already does this; worth fixing together).
- `DefaultMedia` uses `kotlinx.coroutines.internal.SynchronizedObject` under `@OptIn(InternalCoroutinesApi::class)`;
  prefer `kotlinx.atomicfu.locks` or a plain `Mutex`-free design — internal API may change between coroutine releases.
- `CallViews.kt` new imports `call_share_preview`/`call_share_hide_preview` are out of alphabetical order.
- `CallMediaRouter.opening` never removes completed jobs (harmless; `isActive` guards it).
- `JvmMediaNative.release` catches `Error` broadly (also OOM); narrow to the plain `Error` class like
  `nativeFailureAsException`.

---

## Metrics

- Largest new functions: `DefaultWebRtcBackend.handleRemoteOffer` (~90 lines), `DefaultCallService.recompute` (~35),
  `CallLogReader.read` (~50)
- Max nesting depth: 4 (`CallLogReader.read`, `DefaultCallService.switchStreamsLocked`)
- Potential native-lifetime/concurrency defects: 5 (C1, W1, W2, W4, W8)
- Privacy-relevant: 2 (W3 leaked camera/mic, W6 mute latency)
- N+1 / unbounded query risks: 1 (W10)

## Prioritized Recommendations

1. C1: serialize `stats()` with `Session.dispose()` (lock or in-flight guard) and add a teardown-under-poll live test.
2. W1/W2: define remote/local track lifetime end to end — barrier `remoteEnded`, sinks owned by the media service and
   detached before close; then decide whether remote wrappers must be disposed.
3. W3/W5: close orphaned opens on caller cancellation; make the queue survive and complete deferreds on `Error`.
4. W6: disable received tracks synchronously; fast-path mute.
5. W4, W8: move mic-test connect onto the queue; fix the GLib quit-before-run hang.
6. W7: session generation in `sessionStates` so reconcile re-attaches after a repair.
7. W9, W10, then the info items.

## Resolution (2026-12-04)

What was done about each finding, in the same change as this report.

| Finding                         | Outcome                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
|---------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| C1 stats vs close               | Fixed: `DefaultWebRtcBackend.stats()` takes the report under the session's `signalMutex`, as `dispose()` runs, and parses outside it.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| W1 remote tracks after close    | Resolved, checked in webrtc-java 0.16.0 and Ktor 3.6.2 source: a received track is a raw pointer the wrapper holds without a reference, and closing the connection ends the track without freeing it, so a late `enable` or sink removal is harmless. Disposing one ourselves would release the connection's reference (a later crash), so the core never does. What did leak was renderers: a sink removal skipped for an ended stream. Renderers are now the core's (`Media.showVideo`), removed on `remoteEnded` and on a source's close. Found on the way: `RTCPeerConnection` has no `dispose()` in 0.16.0 and its `close()` never releases the reference Java holds, so each closed connection appears to leak its native stack (read from source, not measured): a library issue to check in a newer webrtc-java. Settled by webrtc-java 1.0.2: `close()` frees the native connection once no call is running on it. |
| W2 sinks vs dispose             | Fixed: the GUI no longer touches native tracks. `Media.showVideo(id, frames)` returns a `VideoSubscription`; the core adds and removes the sink on the media queue, in order with closes, and removes it itself before a close or a stream's end.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| W3 cancelled open               | Fixed: queued opens go through `onQueue`, which hands a result whose caller stopped waiting to an `abandon` step that closes it (camera, microphone, mic test). Test: `open_callerCancelled_closesTheCameraOpenedForNobody`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| W4 mic test off the queue       | Fixed: the mic test connects on the media queue; a test `stop()` will not end is released there, before the engine goes.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| W5 `Error` ends the queue       | Fixed: `failingAs` treats webrtc-java's plain `Error` as a failure everywhere on the queue (the JVM-only `nativeFailureAsException` is gone). Test: `open_nativeError_returnsFailed_andLaterCallsStillRun`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| W6 mute behind slow work        | Fixed: a received track is switched off as it arrives (`remoteAdded`, on the connection's thread), and `setSourceEnabled` flips a local source directly under the media lock (a source leaves the books before its close is queued, so it cannot meet a closed track). Received streams are still enabled through the queue (see W1).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| W7 merged session replacement   | Fixed: `WebRtcSessionState.connection` numbers each `CONNECTED`; the router drops its books for a device whose connection number changed. Test: `sessionReplacedUnseen_newConnectionNumber_reattachesTheSource`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| W8 GLib quit lost               | Fixed: `close()` repeats the quit until the loop thread ends.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| W9 failed device switch         | Fixed: capture/playout restarts in a `finally`, on the old device if the switch threw.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| W10 call log scan               | Fixed: index `messages_room_payload_order_idx (room_id, payload_type, created_at, message_id)`. Existing databases get it only when recreated (no migrations yet).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| Info 1 leave outside `ownMutex` | Fixed: the single-device rule and member removal check and leave under `ownMutex`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| Info 2 presence clocks          | Partly: presence older than the last by more than its lifetime (2.5 intervals) counts as a clock change, not as stale; `lastSentAt` is forgotten on log-off. `intervalMillis` is not clamped (no number to clamp to; members are trusted).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| Info 5 `showCameras`            | Fixed: one collector in `CallController` watches exactly the shown cameras, from the call's own state. Test: `showCameras_shownAccount_watchedOnce_andHiddenOneStopped`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| Info 6 per-frame allocation     | Fixed: a `VideoFrame` converts only on demand (`writeBgra`); the desktop `VideoView` converts one only once the last was drawn, into a buffer it keeps.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| Info 7 ended events on stop     | Fixed: `DefaultWebRtcBackend.stop()` hands the stream ends its sessions' disposal queued to subscribers before the drainers go.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| Info 8 media on failed stop     | Fixed: `NodeGraph.stop()` stops media in a `finally`. A failure during construction still leaves the native stack (not changed).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| Info 9 raw tracks to the GUI    | Fixed: `localTrack`/`remoteTrack`/`changeSinks` left `Media` for `showVideo`; ktor-client-webrtc is now `implementation` in `:core`, and `:composeApp` has no Ktor or native media type.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| Info 3, 4                       | Not changed: the call-log fan-out matches the messaging service's; the stored scope is left for later.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| IDE warnings                    | Fixed in the branch's files (unused values, empty `while` bodies, `Long` delays, an unresolved KDoc link, a redundant `suspend`). Style: the `io.ktor.client.webrtc` star imports are explicit now; `SynchronizedObject` stays (used elsewhere in the project).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
