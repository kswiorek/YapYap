# System Architecture

## Overview

YapYap is a peer-to-peer messenger: every device runs the same Kotlin core (`:core`); the GUI (`:composeApp`) sits on
top through a deliberately tiny boundary; there is no server. The authoritative rules-of-the-code are `docs/guide.md`
(dependency table §3, data ownership §4, composition-root rules §5, delivery contract §6, new-code checklist §9), backed
by per-layer deep docs (`transport.md`, `router.md`, `e2ee.md`, `envelope-redesign.md`, `global events.md`,
`room events.md`, `gui-api.md`) and the diagrams in `docs/diagrams/`; `docs/README.md` lists them all. This file is the overview; the deep docs win on
detail.

## Architecture Pattern

**Pattern**: layered like a small network stack with vocabulary separation — explicitly **not** three-tier.

Each layer speaks only its own vocabulary:

| Layer              | Vocabulary                | Knows about                                                                         |
|--------------------|---------------------------|-------------------------------------------------------------------------------------|
| GUI (`composeApp`) | screens, sessions         | Orchestrator's 3 public types                                                       |
| Orchestrator       | accounts, rooms, payloads | DAGs, folds; never envelopes/packet ids/transport types                             |
| Router             | devices, envelopes        | outbox, relays, ACK/NACK, dedup; reads identity only via the `DeviceDirectory` port |
| Transports         | remotes, bytes            | nothing of DB/accounts/crypto                                                       |
| Protocol           | one binary envelope       | wire ids, observability profiles                                                    |

Lower layers declare ports that upper layers implement (`DeviceDirectory`, `SyncPayloadProvider`,
`FrontierSnapshotProvider`) instead of importing upward. The layer table is **enforced by tests**, not prose:
`ArchitectureTest` (import rules + per-table query ownership, with an only-shrinks `knownDebt` list),
`PublicApiSurfaceTest` (`explicitApi()`), `GuiApiBoundaryTest` (GUI may import only `OrchestratorFactory`,
`Orchestrator`, `OrchestratorRuntime` + service interfaces and vocabulary types).

## System Structure

### GUI (`composeApp/`, `org.yapyap.gui.*`)

- **Location**: `composeApp/src/commonMain/kotlin/org/yapyap/gui/`
- **Purpose**: Compose Multiplatform app — screens (shell, setup, settings, createroom, quickswitcher, reset),
  session/CLI-args/data-dir handling, markdown + mentions rendering, theme from `docs/modules/gui/` design tokens
- **Platform entry points**: the desktop `main.kt` and iOS's `IosApp` (the session, its lifecycle) and `MainViewController` live in `composeApp`; the Android app
  is its own module, `androidApp/` (`MainActivity`, manifest, launcher resources, packaging), because AGP 9 keeps
  application modules out of multiplatform ones. `composeApp` keeps every Android actual (expect/actual cannot cross
  modules), `YapYapApplication`, whose context those actuals read, and the Android components the manifest declares
  (`NodeService`, the foreground service that keeps the node alive in the always-on mode, and through a call in every
  mode as a `microphone` service too; `BootReceiver`;
  `CallDeclineReceiver`, a ringing call's Decline; `YapTelecomService`, the self-managed `ConnectionService`;
  `QrScanActivity`, the CameraX invite scanner; the periodic and push modes' `SyncWorker` and `LingerWorker`, and
  `PushWakeWorker`, a push wake's expedited run, which `BackgroundRunner` schedules
  through `AndroidBackgroundPlatform`; `YapUnifiedPushService`, a UnifiedPush distributor's wakes and endpoints).
  Off screen a run lasts until `IdleTimer` finds the node idle, from the runtime's `NodeActivity`.
  `BackgroundRunner` is host-tested through two ports, `BackgroundNode` (the session) and
  `BackgroundPlatform` (the service, WorkManager, the process). `AndroidPushManager` (P6 of `docs/modules/mobile/push-notifications.md`)
  keeps this device's push target in step with `OrchestratorRuntime.push.gateways`, the push prefs and what FCM and
  the distributor gave the app. Its settings (P8) are the Notifications pane's `PushWakeRows`, an `expect`
  composable whose Android actual reads the manager (iOS draws the common `AlertPushRows`, which set up another app to alert the user; the desktop draws nothing); what a desktop
  hosts is Settings → Services (`ServicesPane`, `ServicesController`, in common code), each gated on
  `Capabilities` (`pushNotifications`, `hostsServices`). `YapYapApplication` is abstract: each of `androidApp`'s `play` and `foss` flavors
  subclasses it as `FlavorApplication` with its FCM bridge (`PlayFcmBridge` and `YapFirebaseMessagingService` in
  `androidApp/src/play`; none in foss). Each entry point builds its
  platform's `OrchestratorFactory` (the desktop's from the CLI options, Android's from a `Context`) and hands it to
  `YapSession`; on Android that is `YapYapApplication`, so the session outlives every activity
- **Key boundary**: `GuiApiBoundaryTest` (scans `composeApp/src`, `androidApp/src` and `headless/src`)

### Headless relay (`headless/`, `org.yapyap.headless`)

- **Location**: `headless/src/main/kotlin/org/yapyap/headless/` (a plain Kotlin/JVM `application` module)
- **Purpose**: runs the core in `NodeMode.HEADLESS_RELAY` without a GUI (docs/modules/headless/plan.md): `run` boots the node,
  sets it up as an added device of its owner's account and prints the invite as text and a half-block terminal QR;
  `invite`, `status`, `stop` and `reset --yes` go to the running node over a Unix control socket in the data
  directory. Keys live in a key file outside the data directory (`FileKeyringSessionFactory`); the WebRTC, keyring
  and JNA jars are excluded from its classpath. Packaging in `headless/packaging/` (container image, systemd unit,
  Home Assistant add-on)
- **Key boundary**: the same `GuiApiBoundaryTest` allow-list as the GUI

### Sandbox (`testnet/`, `org.yapyap.testnet`)

- **Purpose**: full integration tests (docs/modules/testnet.md): real desktop nodes without the GUI and the released relay image
  in podman containers on a private Tor network. Tests only, nothing of it ships; run with
  `./gradlew :testnet:test -Ptestnet=true`, skipped otherwise; CI runs only its call scenarios, every night

### Orchestrator (`org.yapyap.orchestrator.*`)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/`
- **Purpose**: owns accounts/rooms/message history. `OrchestratorRuntime` exposes 15 services (messaging, config, updates,
  onboarding, identity, rooms, files, admin, account, calls, spaces, friends, push, hosting, media); `DagEngine` keeps per-room
  DAGs (all messages flow through them);
  global + room folds project event chains into state; `InboundMessagePipeline` appends router output to DAGs;
  onboarding/recovery; sync decisions; `MaintenanceScheduler` prunes stale rows; `hosting/` is what this
  device runs for the network (a TURN server, a push gateway), read from `services.toml` and published by
  `DeviceServicesPublisher`; `push/` hands messages over to the user's phones when they are away (`PhoneHandover`); `read/` keeps what the
  account has read, shared between its devices
- **Key files**: `OrchestratorRuntime.kt`, `DagEngine.kt`, `fold/`, `pipeline/`, `onboarding/`, `sync/`, `runtime/`

### Router (`org.yapyap.routing.*`)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/routing/`
- **Purpose**: device-level delivery. Router = lifecycle + one service per concern (messages, bootstrap, presence,
  files, calls, `push`: waking phones and this device's gateway stats, and `ownDevices`);
  `OutboxProcessor` retries until ACK; relay store-and-forward with uptime-based peer selection; pings advertise
  self-reported reliability and DAG frontiers; `PeerAvailabilityRegistry` tracks uptime; `sync/` handles sync
  request/retry/payload; `push/` wakes offline devices by push (`PushWakes`, on the candidate loop syncs and files
  use) and, as a gateway, forwards wakes to FCM or WebPush (`PushGatewayService`); `own/` tells the account's own
  devices whether the user is active and which calls they declined
- **Key files**: `Router.kt`, `outbound/`, `inbound/`, `sync/`, `DefaultRouter.kt`

### Transports (`org.yapyap.transport.*`)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/`
- **Purpose**: `SessionTransport<K>` implementations — Tor (long-lived streams via kmp-tor) and WebRTC (data channels
  via the Ktor WebRTC client, signaling over Tor). Beside them, the push senders (`transport/push`: `FcmClient` for
  FCM HTTP v1, `WebPushClient` for WebPush with RFC 8291 encryption, to public addresses only), which post one wake per call over
  Ktor's HTTP client; the router's push engine (`routing/push`) uses them

### Protocol (`org.yapyap.protocol.*`)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/protocol/`
- **Purpose**: one signed `BinaryEnvelope` for all 5 packet families (MESSAGE/SIGNAL/FILE/SYSTEM/BOOTSTRAP): signed hop
  header + public routing header + opaque E2EE content. Hand-written binary codecs (`ByteReaderWriter`, explicit wire
  values, round-trip tests) — not a serialization framework
- **Design of record**: `docs/modules/envelope-redesign.md` (2026-11-24)

### Crypto (`org.yapyap.crypto.*`)

- **Purpose**: X3DH + Double Ratchet; typed key hierarchy (private keys are never printed); identity services
  (`LocalIdentity`, `LocalKeys`, `PeerKeys`)

### Protection (`org.yapyap.protection.*`)

- **Purpose**: `HopProtection` (every envelope hop-signed) + per-family content protection; two-valued
  `ProtectionDisposition` (PERMANENT/DEFER) — no retryable verdict; retry policy is owned by the outbox; NACK reasons
  are a pure function decided in one place

### Persistence (`org.yapyap.persistence.*`)

- **Purpose**: SQLDelight database (`YapYapDatabase`), SQLCipher-encrypted with keyring-held master key; strict
  one-owner-per-table

### Config (`org.yapyap.config.*`)

- **Purpose**: TOML config (tomlkt): `OrchestratorConfig`, `RouterConfig`, `TorBackendConfig`, `WebRtcBackendConfig`,
  `CryptoSessionConfig`, `RuntimeConfig`; injected as `StateFlow`

### Wiring (`org.yapyap.wiring.*`)

- **Purpose**: two-phase composition root: `VaultGraph` (pre-identity) → `NodeGraph` (post-identity);
  `OrchestratorFactory` is the only public entry. Manual constructor injection of interfaces (~28 constructor deps in
  `DefaultOrchestratorRuntime`); components subscribe to their own inputs in `start()`; wiring contains no
  launch/collect; no service locators. `ConfigStore` derives every layer's config from the device type's defaults,
  the network's policy values and the user's; `NetworkPolicyLoader` keeps the policy current over Tor

## Data Flow

**Send**: runtime service → DAG append → router fan-out per account → protect (hop-sign) → outbox (retry + relay
backup) → Tor/WebRTC.

**Receive**: transport → `InboundEnvelopeProcessor` → hop-signature check → dedup → packet handler → pipeline → DAG
append.

**Delivery model**: effectively-once rests on the **pull path** — pings advertise DAG frontiers, peers issue sync
requests and pull missing messages; the push path is a latency optimization. ACK happens only after successful
decrypt-and-handle; DEFER is silent (never NACKed). A push wake is one more latency optimization on top: it carries
no content and only boots a sleeping phone to pull, so a lost wake is made up by the periodic sync
(`docs/guide.md` §6).

## External Integrations

- **Tor network** (embedded kmp-tor) — default transport for all traffic incl. WebRTC signaling
- **WebRTC** (ktor-client-webrtc; webrtc-java on the JVM) — low-latency messaging and large file transfers
- **OS keyring** (java-keyring on Linux and Windows; one Keychain item for all keys on macOS; on Android an AES-256-GCM
  key in AndroidKeyStore sealing each entry) — DB master key and key store
- **SQLCipher** (SQLDelight JDBC driver build on the desktop; SQLCipher for Android under `AndroidSqliteDriver`) —
  encrypted at-rest storage
- **Push services** (optional, `docs/modules/mobile/push-notifications.md`) — FCM HTTP v1, reached only by a member's push
  gateway with a Firebase project, and WebPush endpoints of UnifiedPush distributors (ntfy, Sunup and others), posted
  by any linked desktop or relay. Both carry only a wake marker; nothing depends on
  them (`.maister/docs/standards/global/design-constraints.md`)

## Database Schema

Every table with its owner: `docs/guide.md` §4. Sources of truth are the `.sq` files under `core` persistence; schema
changes ship with `.sqm` migrations (FKs off + `foreign_key_check`). Per-table data ownership (guide §4) is enforced by
`ArchitectureTest`.

## Configuration

TOML files parsed via tomlkt into typed config objects, injected as `StateFlow`. Desktop CLI flags: `--data-dir`,
`--loopback`, `--keyring-ns`, `--hidden`, `--standalone`.

## Deployment Architecture

- Desktop installers via GitHub Actions `desktop-release.yml` on tag (`jpackage`: Dmg on macOS from the Intel
  runner only — the app image is ad-hoc signed by `adhocSignMacApp` (`packaging/macos/adhoc-sign.sh`), using `entitlements.plist` for the app and
  `runtime-entitlements.plist` for the bundled runtime; Info.plist TCC usage strings; Developer ID signing and
  notarization are not configured yet; Msi/Exe on Windows; on Linux the RPM
  from `packageReleaseLinuxRpm` and our own spec, `composeApp/packaging/linux/yapyap.spec`, which ships the menu entry
  in `/usr/share/applications` instead of registering it in `%post`)
- Headless relay nodes run the same core (e.g. on Raspberry Pis) to anchor availability, as `.deb`/`.rpm` packages that
  update themselves from the project's repositories, or as a container image
- Updates (`docs/modules/updates.md`): `wiring/ReleaseFeedLoader` reads the release feed over Tor into
  `OrchestratorRuntime.updates`; dnf updates the Fedora desktop from a repository that splits the release's RPM into
  three packages (`tools/pages/split-rpm.sh`), so an update downloads only what changed, started by the system
  or from inside the app (a root helper in the RPM, run through `pkexec`); the app itself runs the Windows MSI, and macOS
  and Android only show a notice. A device that asks for betas reads a second feed and a second dnf repository. `wiring/NetworkPolicyLoader` reads the network's settings from an HTTP policy file.
- Android/iOS packaging exists (`iosApp` Xcode shell; the `androidApp` module, included only with an Android SDK);
  the core runs on Android (backup off: `allowBackup="false"` and data-extraction rules exclude everything) and is
  built for iOS (Keychain, SQLCipher, Tor in the process; `docs/greenfield/ios.md`); mobile behaviors incomplete (`docs/guide.md` §8; plan in `docs/modules/mobile/plan.md`)

---
**Quality note (owner)**: the whole core, file code included, was reviewed and cleaned up by November 2026 and is the
exemplar to follow. The records are in `docs/history/file/`.
