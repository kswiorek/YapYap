# YapYap

## The people's communicator

This is a work-in-progress project to develop a decentralized messaging app.
The design choices made here rely on the assumption that there are arount 20-40 people using the network.

### Premise

1. All peers run the same core backend package.
2. Peers use Tor and WebRTC to communicate.
3. Tor is used to allow unsolicited incoming traffic on all networks.
4. All messages are transmitted over Tor - texts and small files (< ~5 MB) by default.
5. WebRTC is used for fast messaging when the peer is online and sending files with no size limit.
6. To ensure messages can be delivered when a peer is offline, the messages are simultaneously sent to a number of other
   peers.
7. The selection of relay peers is done based on the uptime of the peers to ensure a given probability of success.
8. To ensure that the network can work even if all users are offline, a number of headless peers are run.
9. Relay messages are pruned after 2 days or they exceed a size limit set by the user.
10. The identity of the user is two-tiered: account and device, with devices belonging to accounts.
11. The identity of all devices and accounts is known to all other peers.
12. All accounts belong to a global room, where events about the network are broadcast.
13. All communications are end-to-end encrypted, including group chats and file transfers.
14. Sponsors onboard new users or devices by scanning a QR code with the keys of the newcomer.
15. The final goal is for the app to run on all platforms (desktop, android, iOS)

### Install

Releases are on the repository's GitHub Releases page, one per `v<version>` tag.

- **Desktop:** the Linux `.rpm` or the portable zip (Linux, Windows), the Windows `.msi`/`.exe` installer, or the
  macOS `.dmg` for Intel (`YapYap-<version>-macOS-x64.dmg`; there is no Apple Silicon build for now).
  macOS builds are ad-hoc signed but not notarized yet: after copying YapYap to Applications, the first launch needs
  approval in **System Settings → Privacy & Security → Open Anyway** (or
  `xattr -dr com.apple.quarantine /Applications/YapYap.app`); later launches are normal. Because the signature is
  ad-hoc, macOS asks once for your password to let YapYap use your Keychain after installing a new version: pick
  **Always Allow**. Screen-share sound
  is not captured on macOS (the share goes out silent and that setting is hidden).
  On Fedora, add the repository once and Discover or `dnf upgrade` keeps YapYap current:

  ```bash
  sudo dnf config-manager addrepo --from-repofile=https://kswiorek.github.io/YapYap/yapyap.repo
  sudo dnf install yapyap
  ```

  An RPM installed by hand can do the same from inside the app: **Settings → Advanced → Update YapYap with the system**.
- **Beta versions**: switch on **Settings → Advanced → Get beta versions** to be offered them on any system.
- **Relay** (an always-on device without a screen, x86_64 or 64-bit ARM): the `yapyap-relay` package. It starts at
  once, updates itself daily, and `sudo -u yapyap yapyap-relay invite` shows the QR that adds it to your account. On
  Fedora install it from the repository above; on Debian 12 or newer:

  ```bash
  sudo curl -fsSo /etc/apt/keyrings/yapyap.asc --create-dirs https://kswiorek.github.io/YapYap/yapyap.asc
  sudo curl -fsSo /etc/apt/sources.list.d/yapyap.sources https://kswiorek.github.io/YapYap/yapyap.sources
  sudo apt update && sudo apt install yapyap-relay
  ```
- **Android** (12 or newer): `YapYap-<version>-play-arm64-v8a.apk` for a phone, or `-foss-arm64-v8a.apk` for one
  without Google services: it holds no Google code and is woken for new messages only through a UnifiedPush app. Of
  each, `-x86_64.apk` is for an emulator or an x86 Chromebook, `-universal.apk` for either. Not on Google Play: allow your browser or file manager to install apps,
  then open the APK. `SHA256SUMS-android.txt` beside them holds their checksums. Every release is signed with the
  same key, so a newer APK installs over the older one and keeps the app's data; Android refuses one signed with
  another key, and since the app's data is never backed up (its keys stay in the phone's Keystore), the only way
  past that refusal is to uninstall and restore the account from its recovery key.

To build the Android APKs yourself: `./gradlew :androidApp:assembleRelease -PenableAndroid=true` with the Android
SDK in `ANDROID_HOME`; they come out unsigned (`androidApp/build/outputs/apk/release/`) unless a release key is
configured as below.

### Trying a build without a release

The `Installer - desktop` run configurations in IntelliJ build this machine's installer as the release workflow does
(`tools/release/build-local.sh`): the `.rpm` on Linux, the `.dmg` on a Mac. The one that installs also puts it over the
installed YapYap, which keeps its data (on a Mac it opens the `.dmg`). The version is picked for you: the beta after the
newest release tag, or the tag's own on an unchanged tagged commit.

### Releasing

1. Tag the commit `v<major>.<minor>.<patch>`, or `v<major>.<minor>.<patch>-beta<n>` for a beta, and push the tag. The
   tag is the version: the release workflows read it and pass it to Gradle as `appVersion`, and every package's version
   follows from it. A beta is offered to nobody, and whoever installs it is offered the release of the same number
   ([docs/modules/updates.md](docs/modules/updates.md) §4.1). Any other tag fails the release.
2. `desktop-release.yml` builds the desktop packages and `android-release.yml` the signed APKs; both attach them to
   the tag's release. `appVersion` in `gradle.properties` is only for runs without a tag and builds that don't
   go through `build-local.sh`; keep it near the latest release.
3. The release's text is written by `tools/release/notes.sh`: up to ten commit subjects since the release before, and
   which file is for what (`tools/release/downloads.md`; change it with the packages). For a summary above them, tag
   with a message (`git tag -a`). A rerun writes the text again, over any edit made on GitHub.

`nightly-build.yml` publishes the state of `master` every night as the pre-release `nightly`, in place of the one before.
It is offered to nobody either.

The Android release key never enters the repository. The workflow reads it from four repository secrets:
`ANDROID_KEYSTORE_BASE64` (the keystore file, `base64 -w0 release.jks`), `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`. A local signed build reads the same values as the Gradle properties
`yapyapStoreFile` (the keystore's path), `yapyapStorePassword`, `yapyapKeyAlias` and `yapyapKeyPassword` from
`~/.gradle/gradle.properties`, or from the environment as `ORG_GRADLE_PROJECT_yapyapStoreFile` and so on. Make the
key once (`keytool -genkeypair -keystore release.jks -alias yapyap -keyalg RSA -keysize 4096 -validity 10000`) and
keep a copy offline: without it no later APK can update the installed ones.

### Project structure

#### Main layers:

- `core` is the core backend package with `OrchestratorRuntime` exposing the API for the frontend.
- `Orchestrator` (layer) – the top layer of the `core` package, constructs all objects needed for other layers. If not a
  headless relay, starts `OrchestratorRuntime`.
    - `OrchestratorRuntime` exposes 4 services:
        - `AccountService` lists account, rooms, allows for room creation, etc. (TODO)
        - `MessagingService` handles all messaging-related operations, including file transfers.
        - `ConfigService` exposes the internal configuration of the network.
        - `OnboardingService` handles onboarding of new users and devices (sponsor side)
    - `DagEngine` handles the DAGs of each room, all messages go through the DAGs.
    - `InboundMessagePipeline` subscribes to the `incomingMessages` flow of the `Router`, appends them to the DAGs.
    - `OnboardingProvider` exposes the `OnboardingState`, receives the onboarding intro sent by the sonsor (newcomer
      side)
    - `RecoveryResponder` responds to recovery requests from a recovering device.
    - `SyncCoordinator` synchronizes the DAGs if orphaned messages are detected or after long periods of inactivity.
    - `GlobalEventProjector` manages the global room DAG, projects the events to the `accounts` and `devices` DB tables
    - `MaintenanceScheduler` - runs periodic maintenance tasks, like pruning stale DB rows.
- `Router` (layer) - ensures messages are delvered from an account level to account level.
    - `outbound` classes - send and protect their respective packet types
        - `OutboxProcessor` enqueues the packet outbox - periodically retries until a message is ACKed
        - `ProactiveSessionOpener` opens WebRTC sessions for peers with whom the user is typing and are online.
    - `InboundEnvelopeProcessor` processes all incoming envelopes from two transports, applies effects of the envelopes
        - `InboundEnvelopeHandler` interface for the handlers of all packet types.
    - `PingProvider` sends periodic pings to all known peers ensuring traffic, provides self-reported reliability score
      and list of chainable UUIDs of common DAGs
    - `PeerAvailabilityRegistry` tracks the availability of peers and their uptime scores.
    - `sync` handles sending and receiving sync requests.
        - `SyncHandler` replies to sync requests by sending the requested messages.
        - `SyncRetryProcessor` reads the pending sync requests from the DB and retries them periodically trying
          different peers.
        - `SyncPayloadProvider` gathers the messages needed for a sync request.
    - `transport` (layer)
        - TODO 