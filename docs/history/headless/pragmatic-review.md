# Headless relay — pragmatic review

**Date:** 2026-12-18 **Branch:** `headless` (`git diff master...HEAD`, commits `334e69b5`..`33cc77a2`, H1–H7 and H9)
**Spec:** [plan.md](../../modules/headless/plan.md) and its "As built" notes **Reference:** [spaces cleanup](../spaces/review/cleanup.md)

Analysis only: no code was changed. Line numbers are from this checkout.

---

## Executive summary

**Status: mostly appropriate, with a few things to clean up.** The branch changes 139 files (+3372/−254), and about
1360 of those lines are production code. The `:headless` module is 370 lines in 5 files and adds no new library: the
control socket uses the JDK's Unix sockets and the QR uses `qrcode-kotlin`. For a 20–40-person network the design is
sized about right. It reuses existing paths: relay copies go through the outbox, "no direct path" goes through the
existing `UNAVAILABLE` reachability, the offered ICE server is three ordinary settings, and the relay rules sit behind
one role concept. Several steps made things simpler. The `EnqueueForRelay` side effect and the `relayMessage` flag are
gone, `JvmPlatform` takes its keyring as an input, and `LocalStoreReset` dropped its best-effort log.

What needs work is the kind of thing the spaces cleanup dealt with: one bug-shaped gap, two pieces of duplicated
logic, a parameter left dead by H4, some hand-rolled catch blocks next to the shared `guarded`, and a few local
oddities.

| Severity | Count | Ids          |
|----------|-------|--------------|
| Medium   | 4     | F1–F4        |
| Low      | 9     | F5–F13       |
| Nits     | 4     | N1–N4        |

Top three, in order: **F1** (a bad TURN username or credential kills the publisher; on Android it may crash the
app), **F2** (the audience filter wraps every device query and adds a second "which devices are relays" query), and
**F3** (two copies of the relay-eviction loop).

---

## Complexity assessment

- **Scale:** pre-release (v0.0.6), small trusted network, every device runs the same core
  (`.maister/docs/project/vision.md`). The standards favour correctness and simplicity over scale.
- **New concepts:** `DeviceRole` and `Audience` (router), `NoWebRtcTransport`, `FileKeyringSessionFactory`,
  `LogConfig`, `SetDeviceServices` with `DeviceService`, the `device_services` table, `IceServerSource`,
  `DeviceServicesPublisher`, and the `:headless` module (`RelayNode`, `ControlServer`, `RelayArgs`, `TerminalQr`).
  Each one maps to a decision in the plan. None of them is speculative, except that the wire has more
  forward-compatibility than any reader uses today (see "Checked and fine").
- **Mode branches:** `HEADLESS_RELAY` is checked in `NodeGraph` (media), `DefaultOrchestrator.completeSetup`,
  `OrchestratorFactory.jvm` (device type and log output), and through `DeviceType.HEADLESS` in `DefaultDagEngine` and
  the identity store. None of these spread into the routing services, which ask `DeviceDirectory`. That matches the
  plan's rule: "no relay branches spread through the layers".

---

## Findings

### F1 (Medium): an over-long TURN username or credential kills `DeviceServicesPublisher`

**Evidence**

- `core/src/commonMain/kotlin/org/yapyap/wiring/Settings.kt:110-141`. Only the urls setting checks anything, and it
  does so by building a throwaway object: `if (urls.isNotEmpty()) DeviceService.IceServer(urls, null, null) // refuses
  what the wire would refuse`. The username and credential settings only `trim()`, so nothing checks
  `MAX_CREDENTIAL_BYTES` (256).
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/identity/DeviceServicesPublisher.kt`. `start` runs
  `config.map { offered(it) }` and `projector.stateChanges.map { offered(config.value) }`. `offered()` builds
  `DeviceService.IceServer(...)`, and its `init` throws on a credential over 256 bytes. That happens in the flow
  operators, outside the `try` in `publishIfChanged`.
- The node scope is `CoroutineScope(SupervisorJob() + Dispatchers.Default)` with no handler
  (`DefaultOrchestrator.kt:87`).

**Why it is a problem:** a long credential (easy to paste into `userSettings.toml` or the advanced pane) is accepted
by the setting. The publisher coroutine then dies and the exception goes unhandled: on the JVM it prints to stderr,
and on Android the default handler takes the process down. Building an object only to see whether it throws is also
the kind of "weird exception" use the owner asked about.

**Fix:** give the rule a home and use it at the config boundary, as other configs do:

- Add `DeviceService.IceServer.problemOf(urls, username, credential): String?`, or a plain `requireValidIceServer`
  function beside the type. Both `IceServer.init` and `OrchestratorConfig.init` call it (when
  `iceServerUrls.isNotEmpty()`).
- `SettingFields` already turns an `IllegalArgumentException` from `writeValue` into a refusal (lines 78, 114, 149
  and 182), and `cfg.copy(...)` runs `OrchestratorConfig.init`. So all three settings are checked and the throwaway
  constructor goes away.
- `offered()` then cannot throw.

**Effort:** about 30 min, plus a settings test that refuses a 300-byte credential.

### F2 (Medium): the audience filter is a second call around every device query

**Evidence**

- `routing/router/RoutingTypes.kt:262-274` adds `getRelayDeviceIds()`, plus the interface defaults `getDeviceRole`
  (loads every relay id to classify one device) and `inAudience(devices, audience)`.
- Six call sites wrap a query in `ctx.devices.inAudience(ctx.devices.getAll…(x), Audience.USERS)`:
  - `OutboundMessenger.kt:53`
  - `TypingIndicatorDispatcher.kt:47`
  - `CallPresenceService.kt:58`
  - `SealRegistry.kt:594`
  - `PresenceService.kt:86` (once per account in a loop)
  - `DefaultRouter.kt:182`
- `DefaultIdentityStore.kt:61-69` adds two queries for the same fact in the same commit:
  `selectDeviceTypeById` (behind `IdentityReader.getDeviceType`, used by the DAG engine) and `selectDeviceIdsByType`
  (behind `getRelayDeviceIds`).

**Why it is a problem:** this is the "wrapper around an existing call" pattern. Every audience-aware read does two
queries, and the second is a scan of every `HEADLESS` device. The role question has two parallel answers
(`getDeviceType` on `IdentityReader`, `getRelayDeviceIds` on `DeviceDirectory`). It is also easy to forget the
wrapper at a new call site: the result silently includes relays.

**Fix:** make the audience part of the query:

- `getAllPeerDevicesForAccount(account, audience)`, `getAllPeerDevicesForAccounts(accounts, audience)` and
  `getAllActiveDeviceIds(audience)`, with no default, so every caller says which audience it means. The SQL gains
  `AND (:everyone OR device_type != 'HEADLESS')`. Callers that want relays included (`RelaySelectionPolicy`,
  `CandidateRequestCore`, the Tor link keeper at `DefaultRouter.kt:145`, `PingProvider`) pass `EVERYONE`.
- `DefaultIdentityStore` implements `getDeviceRole(deviceId)` as the one-row `selectDeviceTypeById` read.
- Delete `getRelayDeviceIds`, `inAudience` and `selectDeviceIdsByType`.

**Effort:** 1–2 h, mostly test doubles (`KeyStoreTestDoubles`, `RouterTestFixtures`).

### F3 (Medium): two copies of the relay-eviction loop in `DefaultPacketOutbox`

**Evidence:** `routing/store/DefaultPacketOutbox.kt:36-65` (`enqueueRelayCopy`, new in H2) and `:273-310`
(`pruneRelayOverCapacity`). Both read `getCacheSize`, walk `listRelayEvictionCandidates` collecting ids until the
overflow is freed, `deleteByPacketIds`, and log `OUTBOX_RELAY_EVICTED`. They differ only in what they do with the
result: one evicts in batches of 200 in its own transactions, the other loads every candidate inside the insert
transaction.

**Why it is a problem:** the plan says H2 uses "the current prune order". With two copies, a later change to the
order or the log will drift between them. This is the "one helper instead of copies" case from the spaces cleanup.

**Fix:** one private `evictRelayCopiesTo(maxBytes: Long): Int`, run inside a transaction:

- `pruneRelayOverCapacity(max)` = `transactionWithResult { evictRelayCopiesTo(max) }` plus the log.
- `enqueueRelayCopy` = `transactionWithResult { evictRelayCopiesTo(budget - size); insert(...) }` plus the log.

The batch-of-200 outer loop is not needed. At relay-pledge sizes the candidate rows are `(packet_id, blob_size)` pairs
from an index-ordered query, so one read is fine; the new path already does exactly that. While there, fix the
leftover 12-space indentation of `insert` (lines 77-109). Also replace its positional
`false, null, RelayBackup.NONE, null, RetryClass.STANDARD` arguments with named ones, because two adjacent nullable
positionals are easy to swap.

**Effort:** about 30 min; the existing H2 and prune tests cover it.

### F4 (Medium): `Platform.mediaNative(withSound)` became a dead parameter in H4

**Evidence**

- `wiring/NodeGraph.kt:143-146`: `if (mode == HEADLESS_RELAY) null else platform.mediaNative(withSound = mode ==
  NodeMode.FULL_CLIENT, …)`. `NodeMode` has only `FULL_CLIENT` and `HEADLESS_RELAY` (`OrchestratorTypes.kt:17`), so
  `withSound` is always `true` in production.
- `wiring/Platform.kt:32-34` still says "a relay gets none".
- `OrchestratorFactory.android.kt:60` ignores the parameter. Only the test platforms pass `false`, and they call
  `JvmMediaNative.audioModule(false)` directly anyway (`TestPlatform.kt:35`, `PlatformTestFixtures.jvm.kt:13`).

**Why it is a problem:** this is dead code with a stale KDoc, kept only by tests. The "production over tests" rule
says to drop it.

**Fix:**

- Use `Platform.mediaNative(config: MediaConfig)`.
- `JvmPlatform` calls `JvmMediaNative.audioModule(withSound = true)`.
- `audioModule(withSound)` keeps its parameter for the tests' silent module.
- The NodeGraph call loses its second mode check.

**Effort:** 15 min.

### F5 (Low): hand-rolled catch-and-log blocks next to the shared `guarded`

**Evidence**

- `DeviceServicesPublisher.publishIfChanged` uses `try { … } catch (e: Exception) { if (e is CancellationException)
  throw e; AppLog.warn(…, LogEvent.MAINTENANCE_FAILED, …) }`.
- `DefaultWebRtcBackend.offeredIceServers` (around `:307-319`) uses the same shape, logged as
  `LogEvent.SESSION_FAILED` for a failed local database read.
- `logging/Guarded.kt` is "the core's one catch-and-log shape" and carries a TODO to replace the remaining
  hand-rolled ones (concurrency standard).

**Why it is a problem:** this is new code in the old shape. The log events are also borrowed:

- `MAINTENANCE_FAILED`, although the publisher is not a maintenance task.
- `SESSION_FAILED`, although no session failed.

The spaces cleanup (L1) added a distinct event for exactly this kind of reuse. The catch in the WebRTC backend also
guards a local read that only fails when the database is broken; a session built without the offered servers then
hides that.

**Fix:** use `guarded(component, event, message, level = WARN) { … }` in both places, with their own events (for
example `DEVICE_SERVICES_PUBLISH_FAILED` and `OFFERED_ICE_SERVERS_UNAVAILABLE`). Keep the backend's fallback to the
configured servers, since the as-built note asks for it, but log it under its own event.

**Effort:** 20 min.

### F6 (Low): the wire carries a list, but storage keeps one row per kind

**Evidence:** `SetDeviceServices.services: List<DeviceService>`, up to `MAX_SERVICES` = 16 of any kinds
(`protocol/envelopes/DeviceServices.kt`, `GlobalEventPayload.kt:528-559`). Storage is
`PRIMARY KEY (device_id, service_kind)` with `INSERT OR REPLACE` (`8.sqm`, `Identity.sq:815-826`).

**Why it is a problem:** a list with two services of the same kind (from a newer writer, or a hand-built event) folds
as VERIFIED. The commit then keeps only the last of each kind, so what is stored differs from the committed event,
silently. That breaks "store, don't drop". It also makes `DeviceServicesPublisher`'s `getDeviceServices(local) ==
offered` comparison depend on the reader's `ORDER BY service_kind` matching the writer's order.

**Fix:** state the rule the table already assumes. `SetDeviceServices.init` requires distinct `kindWire` values, so a
duplicate is refused when decoded, as other malformed lists are ("a malformed one is a forgery of a known kind",
`global events.md`). Add a codec test. One server per device is already the as-built decision, and `IceServer` itself
carries a list of urls.

**Effort:** 15 min.

### F7 (Low): the "key file outside the data directory" check twice, plus path round trips

**Evidence**

- `headless/.../RelayArgs.kt:66`: `require(!paths.keyFile.startsWith(paths.dataDirectory))`.
- `core/src/jvmMain/.../OrchestratorFactory.jvm.kt:42-47`: the same `require` in `init`, written with
  `java.nio.file.Path.of(x.toString()).toAbsolutePath()` twice.
- `:58` repeats that conversion for `FileKeyringSessionFactory`.
- `Main.kt` converts the relay's `java.nio.Path`s to `kotlinx.io` paths, and the factory converts them back.

**Why it is a problem:** this is one rule in two places. `:headless` is the only caller that passes `keyFile`.
Because the factory's check sits in a constructor, a failure there is an uncaught `IllegalArgumentException` stack
trace from `runRelay`, while the CLI's check prints the usage.

**Fix:** keep the check in the factory, which is the core's invariant (guide §7). Drop the CLI copy, and let `main`
catch `IllegalArgumentException` from the factory the way it catches parse errors. In the factory, write one private
`fun Path.toNio()`. That is an extension on `kotlinx.io.files.Path`, a third-party type, so it is allowed; a plain
function works too. Add an import instead of the fully qualified names.

**Effort:** 15 min.

### F8 (Low): an orphaned KDoc in `RoutingTypes.kt`

**Evidence:** `routing/router/RoutingTypes.kt:227-234`. `DeviceDirectory`'s KDoc ("What the router may know about
accounts and devices…") now sits directly above `DeviceRole`'s KDoc, because H3 inserted the two enums between the
comment and the interface. So `DeviceRole` has two doc blocks and `DeviceDirectory` has none.

**Fix:** move the comment back above `interface DeviceDirectory` (`:250`).

**Effort:** 2 min.

### F9 (Low): the media and transport choice in `NodeGraph` checks the mode twice and asserts the impossible

**Evidence:** `wiring/NodeGraph.kt:143-176` and `:504-511`:

- `mediaNative` and `media` are both nullable.
- The transport branch tests `mediaNative == null || media == null`, which is one condition written twice so the
  compiler smart-casts both values.
- The runtime passes `media = checkNotNull(media)`, which can never fail: the runtime exists only in `FULL_CLIENT`,
  and media is null only in `HEADLESS_RELAY`.
- The plan (§4) put the direct-path choice "next to `torBackend`/`webRtcBackend` in `TransportBackends.kt`". As
  built it is inline, and the inline `IceServerSource` lambda makes it longer still.

**Why it is a problem:** this is not wrong, but it is the "special case bolted on" shape. The relay difference shows up
in three places in the graph.

**Fix:**

- Hold the pair in one nullable value: `private val media: DefaultMedia? = if (relay) null else
  DefaultMedia(platform.mediaNative(mediaConfig), …)`, with the engine read from that one value. One way is to keep
  `mediaNative` non-null-or-absent through a small local `MediaStack(native, media)` pair. Another is to give
  `DefaultMedia` an internal `engine` getter.
- Add `fun webRtcTransport(loopback, media, …): WebRtcTransport` in `TransportBackends.kt`, returning
  `NoWebRtcTransport()` when there is no media.
- In the runtime constructor, `checkNotNull` becomes `media!!`, or better, it moves inside an
  `if (mode == FULL_CLIENT && media != null)` so the compiler proves it. Pick whichever reads shortest; the aim is one
  relay branch.

**Effort:** 30 min.

### F10 (Low): control verbs dispatched as strings

**Evidence:** `headless/.../RelayNode.kt:33-45` matches `when (command) { ControlVerb.INVITE.word -> … else ->
"error: unknown command" }`. `RelayArgs.kt:68` does its own `ControlVerb.entries.firstOrNull { it.word == verb }`.

**Why it is a problem:** the vocabularies standard asks for an exhaustive `when` on the closed type, not on strings,
so a new `ControlVerb` should fail to compile where it is not handled. The word-to-verb lookup also exists twice in
spirit.

**Fix:** add `ControlVerb.of(word): ControlVerb?` in the companion, used by both `parseRelayArgs` and
`RelayNode.handle`. `handle` then does `when (ControlVerb.of(command)) { INVITE -> …; STATUS -> …; STOP -> …; RESET ->
…; null -> "error: …" }`.

**Effort:** 10 min.

### F11 (Low): the relay branch in `DefaultFrontierSnapshotProvider`

**Evidence:** `orchestrator/sync/DefaultFrontierSnapshotProvider.kt:31-32`, `roomRepository.roomsOfPeer(localDeviceId).toSet()
.let { rooms -> if (role == DeviceRole.RELAY) rooms.filter { it == RoomId.GLOBAL }.toSet() else rooms }`. For a
relay it then still walks every room of the account under `MAX_PING_ROOMS`.

**Why it is a problem:** the code is roundabout, and for a relay the answer is always GLOBAL, since the local account
is always ACTIVE there (as the comment above says).

**Fix:** `val own = if (role == DeviceRole.RELAY) setOf(RoomId.GLOBAL) else roomRepository.roomsOfPeer(localDeviceId).toSet()`.
Better still, return the GLOBAL frontier straight away for a relay, before the loop.

**Effort:** 10 min.

### F12 (Low): two mappings to `WebRtc.IceServer` and three shapes of the same server

**Evidence**

- `DefaultWebRtcBackend.iceServers()` and `offeredIceServers()` both do `map { WebRtc.IceServer(it.urls, it.username,
  it.password) }`.
- `NodeGraph.kt:165-169` maps `DeviceService.IceServer(urls, username, credential)` to
  `WebRtcIceServerConfig(urls, username, password)`.

**Why it is a problem:** this is mild. The two internal types are not quite twins: one is `@Serializable` local config
with a non-empty check, the other is a wire type with url-scheme rules. Merging them, as the twin-types cleanup did
elsewhere, would force wire validation onto local config, so keep both. Only the mapping is duplicated.

**Fix:** in `newSession`, `(config.value.iceServers + offered()).map { WebRtc.IceServer(it.urls, it.username,
it.password) }`, where `offered()` returns `List<WebRtcIceServerConfig>`: one mapping site.

**Effort:** 10 min.

### F13 (Low): copies in the packaging

**Evidence**

- The CDS `JAVA_OPTS` line (`-XX:SharedArchiveFile=… -XX:+AutoCreateSharedArchive -Xlog:cds=off`) appears three
  times: `Containerfile`, `yapyap-relay.service`, and `home-assistant/yapyap_relay/Dockerfile`.
- The add-on version `0.2.2` appears twice (`config.yaml` and the `FROM ghcr.io/…:0.2.2` tag), and nothing bumps them
  on a `v*` tag.
- The "Resolve the app version" step is now in three workflows (`android-release.yml`, `desktop-release.yml`,
  `relay-image.yml`).
- The unit's `ExecStart` repeats the CLI's default paths.

**Why it is a problem:** each copy is small, but the add-on version is a manual step that will be missed: the add-on
keeps pulling an old image.

**Fix:**

- Move the path-independent flags (`-XX:+AutoCreateSharedArchive -Xlog:cds=off`) into
  `applicationDefaultJvmArgs`, so `JAVA_OPTS` carries only the archive path.
- Either have `relay-image.yml` write the version into the add-on's two files, or note the manual bump in the plan's
  H6 entry.
- The workflow copy and the explicit paths can stay; the explicit paths are arguably clearer in a unit file.

**Effort:** 20 min.

### Nits

- **N1:** `GlobalEventProjector.kt:764`: `lastCommit == null || dev.servicesNodeId !=
  lastCommit?.devices?.get(...)`. The `?.` after the null check is redundant.
- **N2:** `orchestrator/sync/Audiences.kt` holds one function used by the folds, messaging and the call log, not by
  sync alone. The file name and package are fine to leave. If it moves, it belongs beside the orchestrator's other
  cross-cutting helpers.
- **N3:** `FoldDevice.servicesNodeId` has a `= null` default only so that the `AddDevice` construction need not name
  it. `signedPreKeyNodeId` has no default. Pass it explicitly for symmetry.
- **N4:** `RelayNode.invite` is written by `followOnboarding` outside the `lock` that guards it everywhere else. The
  race is harmless (a stale "no onboarding pending"), but either take the lock there or drop the lock's claim.

---

## Developer experience

- The relay runs with `./gradlew :headless:installDist` or `podman build`. There are no new tools, and the CLI is
  small and documented (`RELAY_USAGE`, the add-on's `DOCS.md`). This is good.
- The opt-in `OrchestratorRelayLoopbackTest` follows the existing loopback-test exclusion. This is fine.
- Friction points: F1 (a setting that is accepted, then crashes later) and F7 (a stack trace instead of a usage
  message from the relay CLI).

## Requirements alignment

The as-built notes in `plan.md` record each deviation, and each one makes things simpler:

- a `fun interface` instead of a `StateFlow` for `IceServerSource`;
- three settings instead of a config section and a runtime service;
- the publisher reacting to changes instead of publishing once at boot.

Gaps against the plan, not the subject of this review:

- `status` prints state, onboarding, Tor and boot progress. The plan (§10) also lists the account the relay belongs
  to, last seen per account, and pledge use.
- The relay pledge default is left to the owner, as agreed.
- H9's sponsor scenario and soak are not done yet.

## Context consistency

- **Dead code:** F4 (`withSound`). `IdentityStateChange.DeviceServicesChanged` has no consumer that matches it by
  type, but it is needed: it is what makes a commit that only changes services emit a change, so the identity service
  refreshes `offeredIceServerUrls` and the publisher re-checks. It stays.
- **Same thing done two ways:** F2 (two role queries), F3 (two eviction loops), F7 (two key-file checks), F10 (two
  verb lookups), F12 (two ICE mappings).
- **Inconsistent error handling:** F5.
- **Docs:** `global events.md`, `router.md` and `guide.md` were updated in the same changes. `Platform.kt`'s KDoc is
  stale (F4).

---

## Checked and found fine

- **H1 logging:** `LogConfig` is a platform input (the logger exists before the `ConfigStore`, as the plan decided).
  `AppLog.init` closes the logger it replaces. The reset closes the logger before the wipe and drops the best-effort
  "wiped" log. The new tests cover rotation, level and the output choice. The `fileCount == 1` branch in `rotate` is
  needed.
- **H2:** `MessageInbound.onRelayCopy` replaces the `EnqueueForRelay` side effect, and `relayMessage` is gone from
  `PacketOutbox.enqueue`, `OutboxProcessor.enqueueAndWake` and `BootstrapSender`: a net simplification. The
  `DECLINED` outcome for an oversized copy reuses the existing NACK vocabulary. `enqueueRelayCopyAndWake` has the same
  shape as `enqueueAndWake`.
- **H3:**
  - `DeviceRole` and `Audience` are not twins of `DeviceType`: they are a two-valued routing projection, and router
    vocabulary stays in the router.
  - Every `sendMessage` caller passes `audienceOf(payload)`. That is the deliberate cost of keeping the router blind
    to rooms (guide §3), so leave it.
  - The relay authoring rule is one check in one place (`DefaultDagEngine.kt:467`), placed after the GLOBAL early
    return.
  - The serve gate and the frontier role pass through the existing ports.
  - `completeSetup`'s `require` for relay mode is the same fail-fast shape as the state check right above it.
- **H4:**
  - `NoWebRtcTransport` is small and uses the existing `UNAVAILABLE` reachability path, with no router branch. It
    fails with `IllegalStateException` as `DefaultWebRtcBackend` does (`error("Unknown session …")`), so it adds no new
    failure vocabulary.
  - `FileKeyringSessionFactory` is minimal: an atomic rewrite, 0600, no new dependency, and the same "missing entry
    throws" contract as the OS keyrings.
  - `JvmPlatform(keyringSessionFactory, logConfig)` is the "inputs, not a second platform class" decision of §3.
- **H5:** 370 lines with JDK Unix sockets. `GuiApiBoundaryTest` was extended to cover `headless/src`, not copied.
  The terminal QR is one function. The automatic reset on `ONBOARDING_EXPIRED`/`SELF_BANNED`, while
  `INCONSISTENT_STORAGE` waits for an operator, is a sensible line.
- **H7:**
  - The fold branch mirrors `SetSignedPreKey` (author is the subject, live shadow device, last valid wins).
  - The commit replaces services only when `servicesNodeId` changed.
  - `tombstoneDevice` deletes the rows.
  - The readers' SQL takes only confirmed ACTIVE devices of ACTIVE accounts.
  - The `Unknown` service kind and the trailing `WireExtensions` (event-level and per `IceServer`) follow the
    project's forward-compatibility conventions (`MessageAttachment` carries the same).
  - Using kind 11 and leaving 9 and 10 for push is the agreed merge plan.
  - The migration is a plain `CREATE TABLE`, so no `foreign_key_check` dance is needed.
  - The GUI addition reuses `LabelValueRow` and `DeviceNames`, and its strings are single-line.
- **H6/H9:** the jlink module set is justified by `jdeps` in the plan. The JVM flags are marked as starting points to
  measure. The measurements are recorded with their limits (qemu RSS, CPU calibration not done yet).

## Open questions (spec, not pragmatism)

- `DefaultAccountService.lastDeviceRefusal` (`:185`) and `isFoldValidSuccessor` (`:199`) count any confirmed device,
  relays included. A user whose only other device is a relay can remove their last user device without the
  recovery-key gate. An account whose only device is a relay is accepted as a space or room handover successor, yet a
  relay can never author room content. The second pre-check is advisory, but the fold may apply the same rule. Worth a
  decision when relays meet the handover rules.
- `tombstoneAccount` leaves the account's devices' `device_services` rows in place. Readers filter them out, so
  nothing is visible, but `global events.md` says removal "clears" them. Either delete them there too or soften the
  doc.

---

## Recommended order

1. **F1:** shared IceServer validation in `OrchestratorConfig.init`, and remove the throwaway constructor.
2. **F2:** audience as a query parameter, one-row role read, delete `getRelayDeviceIds`/`inAudience`.
3. **F3** with **F4** and **F5:** one eviction helper, drop `withSound`, use `guarded` with distinct events.
4. The Low items (F6–F13) and nits, each beside whatever touches the same file. F8 and N1 take minutes.
5. `:core:jvmTest :headless:test :composeApp:jvmTest`, lint through IDEA, and one relay container start.

## Summary statistics

| Metric                                           | Now | After the fixes |
|--------------------------------------------------|-----|-----------------|
| Relay-eviction loops in `DefaultPacketOutbox`    | 2   | 1               |
| Queries answering "is this device a relay"       | 2   | 1               |
| `inAudience(getAll…(…))` wrapper call sites      | 6   | 0               |
| Hand-rolled catch-and-log blocks added           | 2   | 0               |
| Key-file location checks                         | 2   | 1               |
| Mappings to `WebRtc.IceServer`                   | 2   | 1               |
| Dead `withSound` parameter (interface + 3 impls) | 1   | 0               |

Estimated total effort: about half a day.

---

## Resolution (2026-12-18)

The owner asked for every finding to be applied; the open questions were settled as the review suggested.

- **F1 — done.** `OrchestratorConfig.offeredServices` (`@Transient`, built with the config) is the one place the
  three Services settings become a `DeviceService.IceServer`, so a value the wire would refuse makes the config invalid
  and `SettingFields` refuses the setting. The throwaway constructor in `Settings.kt` is gone, and the publisher reads
  `offeredServices`, so it cannot throw outside its guard. Test: `SettingsTest.iceServerSettings_…`.
- **F2 — done.** `getAllPeerDevicesForAccount`, `getAllPeerDevicesForAccounts` and `getAllActiveDeviceIds` take an
  `Audience` with no default and filter in SQL (`device_type IN :types`); `getDeviceRole` is the one-row
  `selectDeviceTypeById` read. `getRelayDeviceIds`, `inAudience` and `selectDeviceIdsByType` are deleted.
  `IdentityReader.getAllPeerDevicesForAccount` has the same signature, so the store implements one method.
- **F3 — done.** One private `evictRelayCopiesTo(maxBytes)` inside the caller's transaction serves
  `enqueueRelayCopy` and `pruneRelayOverCapacity`; `listRelayEvictionCandidates` lost its unused limit, `insert` is
  re-indented and called with named arguments.
- **F4 — done.** `Platform.mediaNative(config)`; the JVM platform asks `audioModule(withSound = true)`, the test
  platform keeps its silent module.
- **F5 — done.** Both blocks use `guarded` with their own events, `DEVICE_SERVICES_PUBLISH_FAILED` and
  `OFFERED_ICE_SERVERS_UNAVAILABLE`.
- **F6 — done.** `SetDeviceServices` refuses a list naming a kind twice (codec test added).
- **F7 — done.** The factory's check is the only one; `main` turns its `IllegalArgumentException` into the usage
  message. One private `nioPathOf` replaces the fully qualified conversions. The CLI test moved to
  `OrchestratorFactoryTest`.
- **F8 — done.** The KDoc is back on `DeviceDirectory`.
- **F9 — done.** `NodeGraph` holds one nullable `media`; `webRtcTransport(loopback, media, …)` in
  `TransportBackends.kt` returns `NoWebRtcTransport` without it (`DefaultMedia.engine` exposes the engine); the
  runtime is built only when `media` is there, so `checkNotNull` is gone.
- **F10 — done.** `ControlVerb.of(word)` serves the parser and an exhaustive `when` in `RelayNode.handle`.
- **F11 — done.** A relay's own rooms are `setOf(RoomId.GLOBAL)`.
- **F12 — done.** One `iceServers(servers)` mapping in the backend, over the configured plus the offered servers.
- **F13 — partly.** The CDS flags stay in `JAVA_OPTS`: the JVM refuses to start with `-XX:+AutoCreateSharedArchive`
  and no `-XX:SharedArchiveFile`, so they cannot move into `applicationDefaultJvmArgs` (each deployment names its own
  archive path). The manual bump of the add-on's version and image tag is recorded in the plan's H6 entry.
- **N1 — not applied.** `lastCommit` is a mutable property, so the compiler cannot smart-cast it after the null check;
  the line matches the account branch above it.
- **N2 — left** (the file is fine where it is). **N3 — done** (`servicesNodeId` has no default). **N4 — done**
  (`followOnboarding` takes the lock).
- **Open questions — done.** A relay does not count: the last-device recovery-key gate and the handover pre-check ask
  for `Audience.USERS`, and the global fold accepts an owner successor only when it holds an ACTIVE device that is not
  `HEADLESS` (`FoldDevice.deviceType`; `docs/modules/global events.md` §3). `tombstoneAccount` deletes the account's devices'
  `device_services` rows.
