# Technology Stack

## Overview

This document describes the technology choices and rationale for **YapYap**, a decentralized, serverless messaging app
for small trusted networks (20–40 people), built as a Kotlin Multiplatform project: one shared backend core (`:core`)
with a Compose Multiplatform GUI (`:composeApp`) on top.

The stack is deliberately framework-light: the core has no server framework, no DI framework, and no serialization
framework on the wire — the novel complexity lives in hand-written protocol, routing, and crypto code.

## Languages

### Kotlin (2.3.20)

- **Usage**: the overwhelming majority of the codebase (`core` backend + `composeApp` GUI)
- **Rationale**: Kotlin Multiplatform lets every platform run the exact same core backend package (a README premise:
  "All peers run the same core backend package") while sharing tests in `commonTest`
- **Key Features Used**: coroutines + `StateFlow` as public observable surfaces; sealed classes for protocol/error
  vocabularies; `@JvmInline` value classes for typed ids (`PeerId`, `RoomId`, `AccountId`); `explicitApi()` mode for the
  core library's public API; opt-in `ExperimentalUuidApi`
- **Secondary**: Swift (thin `iosApp` Xcode shell), Python/JS (one-off `tools/discord-capture` design-token scripts, not
  runtime code)

## Frameworks

### Frontend

- **Compose Multiplatform 1.10.3** (Compose compiler plugin 2.3.20, hot-reload 1.0.0) — one declarative GUI across
  desktop/Android/iOS
- **Material3 1.10.0-alpha05**, `compose-icons` FontAwesome 1.1.1, jsvg 2.2.0 (SVG rendering)
- **navigationevent-compose 1.0.1** (`org.jetbrains.androidx.navigationevent`) — one back event for Android's system
  and predictive back and the desktop's Esc (`components/BackPressHandler.kt`); CMP 1.10 deprecates its own
  `BackHandler` for it
- Desktop integration: dbus-java 4.2.1 (notifications, portal file dialogs, the portal's global shortcuts for
  push-to-talk on Wayland), JNativeHook 2.2.2 (GPL-3.0 or LGPL-3.0; the global push-to-talk key on X11, Windows,
  macOS)
- **qrcode-kotlin 4.5.0** (MIT, `io.github.g0dkar:qrcode-kotlin`) — multiplatform QR encoding for the invite overlay
  in `commonMain`, plus **ZXing core 3.5.3** (Apache-2.0) for decoding: the JVM invite test and Android's CameraX
  scanner (CameraX 1.5.3: core/camera2/lifecycle/view; no Play Services)
- **Android Telecom** self-managed `ConnectionService`/`PhoneAccount` (system permission `MANAGE_OWN_CALLS`, no extra
  library) — ringing/answer/decline/hang-up/hold for the system's call surfaces; call audio mode/focus/routing stay in
  `AndroidMediaNative`
- GUI design spec pack in `docs/modules/gui/` (tokens captured from Discord via `tools/discord-capture`)

### Backend

No backend framework — the core is a hand-layered network stack. Key libraries:

- **kmp-tor 2.6.0** (runtime) + resource-exec/noexec-tor 409.5.0 (io.matthewnelson) — embedded Tor, so peers accept
  unsolicited inbound traffic on any network
- **ktor-client-webrtc 3.6.2** (io.ktor) — WebRTC data channels for low-latency messaging and large file transfers,
  one common backend (signaling over Tor); the JVM engine wraps **webrtc-java 1.0.2** (dev.onvoid.webrtc), declared in `core` above the 0.16 line
  Ktor is built on (binary compatible: every member Ktor's engine uses resolves in 1.0.2), with its per-OS native
  classifiers; Android and iOS have their own engines
- **cryptography 0.6.0** (dev.whyoleg; core + provider-optimal, jdk-bc on JVM/Android) — X3DH + Double Ratchet E2EE;
  also the push senders' RS256 and RFC 8291 WebPush encryption (P-256 ECDH, HKDF, AES-128-GCM)
- **Ktor 3.6.2** (ktor-network, ktor-io) — network plumbing beneath transports
- **ktor-client 3.6.2** (core: OkHttp on the desktop and Android, Darwin on iOS) +
  **kotlinx-serialization-json 1.11.0** — the push senders in `transport/push` (FCM HTTP v1 and WebPush), JSON for
  Google's OAuth2 and FCM bodies only, never YapYap's wire. OkHttp because WebPush checks the address it connects to
- **tomlkt 0.5.0** — TOML configuration
- **java-keyring 1.0.4** — OS keychain-backed key storage

### Testing

- **kotlin-test** + **kotlinx-coroutines-test** — deliberately no Kotest and no Mockk; test doubles are hand-written in
  `core/src/commonTest/.../testfixtures` (e.g. `FakeClock`, `NoopRouter`, `NoopFileCarrier`, `TrackingPacketOutbox`)
- **Governance tests as build gates**:
    - `ArchitectureTest` — layer import table + per-table query ownership, with an only-shrinks `knownDebt` list
    - `PublicApiSurfaceTest` — enforces `explicitApi()` on the core API
    - `GuiApiBoundaryTest` — GUI may import only `OrchestratorFactory`, `Orchestrator`, `OrchestratorRuntime` plus
      service interfaces and vocabulary types
- **Opt-in integration tests** with real Tor/WebRTC via `-PintegrationTests=true` (8 excluded by default, listed in
  `core/build.gradle.kts`)
- Volume: 171 test files in `core`, 10 in `composeApp`; test naming `method_state_expectation`

## Database

### SQLDelight (2.3.2) over SQLCipher

- **Type**: relational, Kotlin APIs generated from `.sq`/`.sqm` files (database `YapYapDatabase`, package
  `org.yapyap.persistence`; 17 `.sq` files; schema changes ship with `.sqm` migrations, run with FKs off and
  checked with `foreign_key_check` — a structural break old stores cannot migrate from is the one exception)
- **Client/ORM**: SQLDelight; JVM driver is a SQLCipher build (`willena` sqlite-jdbc 3.51.2.0) so the DB is encrypted at
  rest, with the master key held in the OS keyring. On Android, **SQLCipher for Android 4.21.0**
  (`net.zetetic:sqlcipher-android`, with `androidx.sqlite` 2.7.1) under SQLDelight's `AndroidSqliteDriver`: the same
  passphrase (the master key's hex), WAL and foreign keys on, one connection; the master key sits in the Keystore-backed
  keyring (an AES-256-GCM key in AndroidKeyStore seals each entry, kept under `noBackupFilesDir`)
- **Rationale**: type-safe SQL with a strict one-owner-per-table data-ownership rule (guide §4); encryption at rest fits
  the threat model of a messenger storing identity keys and history locally

## Build Tools & Package Management

- **Gradle 9.9.4** (Kotlin DSL), `TYPESAFE_PROJECT_ACCESSORS`, foojay toolchain resolver
- **Version catalog** `gradle/libs.versions.toml` — single source for dependency versions
- **One JDK**: the Gradle daemon runs on the **JetBrains Runtime 25**, the runtime the desktop app ships on. Daemon JVM
  criteria in `gradle/gradle-daemon-jvm.properties` (written by `./gradlew updateDaemonJvm --jvm-version=25
  --jvm-vendor=jetbrains`) make Gradle find or download it, so nobody sets `JAVA_HOME`
- JVM 11 bytecode target
- Modules: `:core` and `:composeApp` (Kotlin Multiplatform), plus `:androidApp` (the Android app). The Android parts
  build only when an SDK is configured (`sdk.dir` in local.properties, `ANDROID_HOME`, or `-PenableAndroid`):
  `settings.gradle.kts` decides once, includes `:androidApp` and hands the flag to the multiplatform modules, so
  clones without the Android SDK still build and sync
- App version: release version is taken from the pushed tag (`v<major>.<minor>.<patch>`, optional suffix)
  and passed to Gradle as `-PappVersion` by both release workflows; `appVersion` in `gradle.properties` is the
  local/untagged fallback shared by the desktop package and Android's `versionName`
- Plugin deprecations that fail only from Gradle 10 (attribute value types in Kotlin Gradle Plugin 2.3.20 and Compose
  Hot Reload 1.0.0, `Configuration.setVisible`) clear with newer plugin releases (KGP 2.5.0 for the native one)

### Android build

- **Android Gradle Plugin 9.1.0**, held below the current 9.5 so IntelliJ IDEA 2026.2 (whose Android plugin syncs up to
  AGP 9.1) can sync with Android enabled; it is tested up to compile SDK 36, so `gradle.properties` sets
  `android.suppressUnsupportedCompileSdk=37.0`. AGP 9 forbids `com.android.application`/`com.android.library` next to
  the
  multiplatform plugin, so `:core` and `:composeApp` use the Android-KMP library plugin
  (`com.android.kotlin.multiplatform.library`, configured in `kotlin { android { } }`: one variant, no build types)
  and the app is its own module, `:androidApp` (`com.android.application` with AGP's built-in Kotlin): `MainActivity`,
  the manifest, launcher resources, `applicationId`, ABI filters, packaging, build types. Android actuals,
  `YapYapApplication` (which builds `OrchestratorFactory` and the session), the node service, the boot receiver and the
  periodic and push modes' WorkManager workers (`androidx.work:work-runtime` 2.12.0, JobScheduler underneath, no Play
  Services; a push wake is expedited work) stay in `composeApp`, with their Android resources (notification icon, channel names) in `src/androidMain/res`; its
  Compose and Android resources reach the APK through `androidResources`. `:androidApp` depends on `:composeApp` only
- `:core` has a shared source set `jvmCommonMain` (jvm + android, wired by hand with `applyDefaultHierarchyTemplate()`
  so `iosMain` stays) for what runs on both JVMs: the java.nio `FileAccess`, the file logger, network keys
- Test source sets `androidHostTest` (local JVM, `testAndroidHostTest`) in `core` and `composeApp`; device tests
  (`androidDeviceTest`, `:core:connectedAndroidDeviceTest` on a running emulator) in `core` only: the keyring,
  SQLCipher, file access and network monitor, which need the device
- iOS (`docs/greenfield/ios.md`): WebRTC 137.7151.04 and SQLCipher 4.22.0 are prebuilt frameworks, pinned in the Swift
  package `iosApp/NativeFrameworks`; `LibTor.xcframework` comes from the `kmp.tor.resource-frameworks` Gradle plugin.
  `linkSqlite` is off, so that the system's SQLite is never linked. `:core` also builds for `iosX64`, for its tests on an
  Intel Mac's simulator (`:core:iosX64Test`)
- SDK packages: `platforms;android-37.0` (compileSdk 37) and build-tools 37; `sdk.dir` in the gitignored
  `local.properties` or `-PenableAndroid=true` with `ANDROID_HOME`
- ABIs: `arm64-v8a` and `x86_64` only (`abiFilters` in `androidApp`). The release build splits by ABI: one APK
  each plus a universal one, per flavor (a debug build makes only the universal `androidApp-<flavor>-universal-debug.apk`, package
  `org.yapyap.debug` named "YapYap Debug", so it installs beside the release `org.yapyap`). `versionCode` is
  the release version (from the tag in release workflows, otherwise `appVersion`) as a number (1.2.3 is 1020399
  and its beta 4 is 1020304) times ten, plus 1 for arm64 and 2 for x86_64
- Release build (mobile plan Phase 9): R8 shrinks, optimizes and obfuscates it, resources shrunk too. The libraries
  bring their own keep rules (org.webrtc, SQLCipher, kmp-tor, WorkManager, ktor, kotlinx-serialization, coroutines,
  Coil, Media3); `androidApp/proguard-rules.pro` adds BouncyCastle's JCA provider package, whose algorithm classes
  are loaded by name (without it Ed25519 is missing and setup fails), and a `-dontwarn` for kmp-process's desktop-only
  `java.lang.management`. Signing comes from Gradle properties (`yapyapStoreFile`, `yapyapStorePassword`,
  `yapyapKeyAlias`, `yapyapKeyPassword`; `~/.gradle/gradle.properties` or `ORG_GRADLE_PROJECT_*`), never the
  repository; without them the APKs come out unsigned. No dependency-info block (`dependenciesInfo`, which
  F-Droid refuses). Two builds of the same commit gave identical unsigned APKs
- Tor runs as a child process (kmp-tor exec, as on the desktop). Android executes only files in `nativeLibraryDir`, so
  `packaging.jniLibs.useLegacyPackaging = true` extracts the native libraries at install
- WebRTC: ktor-client-webrtc's Android engine brings `io.getstream:stream-webrtc-android` 1.3.10
  (`libjingle_peerconnection_so`); nothing pulls in Google Play Services
- Two product flavors, `play` and `foss` (dimension `distribution`, same `org.yapyap` package, P6 of
  `docs/modules/mobile/push-notifications.md`). Both wake by UnifiedPush (`org.unifiedpush.android:connector` 3.3.6,
  Apache-2.0, in `composeApp`'s androidMain; it decrypts RFC 8291 with Tink). Only `play` adds
  `firebase-messaging` 26.0.3, with `play-services-tasks` 18.4.1 and `play-services-basement` 18.9.0 named for the
  token's `Task` and the availability check (Firebase's POM declares them runtime-only). There is no Google Services
  plugin or `google-services.json`: Firebase is initialized at run time from a gateway's public identifiers, and the
  play manifest removes `FirebaseInitProvider`. Each flavor has its `FlavorApplication` (a `YapYapApplication` with
  its FCM bridge, null in foss). `:androidApp:checkFossDependencies`, wired into `check` and run by both Android
  workflows, fails when the foss release classpath holds a `com.google.firebase`, `com.google.android.gms` or
  `com.google.android.datatransport` library. Tasks and APKs carry the flavor: `assemblePlayDebug`,
  `installFossDebug`, `androidApp-play-universal-debug.apk`, `androidApp-foss-arm64-v8a-release.apk`
- Emulators: AVDs `yapyap_phone` (Pixel 8) and `yapyap_tablet` (Pixel Tablet), API 36 `google_apis` x86_64

## Infrastructure

### Containerization

No servers. The optional headless relay ships as a container image (`headless/packaging/Containerfile`: a jlink
runtime of six modules with a CDS archive on `debian:bookworm-slim`, the `:headless` install as its contents;
linux/arm64 and linux/amd64 pushed to GHCR by `relay-image.yml` on a `v*` tag), the base of a Home Assistant add-on,
and as `.deb`/`.rpm` packages for a plain Linux host (`headless/packaging/linux`, nfpm, a jlink runtime from Corretto 21,
a systemd unit and a daily update timer), built for x86_64 and aarch64 by `relay-packages.yml` on a `v*` tag.

### CI/CD

**GitHub Actions**, both on the JetBrains Runtime 25 that the daemon JVM criteria name (Gradle downloads it; no
`setup-java`). `desktop-release.yml`: `jpackage` native installers on tag (Msi/Exe on Windows; on Linux the RPM, built
by
`:composeApp:packageReleaseLinuxRpm` from the release distributable with our own spec in `composeApp/packaging/linux`,
so the menu entry is a packaged file rather than an `xdg-desktop-menu` call that fails silently under PackageKit).
On macOS, `desktop-release.yml` builds the `.dmg` on `macos-15-intel` (x86_64) only: `jpackage` packages for the host
architecture, and GitHub's arm64 macOS runners are rarely available, so there is no Apple Silicon release for now
(the Gradle build still packages one on such a Mac). Compose's `NoCertificateSigner` ad-hoc signs the
Apple Silicon app image with `composeApp/packaging/macos/entitlements.plist`, but only removes signatures on Intel;
the build's `:composeApp:adhocSignMacApp` task (via `composeApp/packaging/macos/adhoc-sign.sh`) ad-hoc signs the
Intel release app image with the app and runtime entitlements under `composeApp/packaging/macos/` before the dmg is
packaged. Info.plist carries microphone/camera/local-network usage strings, and the dmg's name in the release says
its architecture. The release job publishes whatever was built, even when one of the builds failed. The three
workflows that add to a release give it the same text (`tools/release/notes.sh`): the tag's own message, if it has one, and up
to ten commit subjects since the release before, and what each file is for. No Developer ID certificate or notarization is configured yet, so macOS downloads
need System Settings → Privacy & Security → Open Anyway on first launch. `desktop.yml` runs the desktop JVM tests
(`:core:jvmTest`, `:composeApp:jvmTest`, `:headless:test`, `-PenableAndroid=false`) on Ubuntu only: GitHub has few Macs, and
iOS needs two per push.
`android.yml`: on each pull request and push to `master`, builds both flavors' debug APKs
(`:androidApp:assembleDebug`), checks the foss classpath (`:androidApp:checkFossDependencies`) and runs the Android
host tests (`:core:testAndroidHostTest`, `:composeApp:testAndroidHostTest`). `ios.yml`: on the same occasions, builds
the iPhone app in Debug, unsigned, on `macos-15`, checks that it doesn't link the system's SQLite, and runs
`:core:iosSimulatorArm64Test`; no release holds an iPhone app. These three skip changes to documentation alone, and a newer
push to a pull request cancels the run of the one before. `nightly-tests.yml`: every night on `master`, and by hand before a
release, runs the desktop tests on `macos-15` and `windows-latest`, the core's tests three times on two cores (to find
tests that wait for time), and the testnet's `CallTests` and `HomeNetworkTests`. `android-release.yml`: on
a `v*` tag (the tag supplies the version, `v1.2.3` or `v1.2.3-beta4`, or the run fails: `tools/release/app-version.sh`; untagged dispatch uses
`gradle.properties` `appVersion`), checks the foss classpath, builds the signed release APKs of both flavors (the
keystore and its passwords from repository secrets), checks each signature and attaches them, named
`YapYap-<version>-<flavor>-<abi>.apk`, with their checksums to the tag's release; `desktop-release.yml`
resolves the version the same way. `nightly-build.yml` calls both every night with a version of its own (`1.2.3-beta4-nightly20270131`,
`docs/modules/updates.md` §4.1) and replaces the pre-release `nightly` with what they built. `pages.yml` rebuilds the GitHub Pages site from `master` after each release
workflow and on a `network.toml` change: the network policy, the release feed and the signed dnf and apt repositories
(`tools/pages`, `docs/modules/updates.md` §4; packages are signed with the `PACKAGE_SIGNING_KEY` secret). The four release secrets are set on the repository and the signed CI APKs
install (Phase H done 2026-12-18). Because shared GitHub runner IPs get HTTP 429 from Maven Central, Gradle resolves
it through Google's hosted Maven Central mirror first (`settings.gradle.kts`) with retries/backoff for fallback
(`gradle.properties`), and `setup-gradle` uses `cache-cleanup: never` so artifacts used only by one workflow (such as
Compose's release-only JDK probe) are not pruned from the shared cache by the test jobs.
The desktop app itself runs and ships on the **JetBrains Runtime 25** (`compose.desktop.application.javaHome` from a
`JvmVendorSpec.JETBRAINS` toolchain, provisioned by foojay), with **jbr-api 1.12.0** so the custom title bar can merge
into
the Windows frame and hand window moves to the Linux window manager. In a Wayland session it runs on JBR's
native Wayland toolkit (`WLToolkit`) in a Swing frame with a CPU-rendered `ComposePanel`: Skiko 0.9.37 cannot
attach its GPU surface to a Wayland window, so Compose's own `Window` is used only elsewhere. Desktop release builds
run ProGuard 7.8 (`composeApp/proguard-rules.pro` keeps reflectively loaded classes and Okio's optimizer workaround);
the post-ProGuard step strips signed dependency jars' META-INF signatures and non-target OS/arch native resources.
The packaged runtime is a curated jlink module list instead of every JBR module (no JCEF/Chromium, JDK tools or locale
data; includes the reflectively used `java.sql`, `jdk.net`, `jdk.security.auth`, ...). With these,
the Linux RPM is ~86 MB (was ~320 MB).

### Hosting

None — peers and optional headless relay nodes (e.g. Raspberry Pi) *are* the infrastructure.

## Development Tools

### Linting & Formatting

`.editorconfig` (no star imports, per-file IntelliJ conventions); `checkComposeStringValues` Gradle task fails the build
on multi-line `strings.xml` values

### Type Checking

Kotlin static typing with `explicitApi()` on `core`; layering rules are enforced by governance tests rather than linters

## Key Dependencies

kotlinx coroutines 1.10.2, kotlinx-serialization 1.11.0 (**config only** — the wire protocol is hand-written binary
codecs, not JSON/serialization), kotlinx-datetime 0.7.1, kotlinx-io 0.8.1; Android: AGP 9.1.0, compileSdk 37 (okhttp 5.5
through ktor-client-okhttp needs it), targetSdk 36, minSdk 31 (Android 12, the first where expedited work runs as a job without a notification)

## Version Management

Single version catalog (`gradle/libs.versions.toml`); releases take their version from the pushed tag and pass it
as `appVersion`; `gradle.properties` `appVersion` is the local/untagged fallback, currently **0.2.2** (pre-release)

## Migration Path

Gradle 9.9.4 is current (2026-12-13); AGP went to 9.5.3 then and back to 9.1.0 on 2026-12-16 for the IntelliJ
sync (back up to the newest once IntelliJ's Android plugin knows it). Kotlin 2.3.20, CMP 1.10.3 and SQLDelight 2.3.2
were kept through
that upgrade because they work; newer releases exist (Compose Multiplatform 1.13.0, SQLDelight 2.4.1, and a Kotlin
Gradle Plugin 2.5 that clears a Gradle 10 deprecation) and are each their own change.
Both release builds shrink: ProGuard on desktop (re-enabled 2026-12-18) and R8 on Android (since the mobile plan's
Phase 9).

---
*Last Updated*: 2026-12-18 (tag-driven release version and configured release secrets/CI from mobile Phase H;
Android release build: R8, signing, ABI splits, `android-release.yml`; mobile plan phase 9) *Auto-detected*: technologies and versions auto-detected from build files and source; "20–40
people" scope user-confirmed.
