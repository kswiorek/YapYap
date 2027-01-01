# Headless relay plan

Status: built and merged, apart from the open items in §12 (H6, H9 and the update checks). The "As built" notes there
win over the design text. Settled with the owner on 2026-12-18.

A headless relay is an always-on YapYap node with no GUI (a Raspberry Pi Zero class board with 1 GB of RAM, a VPS, a
home server) that keeps the network reachable: it stores and forwards for others, serves the global chain, and can
offer network services (STUN/TURN now, a push gateway once push lands). It runs the same core as every other device.
Differences exist only where they buy real savings and stay contained (wiring, the platform, one launcher module); no
relay branches spread through the layers.

## 1. Where the code stood before

Already there:

- `NodeMode.HEADLESS_RELAY` and `DeviceType.HEADLESS` (on the chain in `AddDevice`). In that mode `NodeGraph` builds
  every component but the GUI runtime (`runtime = null`), and the router declines space offers.
- Newcomer onboarding and the recovery responder run in every mode; `Orchestrator.onboarding` is the lifecycle a CLI
  drives (`OnboardingProvider` already logs every transition for headless operators).
- `userSettings.toml` with its watcher, the settings registry, and `runtimeDefaultsFor(DeviceType.HEADLESS)`.
- The relay storage pledge (`relayStoragePledgeBytes`, split by `fileRelayShare`): files are held to their budget at
  admission (`RelayDoor` → `admitRelay`); relayed messages only by the hourly prune (§7).
- `qrcode-kotlin` (`QRCodeProcessor`) is pure Kotlin; the GUI's `inviteQrModules()` already reduces an invite to a
  module grid.
- ARM natives: `sqlite-jdbc` (willena, SQLCipher) ships `Linux/aarch64`, `arm`, `armv6`, `armv7`; kmp-tor's
  `resource-exec-tor` ships `linux-libc/aarch64` and `armv7`.

Missing: a launcher (the only entry point is `composeApp/main.kt`, always `FULL_CLIENT`); WebRTC and the media stack
are built unconditionally; `java-keyring` needs a desktop Secret Service; relays get the same fanout as user devices
(the `LocalSetup` TODO); logs grow forever; ICE servers are hard-coded.

## 2. Decisions

1. **A `:headless` module** next to `:core` and `:composeApp`: JVM only, no Compose. It holds the launcher, the CLI,
   the control socket, the terminal QR renderer, the systemd unit and the jlink packaging. It reaches the core only
   through the public entry types (`OrchestratorFactory`, `Orchestrator`), like the GUI.
2. **No WebRTC on a relay.** Wiring builds a `NoWebRtcTransport` and no media stack in `HEADLESS_RELAY`; the packaged
   relay leaves `webrtc-java`, its natives, Compose, `java-keyring` and JNA off the classpath. Peers never try to open a
   direct link to a relay.
3. **A plain key file instead of the OS keyring** on a relay. On an unattended board an unlocked OS keyring would need
   its unlock secret on disk anyway, so it adds moving parts and RAM without adding protection.
4. **A relay is a device of its owner's account**, added with an ordinary `AddDevice`. The owner keeps the account key;
   the relay holds only its device keys, and any member can add one without switching accounts. Relays are left out of
   the fanouts they do not need through one router concept, the device role (§5). A relay never authors room content.
5. **Relay message copies are held to the pledge at admission**, like files (§7).
6. **Logs rotate on every platform** and have a configurable level (§8).
7. **Network services are device-scoped typed chain records**: one `SetDeviceServices` event, starting with
   `IceServer`; the push gateway joins it when push merges (§9). Credentials published there are readable by every
   member, by design: every device may need them.
8. **A Unix control socket** for the few runtime commands (§10). All settings come from config files.

## 3. The `:headless` module

- `settings.gradle.kts`: `include(":headless")`. Plugins: Kotlin JVM + `application`; depends on `:core`, with
  `exclude(group = "dev.onvoid.webrtc")`, `exclude(group = "com.github.javakeyring")`, `exclude(group =
  "net.java.dev.jna")`, and on `qrcode-kotlin`.
- Entry point `org.yapyap.headless.main`: parses the few CLI verbs (§10), builds
  `OrchestratorFactory(dataDirectory, NodeMode.HEADLESS_RELAY, …)` and runs it in the foreground (`run`), or talks to a
  running node over the socket (every other verb).
- The JVM `OrchestratorFactory` already takes the mode; in `HEADLESS_RELAY` it gives `JvmPlatform` the file keyring (§6)
  and a logger without duplicate console output (§8). `Platform` stays internal to `:core`; no second platform
  class is needed, because the relay's differences are the keyring and the logger output, which become `JvmPlatform`
  constructor inputs.
- Governance: the `:headless` sources join the GUI boundary check (`GuiApiBoundaryTest` scans them with the same
  allow-list, or a sibling test does), and `PublicApiSurfaceTest` keeps the core surface closed.
- **Check early:** the stripped classpath works only while nothing loads a class that names a missing library. Smoke
  test the packaged relay (setup, run, onboarding, a relayed message) on the stripped classpath; if class verification
  ever reaches `JvmMediaNative` or `JavaKeyringSessionFactory`, move their construction behind a small factory class
  of their own so `JvmPlatform` no longer names them.

## 4. No WebRTC on a relay

- **`NoWebRtcTransport`** (routing never knows the difference): implements `WebRtcTransport`; `reachability` reads as
  unavailable, so `directLinkStatus` is `UNAVAILABLE` and the WebRTC link keeper never becomes ready; `open` fails at
  once; incoming signals are dropped; no session states, streams or envelopes ever appear. Large-file fetches and calls
  fail fast through their existing failure paths (a relay never starts either: it has no rooms and no runtime).
- **Wiring:** `NodeGraph` picks the direct path by mode. In `HEADLESS_RELAY` it builds `NoWebRtcTransport` and neither
  `platform.mediaNative(...)` nor `DefaultMedia`; `media.stop()` in `stop()` follows. The choice lives next to
  `torBackend` in `TransportBackends.kt` (`webRtcTransport`, given the node's media or none). `Platform.mediaNative`
  is simply never called in relay mode.
- **Peers leave relays out** of `webRtcLinkKeeper.targets` (device role `RELAY`, §5), so they never spend Tor
  signaling round trips on offers a relay would drop.

## 5. The relay as a device: device role and audiences

The relay joins its owner's account (`SetupIntent.AddDeviceToExistingAccount`, `DeviceType.HEADLESS`). After the
fold confirms it, the stand-in account folds into the owner's as for any added device. It has no runtime, so it never
appends to a room; the only events it authors are GLOBAL ones (its signed-prekey rotation, the `AddDevice` it relays
for a recovering device, its own `SetDeviceServices`).

The router cannot treat GLOBAL specially: it never branches on a room. So the orchestrator chooses, and the router
only filters devices:

- **`DeviceRole { USER, RELAY }`** — router vocabulary. `DeviceDirectory` reports a device's role
  (`DeviceType.HEADLESS` → `RELAY`, every other type → `USER`).
- **`Audience { USERS, EVERYONE }`** — on `MessageCarrier.sendMessage(target, payload, audience)`. The router fans out
  to the account's devices whose role the audience includes. The orchestrator derives the audience from the payload's
  room in one place: GLOBAL → `EVERYONE`, every other room → `USERS`. Callers today: the global projector, the room
  projector, `DefaultMessagingService`, `CallLogWriter`, `DefaultRoomHistoryPush`, `DefaultSyncCoordinator`.
- **Always `USERS`, with no parameter:** typing indicators, call presence, file seals (attachments and profile media),
  space offers, and the WebRTC link keeper's targets.
- **No file requests:** a relay fetches and serves no files of its own (`NoFileRequests`), profile media included. App
  versions before 0.4.0 know no audiences and send relays every room message, whose attachments it must not fetch.
- **Frontiers:** `FrontierSnapshotProvider.latestRoomFrontiers(account, role)` — the router passes the role of the
  device it pings; for `RELAY` the orchestrator answers with GLOBAL only. Without this, a relay would see every room of
  its account, create provisional rows and sync them all.
- **Serve gate:** a sync request from a `RELAY` device is served GLOBAL only (the router passes the requester's role
  to `SyncPayloadProvider`, the orchestrator decides). This keeps a stolen relay from pulling its owner's history.
- **Sync candidates:** unchanged. A relay asked for a room it does not hold answers `DECLINED`, which already rules it
  out for that sync; relays stay good candidates for GLOBAL syncs.
- **Authoring rule (DAG verification):** a node in any room other than GLOBAL whose author device is `HEADLESS` is
  `REJECTED`. A stolen relay cannot post as its owner.
- **Authoring rule (global fold):** of what a `HEADLESS` device signs in GLOBAL, only `SetSignedPreKey`,
  `SetDeviceServices` and an `AddDevice` carrying an account-key signature (a recovery it passes on) have an effect.
  Everything else is stored `VERIFIED` and ignored, so a stolen relay cannot use its owner's admin rights, hand the
  network over, or add a device that could read the owner's rooms. Docs: `docs/modules/global events.md` / `docs/modules/room events.md`.
- **Setup:** `LocalSetup` resolves its TODO: a relay's only setup path is `AddDeviceToExistingAccount`; genesis, new
  account and recovery are refused in `HEADLESS_RELAY` (a lost relay is removed and a new one added).
- **Push (when it merges):** the `wake` hint planned for `sendMessage` and `audience` travel together as one small
  send-options value. Relays have no push target and receive only `EVERYONE` traffic, so they never trigger a wake.

The GUI shows a relay as a device of its owner (Settings → devices, the sponsor dialog already names `HEADLESS`); no
roster or picker changes are needed, because the relay is not an account.

## 6. Key file

- `FileKeyringSessionFactory` in `core/jvmMain` implements `KeyringSessionFactory`: one file of `(service, account) →
  secret` entries, rewritten atomically (write a temp file, fsync, rename), mode 0600, owned by the service user.
- It lives **outside the data directory** (guide §7: a reset wipes the data directory and boot clears orphaned keys):
  default `/var/lib/yapyap-keys/keyring` with the data directory at `/var/lib/yapyap/data`; both paths are launcher
  options.
- Trade-off, stated in the setup docs: whoever has the whole SD card has the keys; the database encryption still
  protects a copied data directory alone.

## 7. Relay message copies held to the pledge

- Today `messageRelayBudgetBytes` is enforced only by `PacketStoreMaintenance.pruneRelayOverCapacity`, run every
  `maintenanceInterval` (1 hour): relay copies can exceed the pledge for up to an hour by whatever arrives meanwhile.
- Change: storing a relay copy evicts in the same transaction until the copy fits (soonest-to-expire relay rows first,
  the current prune order), and declines it when it cannot fit, as the file side does. Done through
  `PacketOutbox.enqueueRelayCopy` and `MessageInbound.onRelayCopy` (the `EnqueueForRelay` side effect is gone). The
  hourly prune stays: a pledge lowered in the settings can still leave the total over.
- Docs: `docs/modules/file/design.md` §15 calls the message side "per-row LRU"; it evicts by expiry. Fix the wording.
- Relay defaults: `runtimeDefaultsFor(DeviceType.HEADLESS)` gets a relay-sized pledge (the "relay-profile presets"
  deferred in `docs/modules/file/design.md` §18). The value is the owner's call, taken from the target SD card sizes; it is
  not invented here.
- Not in the pledge, by design: the relay's own database (GLOBAL history, sessions, dedup) and its logs (§8).

## 8. Logs (every platform)

`FileAppLogger` today writes one `logs/yapyap.log` forever, at `DEBUG`, checking for and opening the file for every
line, and also prints every line to the console.

- **Rotation by size:** `yapyap.log`, `.1`, `.2`; the size and file count are config values (local mechanics, plain
  config fields outside the settings list); the oldest file is deleted.
- **Level:** a config value; `INFO` by default, `DEBUG` in the dev profiles (`--loopback`/`--keyring-ns`).
- **One sink** kept open; every line is flushed to the OS at once (no fsync, so the page cache batches the disk writes
  and no timer thread is needed). `AppLog.init` closes the logger it replaces; a reset closes it before the wipe.
- **Relay output:** console only (journald rotates and caps it) or file only, never both; a config value picks it.
- **Ordering (decided):** the logger is built before the `ConfigStore` exists, so its `LogConfig` is a platform input
  chosen by the factory, not a settings field: INFO, or DEBUG through the factory's `debugLog` (default on in the dev
  profile, a launcher option on a relay); 10 MB × 3 files; a relay writes to the console only.

## 9. Device services on the chain

### 9.1 `SetDeviceServices`

- **Event:** `GlobalEventPayload.SetDeviceServices(services: List<DeviceService>, unknownExtensions)`, the next free
  `GlobalEventKind` after the push kinds (push P1 takes 9 and 10 on `mobile`; agree the number when the branches meet).
- **Trust model:** that of `SetSignedPreKey` — the author device is the subject; valid iff the author device is
  `ACTIVE` and unsealed at its fold position; the last valid event per device in canonical order wins; it replaces the
  device's whole list; an empty list withdraws everything; removing or banning the device (or its account) clears its
  services.
- **`DeviceService`**, a closed vocabulary with a wire kind byte and a length-prefixed body, so unknown kinds
  round-trip:
    - `IceServer(urls: List<String>, username: String?, credential: String?)` — urls `stun:`, `turn:` or `turns:`;
      sizes and counts bounded by protocol constants; checked when decoded.
    - `Unknown(kind: Byte, body: ByteArray)` — stored and re-encoded verbatim, ignored by readers.
    - `PushGateway` — see §9.3.
- **Storage:** `device_services(device_id, service_kind, body)`, primary key `(device_id, service_kind)`, owned by
  the orchestrator (`orchestrator/identity`), written only by the global fold's commit (a merge, per
  `backend/events.md`); readers decode `body` with the protocol codec. A new service kind is a new codec variant, not a
  migration. Guide §4 table row in the same change; migration per the persistence standard.
- **Credentials** are readable by every member, as intended: TURN credentials exist to be used by every device.
  Short-lived coturn credentials (`use-auth-secret`) can come later if a network wants them.

### 9.2 Using ICE servers

- The WebRTC backend's ICE list becomes the published `IceServer`s of active devices plus the configured fallback
  (today's hard-coded Google STUN in `WebRtcBackendConfig.iceServers`).
- The transport may not import the orchestrator: it declares a port (`IceServerSource`, a `StateFlow` of servers, next
  to `MediaTracks` in `transport/webrtc/port`), the orchestrator's identity side implements it from `device_services`
  and the global projector's state changes, and wiring connects them. New sessions use the current list.
- **Registering** *(redesigned 2026-12-23)*: every device, a desktop and a relay alike, reads what it hosts from
  `services.toml` in its data directory, one table per service:

  ```toml
  [iceServer]
  urls = ["turn:relay.example:3478"]   # stun:, turn: or turns:
  username = "…"
  credential = "…"

  [pushGateway]                        # docs/modules/mobile/push-notifications.md §2.4
  projectId = "…"
  applicationId = "…"
  apiKey = "…"
  senderId = "…"
  serviceAccount = '''{ … }'''
  ```

  *Owner:* "keeping the service data inside the settings is a bad idea and it should get a separate file instead", and "I
  don't like those weird exceptions that almost everything works the same, but this one thing uses a completely different
  separate structure".
    - **One path:** `DefaultHostedServicesStore` reads, checks and watches the file; `DeviceServicesPublisher` publishes
      `SetDeviceServices` whenever the committed list differs from it, in every mode. Only the writer differs: the desktop's
      Settings → Services (`HostingService`), a relay's owner with an editor, or the Home Assistant add-on's `run.sh`.
    - **Whole or not at all:** a mistake anywhere in the file, an unknown name included, is logged, and nothing is published
      or withdrawn until it is mended. A missing file means no services. The file is taken
      only once it has stayed the same for a second, so one that is still being copied withdraws nothing.
    - **Secrets are in it in plain text.** The app and the add-on write it readable by the user alone; an owner who
      puts it there by hand does the same, and makes it the relay's user's own:
      `sudo install -o yapyap -g yapyap -m 600 services.toml /var/lib/yapyap/data/`.
    - **Saving in the form writes the file anew,** without the comments in it.
    - **A reset the relay does by itself** (an expired invite, removal from its account) keeps this file and
      `userSettings.toml`; `reset --yes` and the app's reset delete them.
    - The settings of v0.4.0 (`[Services]` in `userSettings.toml`) are not read any more: enter the server once again. The
      add-on's options stayed, so a Home Assistant relay carries on by itself.
- The coturn install itself is separate and optional (distribution package plus a config template in the `:headless`
  docs); a relay that runs coturn simply lists it. On Home Assistant it is an add-on of its own
  (`home-assistant/yapyap_turn`): it needs the host's network, which the relay does not.

### 9.3 The push gateway as a device service

As built when `mobile` and `headless` merged (2026-12-23): `PushGateway` is entry kind 2 of `SetDeviceServices`, and
`DeviceServicesPublisher` publishes it beside the ICE server, from the `[pushGateway]` table of `services.toml` (§9.2). The
import file is gone. A relay forwards UnifiedPush by default (`forwardUnifiedPush` in `userSettings.toml`). To push
through FCM it needs a Firebase project and its service-account key, which Home Assistant takes in two options of the
add-on ([`../mobile/push-notifications.md`](../mobile/push-notifications.md) §2.4).

## 10. CLI and control socket

One process: `yapyap-relay run` is the node, in the foreground under systemd. Every other verb is a client of its
control socket.

- **Socket:** a Unix domain socket in the data directory (`control.sock`, mode 0600), through the JDK's
  `UnixDomainSocketAddress` with `ServerSocketChannel`/`SocketChannel` (no new library). Line-oriented text commands and
  replies. Recreated after a reset (a reset wipes the data directory except `app.lock`, and the owner's files on one the relay does by itself).
- **Verbs:**
    - `run` — start the node. On `SetupRequired` it starts the add-device onboarding at once and logs the invite.
    - `invite` — while onboarding is pending, print the invite as a terminal QR (half-block characters over
      `QRCodeProcessor`, quiet zone, error correction M as the GUI uses) and as text, for the sponsor to scan or paste.
    - `status` — orchestrator and onboarding state, Tor status, the messages held for others and those delivered since
      the start (`Orchestrator.relayStatus`; each is also one INFO log line, `RELAY_MESSAGE_HELD` and
      `RELAY_MESSAGE_DELIVERED`). Not built: the account it belongs to, last seen per account, files in the pledge.
    - `stop` — stop the node cleanly.
    - `reset --yes` — the orchestrator's reset; the node then waits for setup again.
- Everything else is configuration (`userSettings.toml` and `services.toml` plus the relay's launcher options); no interactive prompts.

## 11. Fitting into 1 GB

- **JVM, not Kotlin/Native.** At 1 GB a tuned JVM fits, and the native route would mean a new SQLCipher driver,
  keyring and packaging for one target.
- **Budget, to be measured on the board:** Tor is the biggest single process (tens of MB, more with many circuits);
  the JVM heap is capped. Every number below is a starting point for a measurement, not a setting to ship
  unmeasured (the measured-values ground rule).
- **JVM options:** `-XX:+UseSerialGC`, a capped `-Xmx` and `-XX:MaxMetaspaceSize`, a smaller `-Xss`, a capped
  `-XX:ReservedCodeCacheSize`, and an AppCDS archive for start-up time.
- **Runtime image:** jlink with only the modules `jdeps` reports for the stripped classpath (no `java.desktop`), as the
  desktop release already does with its curated runtime.
- **64-bit OS required** (aarch64); 32-bit ARM is not a target.
- **Target to verify:** 1 GB, and the relay should still run at about 600 MB; H9 checks both in containers.
- **SD card:** log rotation (§8), the pledge (§7), SQLite in WAL mode as everywhere; no other periodic writes added.

## 12. Phases

Each phase is its own commit with tests per the testing standards; docs in the same change.

- [x] **H1 — Logs.** Rotation, level, one buffered sink, console/file choice (§8). Tests: rotation at size, oldest
  deleted, level filter, no duplicate console output when off.
- [x] **H2 — Relay message pledge at admission.** §7. Tests: a copy that does not fit evicts soonest-expiring relay
  rows in the same transaction or is declined; own outbox rows are never touched; the doc wording fixed.
- [x] **H3 — Device role and audiences.** `DeviceRole`, `Audience`, `DeviceDirectory` role, fanout filters, frontier
  and serve-gate role, WebRTC link-keeper filter, the authoring rule, `LocalSetup` relay setup path (§5). Tests per
  path (negative-test discipline): a `USERS` send skips relay devices, `EVERYONE` includes them, a relay's ping carries
  GLOBAL only, a relay's sync request is served GLOBAL only, a relay-authored room node is `REJECTED`, relays are never
  WebRTC targets.
- [x] **H4 — Relay wiring.** `NoWebRtcTransport`, no media stack in `HEADLESS_RELAY`, `FileKeyringSessionFactory`,
  `JvmPlatform` inputs (§4, §6). Tests: key-file round trip and atomic rewrite; a loopback relay node boots, onboards
  as an added device, relays a message between two loopback clients, and never opens a WebRTC session. *As built:*
  `OrchestratorRelayLoopbackTest` (opt-in) boots a client and a relay from key files, the client sponsors the relay and
  its onboarding completes with the direct path `UNAVAILABLE` throughout; the relay-copy path itself is covered at the
  router (H2), and a message relayed between real nodes is left to H9.
- [x] **H5 — `:headless` module.** Launcher, verbs, control socket, terminal QR (§3, §10). Tests: verb parsing, socket
  round trips against a fake orchestrator, the terminal QR decodes (ZXing, like `InviteQrTest`).
- [ ] **H6 — Packaging and measurement.** jlink image, JVM options, systemd unit (service user, the two directories,
  restart policy), the stripped-classpath smoke test (§3), relay defaults (§7, owner picks the pledge), then RSS and
  start-up measured on a 1 GB aarch64 board with real Tor; the numbers go in this file.
  *As built (open: the pledge and the aarch64 numbers):* `headless/packaging/` holds the `Containerfile` (a jlink
  runtime of `java.base`, `java.management`, `java.naming`, `java.sql`, `jdk.crypto.ec`, `jdk.unsupported` with a CDS
  archive, on `debian:bookworm-slim`, running as `yapyap`), the systemd unit and the Home Assistant add-on
  (`home-assistant/yapyap_relay`, built from the published image; the relay's directories under the add-on's `/data`).
  The add-on's `run.sh` writes `userSettings.toml` (storage, policy file) and `services.toml` (TURN server, Firebase)
  whole from its options at every start, leaving out a service with something wrong in its options. The add-on's Dockerfile
  has to name an image that reads `services.toml` (the first release after 0.4.0) once this is on `master`.
  `relay-image.yml` pushes linux/arm64 and linux/amd64 to GHCR on a `v*` tag. JVM options as in §11 with `-Xmx256m`,
  `-XX:MaxMetaspaceSize=128m`, `-Xss512k`, `-XX:ReservedCodeCacheSize=64m`, `-XX:+ExitOnOutOfMemoryError`, and an
  auto-created AppCDS archive in the state directory. `jdeps`: `java.desktop` came only from qrcode-kotlin's unused
  AWT renderer, `java.management` from ktor-utils, `java.naming` from bcprov. Stripped-classpath smoke test, x86_64
  container under `--memory=1g --memory-swap=1g` with real Tor: Tor online, setup as an added device, invite and
  terminal QR printed (UTF-8 forced, the QR showed `?` without it), `status` and `stop` over the socket; about 196 MB
  in the container shortly after start. Image 236 MB, of which the jars are 107 MB (Tor's natives for every platform,
  62 MB, are the largest; the `.deb`/`.rpm` packages carry only their own, the image still all). The relay pledge keeps the
  desktop default until the owner picks the value. The add-on's `version` in `config.yaml` and the image tag
  in its `Dockerfile` are raised by `relay-image.yml` after each plain release tag (Home Assistant details are still to settle).
- [x] **H7 — `SetDeviceServices` with `IceServer` and `Unknown`.** Wire type and codec round trips, fold and commit,
  `device_services` and its migration, `IceServerSource` into the WebRTC backend, the GUI registration and provider
  list, the relay's `DeviceServicesPublisher` (§9.1–9.2). Tests: the fold's trust rules (author is subject, last wins,
  cleared on removal/ban, sealed/backdated ignored), `Unknown` round-trips, the merged ICE list reaches new sessions,
  the publisher does not republish an unchanged list.
  *As built:* `GlobalEventKind.SET_DEVICE_SERVICES` is 11 (9 and 10 are push's on `mobile`). Three deviations from
  §9.2, each to stay inside existing paths:
    - `IceServerSource` is a `fun interface` with one suspend read, not a `StateFlow`: the backend asks it when it
      builds a session, so nothing has to push a list into the transport. The orchestrator may not import
      `transport` (guide §3), so the composition root implements it in `NodeGraph` over
      `IdentityReader.getActiveDeviceServices()` (a lambda, no new class). A failed read leaves the session with
      the configured servers. The reachability probe keeps using the configured servers only.
    - A server WebRTC would refuse (a malformed url, TURN without credentials) costs it the whole connection, so it
      is not offered, is left out when read, and if the native side still refuses the list the session is built with
      the configured servers.
    - *Replaced 2026-12-23 by `services.toml` (§9.2).* The offered server was three plain `USER` settings (`[Services]` `iceServerUrls`, `iceServerUsername`,
      `iceServerCredential`, the last a secret field), not a `[deviceServices]` config section and a separate
      runtime service: the GUI's advanced settings rendered them like any other setting, and a relay set them in
      its `userSettings.toml`, so both registered the same way. One server per device; the wire carries a list,
      one service per kind (a list naming a kind twice is malformed).
    - `DeviceServicesPublisher` runs in every mode from `NodeGraph.start`, on the file's changes and on every
      identity change (so it publishes once the device is confirmed, and retries a refused publish), not only at
      boot. The network's providers show in the advanced settings from `DeviceView.offeredIceServerUrls`.
- [ ] **Updates and network settings** — built, [`../updates.md`](../updates.md) §6 lists what is left to check
  (phases U1–U9): network values
  from an HTTP policy file, the config audit, dnf/apt repositories, and relays as `.deb`/`.rpm` packages updated by a
  timer on 2 GB boards (the container stays for Home Assistant).
- [x] **H8 — Push gateway as a device service** (2026-12-23). §9.3.
- [ ] **H9 — Verification on constrained hardware.** The packaged relay (the H6 image, real Tor, no loopback) in
  containers that stand in for a 1 GB RK3566 board (four Cortex-A55 cores at ~1.8 GHz), before any real board:
    - **Memory:** `podman run --memory=1g --memory-swap=1g`, then again at `--memory=600m --memory-swap=600m`; no swap
      in either, so an overrun is an OOM kill, not a slow run.
    - **CPU:** an emulated aarch64 container cannot stand in for an A55's speed (qemu-user runs far slower than the
      real core and at no fixed ratio), so split the two questions:
        - *Does it work on aarch64:* the aarch64 image under qemu-user (`--platform linux/arm64`) — the natives load
          (Tor,
          SQLCipher), setup, onboarding and relaying complete. Correctness only; its timings are not read.
        - *Is it fast enough:* the x86_64 image natively with `--cpus` throttled to roughly an RK3566's throughput.
          Derive
          the ratio from a benchmark that has published RK3566 results (e.g. the same `openssl speed` or `sysbench cpu`
          run
          on this host), and record the ratio and its source here.
    - **Scenario,** at each memory cap: cold start to Running; onboarding as an added device through the CLI QR;
      GLOBAL sync from two peer nodes; relaying while a peer is offline (messages and a small file deposit up to the
      pledge, then delivery when it returns); a restart with a full relay store; a 24-hour soak with a peer sending at a
      steady rate.
    - **Measured and recorded here:** peak and steady RSS of the JVM and of Tor (separately), heap after full GC,
      start-up time to Running, time to deliver a relayed message after the peer returns, and whether the 600 MB run
      passes. Pass: no OOM kill and no `OutOfMemoryError` in either cap, every scenario step completes, and steady RSS
      leaves headroom under the cap (the margin is set from the 1 GB run's numbers).
    - What the containers cannot show (SD card write speed and wear, thermal throttling, the board's real network) is
      left to a run on a real board, noted here as not yet done until it happens.
    - *Measured so far (2026-12-18, x86_64 host, the H6 image, real Tor, a fresh relay waiting for its sponsor):*
      at `--memory=600m --memory-swap=600m` it reaches Running with Tor online in 16 s; JVM RSS 165 MB (peak 166 MB),
      Tor RSS 63 MB, container about 195 MB a minute later, idle CPU about 7 %; `stop` exits 0, no OOM kill. With
      `--cpus=1.0` online in 13 s, with `--cpus=0.3` in 26 s, memory unchanged. The linux/arm64 image under
      qemu-user at 600 MB: the natives load (Tor, SQLCipher), Tor online in 46 s, setup and the terminal QR as on
      x86_64, `stop` exits 0, no OOM kill. Its RSS (JVM 337 MB, Tor 104 MB) includes qemu's own translation memory,
      so it says nothing about a real board beyond fitting. *Not done yet:* the sysbench calibration, the scenario with a sponsor,
      two clients and a relayed message, the restart with a full relay store, and the 24-hour soak.

## 13. Docs to update with the implementation

- `docs/guide.md`: §2 (the `:headless` module beside the GUI; relays' platform inputs), §3 (the module's dependency
  row), §4 (`device_services`), §6 (device roles and audiences), §7 (the relay key file), §8 (status).
- `docs/modules/global events.md` (`SetDeviceServices`, the relay authoring rule), `docs/modules/room events.md` (the authoring rule),
  `docs/modules/router.md` (roles, audiences, `NoWebRtcTransport`), `docs/modules/transport.md` (`IceServerSource`),
  `docs/modules/file/design.md` §15/§18 (eviction wording, relay presets), `docs/modules/gui-api.md` (the device services runtime
  service).
- `.maister/docs/project/{architecture,tech-stack,roadmap}.md` and `.maister/docs/INDEX.md`.
