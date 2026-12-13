# Mobile — implementation plan

Status: planned 2026-12-13; Phase 1 (build bring-up) and Phase 1b (Gradle 9, AGP 9, the Android app module) done.
This is
how the codebase gets from "the Android and iOS targets compile" to a usable Android app (messaging, files, voice
calls), with iOS outlined for later. Each phase is its own change that leaves the app working, and is meant to be
executed in a **fresh session** from this file alone.

Session-start prompt (paste it, with N filled in):

> Execute Phase N of `docs/mobile/plan.md`. Read its Ground rules, Current state and Phase N first, follow
> CLAUDE.md, and update the status table when done.

## Status

| Phase | Title                                                     | State   | Commit / notes |
|-------|-----------------------------------------------------------|---------|----------------|
| 0     | This plan                                                 | done    | 2026-12-13     |
| 1     | Android build bring-up and CI                             | done    | 2026-12-13     |
| 1b    | Gradle 9, AGP 9 and the Android app module                | done    | 2026-12-13     |
| 2     | Android core platform and first message                   | planned |                |
| 3     | Process lifecycle, always-on service and notifications    | planned |                |
| 4     | Periodic-sync mode, background setting, battery and relay | planned |                |
| 5     | Compact and Medium shell: navigation and layout           | planned |                |
| 6     | Compact shell: touch and input polish                     | planned |                |
| 7     | Android files, sharing and QR scanning                    | planned |                |
| 8     | Android voice calls                                       | planned |                |
| 9     | Android release hardening and docs                        | planned |                |
| 10–13 | iOS (outline; needs a Mac with Xcode)                     | outline |                |

Order: 1 → 1b → 2 → 3 → 4, then 7 → 8 → 9. Phase 1b moves the Android app into its own module, so it goes before
the phases that add Android code. Phases 5 and 6 are GUI work in `commonMain`; they need only Phase 1 and can
be built and checked on the desktop by narrowing the window below 600 dp, so they may be swapped earlier. Phase 7
needs 2 and 5; Phase 8 needs 3.

## Owner decisions (2026-12-13)

1. **Android first.** iOS is outlined here (phases 10–13) and done later on a Mac; it cannot be built on Linux.
2. **Background behaviour is a user setting** with two modes: *always-on* (a foreground service keeps Tor and the
   node running; the default) and *periodic sync* (WorkManager wakes the node every ≥ 15 min).
3. **Voice calls are in scope.** Camera video and screen share are future work (§Future).
4. **Distribution is sideloaded APKs (GitHub releases), F-Droid-friendly; not Google Play.** So the `specialUse`
   foreground-service type and the battery-optimization exemption request are fine, and no dependency may pull in
   Google Play Services.

## Ground rules

- **Start every phase with the standard reading.** `.maister/docs/INDEX.md`, then the standards the phase names;
  most phases need `architecture/composition-root.md`, `backend/structure.md`, `frontend/gui-boundary.md`,
  `frontend/state.md`, `global/minimal-implementation.md` and `testing/*`.
- **Platform code takes one of the two shapes in guide §5.** A `Platform` member when it needs an input from the
  app (an Android `Context`) or tests must replace it; an `expect fun` in its own package otherwise. A platform
  supplies primitives, never components.
- **The governance tests stay green.** `ArchitectureTest` scans every `*Main` source directory, so a new source set
  is covered automatically, and `:core:jvmTest` declares `core/src` as an input, so Android-only changes rerun it;
  `PublicApiSurfaceTest` and `GuiApiBoundaryTest` (which scans `androidApp/src` too) guard the GUI-facing API.
- **Android builds need the SDK.** Pass `-PenableAndroid=true` with `ANDROID_HOME=~/Android/Sdk`, or put
  `sdk.dir=/home/ik/Android/Sdk` in `local.properties` (gitignored); without either, `:androidApp` is left out and
  the multiplatform modules build without their Android target. No `JAVA_HOME`: the Gradle daemon runs on the
  JetBrains Runtime 25 that `gradle/gradle-daemon-jvm.properties` names. The SDK has cmdline-tools
  (`~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager`), `platforms;android-37.0` and build-tools 37.
- **Android tasks.** The APK: `./gradlew :androidApp:assembleDebug -PenableAndroid=true`, then
  `adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk`. Host (local JVM) tests:
  `:core:testAndroidHostTest` and `:composeApp:testAndroidHostTest`, sources in `src/androidHostTest`. Device tests
  are off until a module adds `withDeviceTest { instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }`
  to its `kotlin { android { } }` block; they then live in `src/androidDeviceTest` and run with
  `:<module>:connectedAndroidDeviceTest`.
- **IDE.** A sync with Android enabled needs an IDE that knows AGP 9.5: the owner's Android Studio 2026.2.3 does;
  IntelliJ IDEA 2026.2.3's Android plugin knows AGP only up to 9.1.0 and refuses the sync. Without an SDK configured,
  IntelliJ syncs the desktop and core as before.
- **Emulators.** AVDs `yapyap_phone` (Pixel 8) and `yapyap_tablet` (Pixel Tablet), both API 36 `google_apis`
  x86_64. Start one headless with `~/Android/Sdk/emulator/emulator -avd yapyap_tablet -no-window -no-audio
  -no-boot-anim -no-snapshot-save` (drop `-no-window` to see it). The emulator must be ≥ 37.3: 36.6.11 segfaulted at
  boot on this machine. adb is `~/Android/Sdk/platform-tools/adb`; `adb root` works on these images.
- **Test on the tablet AVD until the compact shell lands** (phases 5–6). The desktop shell needs about 772 dp of
  width (rail 72 + room list 300 + chat ≥ 400), so it is unusable on a phone before then.
- **Two-node checks** pair a desktop instance (the `.run` configurations, e.g. `Desktop app`) with the emulator.
- **Same-change docs.** Each phase ends by updating this file's status table, `docs/guide.md` §8 and any doc whose
  subject it changed.

## Current state (2026-12-13)

- The build runs Gradle 9.9.4 and AGP 9.5.3 on the JetBrains Runtime 25 (Phase 1b). `:core` and `:composeApp` are
  Android-KMP libraries (`com.android.kotlin.multiplatform.library`, configured in `kotlin { android { } }`: one
  variant, no build types); the Android app is its own module, `:androidApp` (`MainActivity`, the manifest, launcher
  resources, `applicationId`, ABI filters, packaging, build types, AGP's built-in Kotlin). Android actuals and
  `YapYapApplication` stay in `composeApp`. Components the manifest declares (services, receivers, providers) may live
  in either module; the manifest itself is `androidApp`'s.
- `OrchestratorFactory.android.kt` and `OrchestratorFactory.ios.kt` are `TODO()`: the app crashes in
  `YapSession.start()`, which builds the factory with the common constructor
  `(dataDirectory, mode, loopback, keyringNamespace)`.
- Only `JvmPlatform` (in `OrchestratorFactory.jvm.kt`) implements the seven `Platform` primitives:
  `JavaKeyringSessionFactory` (java-keyring), `JvmNetworkMonitor` (polls interfaces, detects sleep by wall-clock
  gaps), `JvmEncryptedDriverFactory` (willena SQLCipher JDBC, hex-string passphrase, WAL, foreign keys on, one
  connection), `JvmMediaNative` (webrtc-java), `JvmAppLogger`, `JvmConfigFileWatcher` (WatchService) and
  `JvmFileAccess` (java.io/java.nio; content URIs unsupported).
- Platform pieces that already exist for Android: `DataDirLock.android.kt` (file lock + `Process.myPid`),
  `createResourceLoader` (`TorBackend.android.kt`, `ResourceLoaderTorExec`; see Phase 1 for exec), and the WebRTC
  sender actuals `tuneSender`, `receiverMid`, `addTrackOnOwnTransceiver` (through `getNative()`; untested).
  iOS has `DataDirLock.ios.kt` (posix `flock`), the noexec Tor loader, and stubbed sender actuals.
- `BootConfig.localDeviceType` comes from the factory (`DeviceType.ANDROID` and `APPLE` exist in the protocol).
- The Android host-test fixtures (`core/src/androidHostTest/.../PlatformTestFixtures.android.kt`) are `TODO()`:
  WebRTC engine, in-memory database, `FileAccess`. Only the opt-in integration tests call them, so the default
  `:core:testAndroidHostTest` run passes (1351 tests) and CI runs it with `:composeApp:testAndroidHostTest` (320).
- GUI mobile actuals are stubs: `LocalFiles.android/ios.kt` throws "Files are not available on this device yet";
  `platformNotificationSink()` is `NoOp`; `resolveDataDirectory()` is `filesDir/yapyap` on Android and
  `Library/Application Support/yapyap` on iOS.
- `MainActivity` (in `androidApp`) creates `YapSession` in `onCreate` and stops it in `onDestroy`: every rotation
  restarts Tor and the node. `YapYapApplication` (in `composeApp`) only keeps `appContext`. The manifest
  (`androidApp/src/main/AndroidManifest.xml`) has `android:allowBackup="true"`.
- The shell has desktop layouts only: `MainShell.kt` (814 lines) switches docked/overlaid right panel at
  `WIDE_BREAKPOINT` = 1150 dp. `SettingsModal.kt` already goes full-screen below 600 dp wide or 600 dp high.
  The compact shell is specified in `docs/gui/02-layout-and-adaptive.md` §2–3 and `docs/gui/10-windows.md` (Mobile),
  and listed as open in `docs/gui/07-implementation-plan.md` M4.
- `NotificationSink.notify(title, body)` carries no room, so a notification cannot open its room yet.
- `NetworkStateTracker` (in `transport/network/NetworkMonitor.kt`) is pure change detection, reusable by mobile
  monitors.
- `FileSource.ContentUri` already exists for Android content URIs; `FileAccess` KDoc expects the Android platform to
  bridge it to `ContentResolver`.
- Relaying: `DefaultRelaySelectionPolicy` picks relays by self-reported reliability; a score of 0 means "opted out".
  Nothing today stops a phone with good uptime from being picked.
- An earlier push design exists in `docs/push notification diagram.mmd` (a relay sends an APNs/FCM data push, the
  app wakes, boots Tor and syncs). It is not part of this plan (§Future).

## File map

- Core platform: `core/src/commonMain/kotlin/org/yapyap/wiring/{Platform.kt, OrchestratorFactory.kt,
  DefaultNodeAssembler.kt}` (`createOrchestrator`), `core/src/{jvmMain,androidMain,iosMain}/kotlin/org/yapyap/wiring/
  OrchestratorFactory.*.kt` (`JvmPlatform` is the reference).
- Platform member interfaces (under `core/src/commonMain/kotlin/org/yapyap/`): `crypto/store/KeyringSession.kt`,
  `transport/network/NetworkMonitor.kt`, `persistence/DatabaseFactory.kt` + `DatabaseInitializer.kt`,
  `logging/AppLogger.kt`, `config/ConfigFileWatcher.kt`, `orchestrator/file/io/FileAccess.kt`,
  `orchestrator/file/FileSource.kt`, `media/MediaNative.kt`.
- Platform `expect fun`s: `transport/tor/backend/TorBackend.kt` (`createResourceLoader`),
  `orchestrator/boot/DataDirLock.kt`, `transport/webrtc/backend/{TrackSending,SenderTuning,SenderTrackId}.kt`.
- Build: `settings.gradle.kts` (the `enableAndroid` rule, `:androidApp` inclusion), `core/build.gradle.kts`,
  `composeApp/build.gradle.kts`, `androidApp/build.gradle.kts`, `gradle/libs.versions.toml`, `gradle.properties`
  (`appVersion`), `gradle/gradle-daemon-jvm.properties`, `.github/workflows/{android,desktop-release}.yml`.
- Android app: `androidApp/src/main/AndroidManifest.xml`, `androidApp/src/main/kotlin/org/yapyap/MainActivity.kt`,
  `androidApp/src/main/res/`.
- GUI: `composeApp/src/androidMain/kotlin/org/yapyap/YapYapApplication.kt`,
  `composeApp/src/iosMain/kotlin/org/yapyap/MainViewController.kt`, and under
  `composeApp/src/commonMain/kotlin/org/yapyap/gui/`: `session/{YapSession,NotificationSink,DataDir}.kt`,
  `platform/LocalFiles.kt`, `screens/shell/MainShell.kt`, `screens/settings/SettingsModal.kt`,
  `capabilities/Capabilities.kt`.
- Tests: `core/src/androidHostTest/.../PlatformTestFixtures.android.kt`, `core/src/jvmTest/.../ArchitectureTest.kt`,
  `PublicApiSurfaceTest`, `GuiApiBoundaryTest` (scans `composeApp/src` and `androidApp/src`).
- Docs: `docs/guide.md` §5 and §8, `docs/transport.md` (network changes), `docs/gui-api.md`,
  `docs/gui/{02-layout-and-adaptive,07-implementation-plan,08-feature-readiness,10-windows}.md`,
  `docs/av/design.md` §13, `docs/push notification diagram.mmd`.

---

## Phase 1 — Android build bring-up and CI

**Goal.** The Android app builds, installs and launches, and CI keeps it building.

**Read first.** `core/build.gradle.kts`, `composeApp/build.gradle.kts`, `gradle/libs.versions.toml`,
`.maister/docs/standards/global/conventions.md`.

**Steps.**

1. Install `platforms;android-37` (and a recent `build-tools` if needed) with
   `~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager` (install the cmdline-tools first if missing). Install an
   x86_64 system image and create two AVDs: a phone (e.g. Pixel 8) and a tablet (e.g. Pixel Tablet).
2. Run `./gradlew :core:compileDebugKotlinAndroid :composeApp:assembleDebug -PenableAndroid=true` and fix the
   compile errors in `androidMain` (core and composeApp).
3. Tor: the Android loader uses `ResourceLoaderTorExec`. Exec on Android needs
   `packaging.jniLibs.useLegacyPackaging = true` so the binary is extracted to `nativeLibraryDir`. Decide between
   exec and noexec (noexec runs Tor in-process; check its restart limits against `TorSupervisor`'s restart step),
   record the reason here, and rename `KmpTorNoExecBackend.android.kt` if the name no longer fits.
4. WebRTC: find which `org.webrtc` artifact ktor-client-webrtc's Android engine needs at runtime (possibly
   `io.getstream:stream-webrtc-android`) and declare it in `androidMain` if Ktor doesn't bring it.
5. ABIs: `abiFilters` for `arm64-v8a` and `x86_64`.
6. CI: add `.github/workflows/android.yml` running `assembleDebug` and the core Android unit tests on each PR. Until
   Phase 2 supplies the fixtures, run only the subset that does not need them (exclude by name like the
   `integrationTests` filter in `core/build.gradle.kts`).

**Exit.** The debug APK builds, installs and launches on the emulator (a crash at the factory `TODO` is expected);
the CI job is green.

**Verify.** `./gradlew check` (JVM unchanged), `./gradlew :composeApp:assembleDebug -PenableAndroid=true`,
`adb install -r composeApp/build/outputs/apk/debug/*.apk`, `adb logcat` shows the `TODO` crash.

**Docs.** `.maister/docs/project/tech-stack.md` (Android build notes); this file.

**Outcome (2026-12-13).**

- The Android targets compiled as they were: no `androidMain` fixes were needed.
- **Tor: exec, as on the desktop.** kmp-tor's own guidance is that exec "should be utilized whenever possible" and
  that there is "no safer way to run tor than in its own process": a Tor abort cannot take the app down, and
  `TorSupervisor` keeps the same daemon model on every exec platform. `packaging.jniLibs.useLegacyPackaging = true`
  extracts `libtorexec.so` to `nativeLibraryDir`; on the AVD it runs as the app user (`Tor version 0.4.9.5`). Noexec
  is the fallback: it runs Tor in-process and supports restarts (kmp-tor `dlopen`s `libtor` for each run and
  `dlclose`s it after, so `RESTART_DAEMON` works), one Tor per process, and a Tor crash kills the app. Switch to it
  (a one-line change in `TorBackend.android.kt`) only if Phase 3 or 4 shows Android 12+'s phantom-process killer
  stopping the Tor child process in the background. The loader actuals were renamed `TorBackend.android.kt` and
  `TorBackend.jvm.kt` (they were `KmpTorNoExecBackend.*`, wrong for exec), matching `TorBackend.ios.kt`.
- **WebRTC:** ktor-client-webrtc's Android engine already brings `io.getstream:stream-webrtc-android` 1.3.10
  (`libjingle_peerconnection_so`), so nothing was added. The Android runtime classpath has no Google Play Services.
- **ABIs:** `arm64-v8a` and `x86_64`; the debug APK went from 154 MB (four ABIs) to 96 MB.
- **CI:** `.github/workflows/android.yml` runs `:composeApp:assembleDebug :core:testDebugUnitTest` on pull requests
  and pushes to `master`, with no extra exclusions (see Current state on the fixtures).
- **Launch:** on `yapyap_tablet` the app starts and crashes at `OrchestratorFactory.create` (`TODO`), as expected.

## Phase 1b — Gradle 9, AGP 9 and the Android app module

**Goal.** The build runs on current Gradle 9 and Android Gradle Plugin (AGP) 9, in the module layout AGP 9 requires
of multiplatform projects, on one JDK. It comes before Phase 2 so that later phases add Android code to the new layout
instead of moving it.

**Why.** Gradle 8.14.3 and AGP 8.13.2 came with the project skeleton. As of 2026-12-13 Gradle is at 9.9.4 and AGP at
9.5.3, which needs Gradle ≥ 9.6.0 and supports compile SDK 37. Gradle 9 is tested only with AGP 9.0–9.5, so the
two move together. Gradle 9.1+ runs on Java 25, so the JetBrains Runtime 25 the desktop app ships on can run the
build too.

**Read first.** The Kotlin guide "Updating multiplatform projects with Android apps to use AGP 9"
(kotlinlang.org/docs/multiplatform/multiplatform-project-agp-9-migration.html), the Android-KMP library plugin page
(developer.android.com/kotlin/multiplatform/plugin), Gradle's "Upgrading to Gradle 9"; `settings.gradle.kts`, the
root, `core` and `composeApp` build scripts, `gradle/libs.versions.toml`, `gradle.properties`, both workflows,
`GuiApiBoundaryTest`; standards `global/conventions.md`, `global/minimal-implementation.md`,
`frontend/gui-boundary.md`.

**Steps.**

1. **Baseline.** On the current versions, record the test counts (Phase 1: core `jvmTest` 1792, composeApp `jvmTest`
   460, `:core:testDebugUnitTest` 1351) and run `./gradlew check --warning-mode all` to list what Gradle 9 removes.
   Fix those first.
2. **Module layout, still on AGP 8.13.** AGP 9 forbids `com.android.application` and `com.android.library` in a
   module with the multiplatform plugin. Their replacement, `com.android.kotlin.multiplatform.library` with a
   `kotlin { android { } }` block, exists since AGP 8.12, so the move can be checked before any version changes.
    - `:core` and `:composeApp` switch to `com.android.kotlin.multiplatform.library`. It has a single variant (no
      build types), and host and device tests stay off until `withHostTest {}` / `withDeviceTest {}`. The test source
      sets become `androidHostTest` (move `PlatformTestFixtures.android.kt`) and `androidDeviceTest`. composeApp
      needs `androidResources { enable = true }` for its Compose resources. The `integrationTests` filter in
      `core/build.gradle.kts` covers the new test tasks (it matches every `AbstractTestTask`).
    - A new `:androidApp` module (`com.android.application`) depends on `:composeApp` and takes the app side:
      `MainActivity`, the manifest, the launcher resources and `strings.xml`, `defaultConfig`, the ABI filters,
      `useLegacyPackaging`, the build types and the `ui-tooling` debug dependency. Actuals stay in composeApp
      (expect and actual cannot cross modules). `YapYapApplication` can stay there too: the `DataDir`, `OpenUrl` and
      `Clipboard` actuals read its `appContext`, and a manifest can name a class from a library. `applicationId`
      stays `org.yapyap`; each module gets its own `namespace`. `appVersion` keeps one definition, shared by the
      desktop package and Android's `versionName`.
    - The build without an SDK keeps working: `settings.gradle.kts` includes `:androidApp` only under the same
      `enableAndroid` rule (the Gradle property, else a configured SDK), and the multiplatform modules apply the
      Android plugin under it as today. The manifest-folder workaround in `composeApp/build.gradle.kts` (IntelliJ
      refusing to sync without an SDK) goes with the manifest, or is redone in `:androidApp` if still needed.
    - `GuiApiBoundaryTest` scans `composeApp/src` only: extend it to `androidApp/src`, so `MainActivity` stays inside
      the GUI boundary.
3. **Gradle and AGP together.** Raise the wrapper to the latest Gradle 9 (`./gradlew wrapper --gradle-version <v>`,
   run twice so the scripts update too) and AGP to the latest 9.x in one step. Drop
   `android.suppressUnsupportedCompileSdk=37` and its comment once AGP supports compile SDK 37 (9.5 does), and the
   Kotlin Android plugin in `:androidApp` (AGP 9 compiles Kotlin itself). Do not set
   `android.enableLegacyVariantApi`: AGP 10 removes it. Keep Kotlin 2.3.20, Compose Multiplatform 1.10.3, SQLDelight
   2.3.2, Compose Hot Reload 1.0.0 and foojay 1.0.0 unless one fails; then raise only that one to its newest release
   (2026-12-13: Compose Multiplatform 1.13.0, SQLDelight 2.4.1) and say why in the Outcome. A Compose Multiplatform
   bump changes the GUI too, so check the desktop app by hand. SQLDelight 2.3.2's changelog already lists AGP 9's
   DSL and built-in Kotlin; its support for the Android-KMP library plugin is unconfirmed (it generates into
   `commonMain`, so it likely does not care).
4. **One JDK.** Pin the Gradle daemon to JDK 25 from JetBrains, the runtime `compose.desktop.application.javaHome`
   already resolves, with daemon JVM criteria (`./gradlew updateDaemonJvm` writes
   `gradle/gradle-daemon-jvm.properties`; Gradle then finds or downloads that JDK), so nobody sets `JAVA_HOME`. If
   `check` fails on 25 (native libraries, new warnings that fail the build), pin 21 instead and record why.
5. **CI.** Both workflows use that JDK (`actions/setup-java` with `distribution: jetbrains`, or the daemon criteria
   alone) and the new task names (find the Android host-test task with `./gradlew :core:tasks --all`).
6. **This file.** Update the Ground rules (JDK, commands), Current state, File map and every later phase's task
   names, source-set names and paths: `:core:testDebugUnitTest`, `:core:connectedDebugAndroidTest`,
   `androidUnitTest`, `androidInstrumentedTest`, `MainActivity`, `YapYapApplication`, the manifest, and Phase 9's
   release build (now in `:androidApp`).

**Exit.** The build runs on Gradle 9 and AGP 9 without `JAVA_HOME`; the test counts match the baseline; the APK
builds, installs and launches on `yapyap_tablet` (crashing at the factory `TODO`, as in Phase 1) with
`libtorexec.so` in `nativeLibraryDir`; the desktop app runs and packages on the JetBrains Runtime 25 as before; the
project builds and syncs without an Android SDK; both CI workflows are green.

**Verify.** `./gradlew check` with neither `ANDROID_HOME` nor `JAVA_HOME` set; the Android host tests and
`:androidApp:assembleDebug -PenableAndroid=true`; `adb install -r`, `adb logcat` and the `nativeLibraryDir` listing as
in Phase 1; `./gradlew :composeApp:run` on Wayland and with `YAPYAP_X11=1` (window, title-bar drag, resize);
`:composeApp:createDistributable` (the `YapYap package Linux` run configuration); the owner's IDE syncs the project
(Android Studio and IntelliJ each support AGP 9 only from certain versions: if the owner's does not support the
chosen AGP, use the newest AGP it does); both workflows on a pull request.

**Docs.** `.maister/docs/project/tech-stack.md` (Gradle, AGP, JDK, the Android build section, CI),
`.maister/docs/INDEX.md` (the Gradle version in the tech-stack summary), `frontend/gui-boundary.md` if it describes
`GuiApiBoundaryTest`'s scope, this file.

**Outcome (2026-12-13).**

- **Baseline** (Gradle 8.14.3, AGP 8.13.2, JDK 21): core `jvmTest` 1792, composeApp `jvmTest` 460,
  `:core:testDebugUnitTest` 1351. `check --warning-mode all` with every task re-run reported no Gradle deprecation, so
  nothing needed fixing before the move.
- **Layout**, built and launched on AGP 8.13 first, then again on 9.5. `:core` and `:composeApp` use
  `com.android.kotlin.multiplatform.library`; core's `androidUnitTest` became `androidHostTest`. `:androidApp` took
  `MainActivity`, the manifest (unchanged: `.YapYapApplication` still resolves to the class in `composeApp`), the
  launcher resources and `strings.xml`, `defaultConfig`, the ABI filters, `useLegacyPackaging`, the build types and the
  `ui-tooling` debug dependency. Namespaces: `org.yapyap` (app), `org.yapyap.composeapp`, `org.yapyap.core`.
  `appVersion` moved to `gradle.properties`. The `enableAndroid` rule, until now copied into both module scripts, is
  decided once in `settings.gradle.kts` and handed to the modules through `gradle.extra`. The manifest-folder workaround
  went with the manifest: without an SDK `:androidApp` is not included, so its `src/main/AndroidManifest.xml` belongs
  to no module.
- **composeApp host tests on** (`withHostTest {}`, 320 tests): AGP 9 warns about a `commonTest` without them, and
  the old application module ran them as unit tests.
- **`GuiApiBoundaryTest`** scans `androidApp/src` too, and composeApp's `jvmTest` declares both source trees as
  inputs: the test reads files the JVM compilation never sees, so a change to `androidMain` or `:androidApp` now reruns
  it. Checked: a core import added to `MainActivity` fails it. Core's `jvmTest` had the same gap (`ArchitectureTest`
  and `PublicApiSurfaceTest` read `core/src/*Main`, including `androidMain` and `iosMain`) and now declares `src` as
  an input too: a forbidden import added only in `androidMain` reruns and fails it, where before the build cache could
  have served the old pass.
- **Versions:** Gradle 9.9.4 and AGP 9.5.3. Kotlin 2.3.20, Compose Multiplatform 1.10.3, SQLDelight 2.3.2, Compose Hot
  Reload 1.0.0 and foojay 1.0.0 all work and stayed. `android.suppressUnsupportedCompileSdk` is gone, and so is the
  Kotlin Android plugin: AGP's built-in Kotlin takes JVM target 11 from `compileOptions`, so `:androidApp` has no
  `kotlin {}` block. `android.enableLegacyVariantApi` is not set.
- **Gradle 9 deprecations.** Ours: `val … by tasks.registering` (gone in Gradle 10) became `tasks.register`. The rest
  come from plugins and fail only from Gradle 10 or 11: attribute value types in KGP 2.3.20 (KGP 2.5.0 fixes the
  native-bundle enum) and Compose Hot Reload 1.0.0, and `Configuration.setVisible`. Each clears with a plugin bump.
- **One JDK:** the daemon runs on JBR 25 through the criteria (`./gradlew updateDaemonJvm --jvm-version=25
  --jvm-vendor=jetbrains`), and `check` passes on it, so 21 was not needed. Tests on 25 print JDK warnings (restricted
  native loads by Skiko, sqlite-jdbc and JNA; `sun.misc.Unsafe` in SQLDelight's compiler); the desktop app already ran
  on 25 with the same ones.
- **CI** drops `setup-java`. The criteria's foojay URLs resolve to `jbrsdk_jcef` 25, the same build foojay provisions
  for `compose.desktop.application.javaHome`, so the release keeps shipping that runtime. `android.yml` runs
  `:androidApp:assembleDebug :core:testAndroidHostTest :composeApp:testAndroidHostTest`.
- **Checked:** with neither `JAVA_HOME` nor `ANDROID_HOME`, `check` passes (core `jvmTest` 1792, composeApp `jvmTest`
  460); the Android host tests pass (core 1351, composeApp 320); `androidApp-debug.apk` (96 MB, `versionName` 0.2.2)
  installs on `yapyap_tablet`, carries the Compose resources, and crashes at the factory `TODO` with `libtorexec.so` in
  `nativeLibraryDir`; `createDistributable` and `packageRpm` build `yapyap-0.2.2` on JBR 25; `:composeApp:run` (scratch
  data directory, loopback) boots on Wayland and opens its window with `YAPYAP_X11=1`.
- **Left for the owner:** dragging the title bar and resizing by hand; both workflows on a pull request (the desktop
  release through `workflow_dispatch`); the IDE sync. Android Studio 2026.2.3 knows AGP up to 9.5 and syncs with
  Android enabled. IntelliJ IDEA 2026.2.3's Android plugin knows AGP only up to 9.1.0, so it refuses an
  Android-enabled sync until that plugin is updated; without an SDK it syncs as before. If IntelliJ must sync Android,
  the fallback is AGP 9.1.0 with `android.suppressUnsupportedCompileSdk=37` restored.

## Phase 2 — Android core platform and first message

**Goal.** The core runs on Android: a desktop instance and the Android emulator onboard each other and exchange
messages over Tor. This is the riskiest phase (natives: Tor, SQLCipher, WebRTC).

**Read first.** guide §5 (composition root) and §7 (identity and keys); `docs/transport.md` (network changes);
`docs/gui-api.md`; standards `architecture/composition-root.md`, `architecture/api-surface.md`,
`backend/identity.md`, `backend/persistence.md`, `backend/structure.md`, `frontend/gui-boundary.md`;
`JvmPlatform` and every `Jvm*` class it builds.

**Steps.**

1. **Factory shape (recommended).** Drop the common constructor from `expect class OrchestratorFactory` and keep
   only `create()`. Each actual then declares its own constructor; Android's takes a `Context`. `YapSession` receives
   an `OrchestratorFactory` from the platform entry point (`main.kt`, `YapYapApplication`/`MainActivity`,
   `MainViewController`) instead of building one. Check it against `PublicApiSurfaceTest`, `GuiApiBoundaryTest` and
   `docs/gui-api.md`; guide §5 already names "an Android `Context`" as a `Platform` input.
2. **Shared JVM/Android source set.** Add a `jvmCommonMain` intermediate source set (jvm + android) through the
   default hierarchy template, and move into it what runs on both: the `Path` part of `JvmFileAccess` (java.nio
   works from API 26; minSdk is 28) and, if it fits, the file-format part of `JvmAppLogger`. This avoids
   duplicating 200+ lines. Rename moved classes for what they are, not for "Jvm".
3. **`AndroidPlatform(context)`** in `OrchestratorFactory.android.kt`:
    - **Keyring:** `AndroidKeystoreKeyringSessionFactory`. An AES-256-GCM key in AndroidKeyStore wraps the secrets,
      stored under `noBackupFilesDir`. It honours `keyringServiceName()` namespaces and stable `KeySlot` names. Not
      the deprecated EncryptedSharedPreferences.
    - **Database:** SQLCipher for Android (`net.zetetic:sqlcipher-android` + `androidx.sqlite`). Open the database
      directly and wrap it with `AndroidSqliteDriver(database)`, not through an open-helper callback:
      `DatabaseInitializer` creates and migrates the schema itself via `PRAGMA user_version`. Same hex-string
      passphrase as `JvmEncryptedDriverFactory`, WAL and foreign keys on, one connection.
    - **Network monitor:** `AndroidNetworkMonitor`, process-wide.
      `ConnectivityManager.registerDefaultNetworkCallback` feeds network key sets into `NetworkStateTracker`; a
      wall-clock-gap ticker reports `WOKE` after Doze.
    - **Logger:** `AndroidAppLogger`: logcat plus the shared file log.
    - **Config watcher:** a no-op (`emptyFlow()`), since nobody hand-edits the file on a phone. Confirm first that
      `ConfigStore.updateUser` updates the config flow without the watcher.
    - **File access:** the shared `FileAccess` from step 2, plus `FileSource.ContentUri` through `ContentResolver`
      (size, positioned reads).
    - **Media:** `AndroidMediaNative` with the engine only: `AndroidWebRtc` on one `PeerConnectionFactory`
      (initialized once per process), which data channels and large files need. Its media methods report "not
      built", matching guide §8's "the mobile call UI is knowingly inert"; Phase 8 fills them.
    - **Device type:** `DeviceType.ANDROID` in `BootConfig`.
4. **Backup off.** `android:allowBackup="false"` plus data-extraction rules in `androidApp`'s manifest: Keystore keys
   never restore, so a restored database would be useless.
5. **Test fixtures.** Fill `PlatformTestFixtures.android.kt` (host tests run on the local JVM): an in-memory
   database through the JDBC `sqlite-driver` as an `androidHostTest` dependency, the shared `FileAccess`. Keyring
   and SQLCipher get `androidDeviceTest` tests on the emulator (round trip; the database refuses a wrong key): enable
   `withDeviceTest {}` in `:core` first (Ground rules). Phase 1 added no CI exclusions: the fixture users are the
   integration tests already excluded by default.

**Exit.** A desktop instance and the Android **tablet** emulator onboard via invite paste, exchange messages both
ways over Tor, and both keep their identity across an app restart. A small file sent desktop → Android arrives.

**Verify.** `./gradlew check`; `./gradlew :core:testAndroidHostTest -PenableAndroid=true`;
`./gradlew :core:connectedAndroidDeviceTest -PenableAndroid=true` on the AVD; the two-node run above.

**Docs.** guide §5 (factory shape), §8 (Android core works; network monitoring on Android); `docs/transport.md`
(Android network monitor); `docs/gui-api.md` if the factory changed; tech-stack (SQLCipher for Android).

## Phase 3 — Process lifecycle, always-on service and notifications

**Goal.** The node outlives the activity, keeps running in the background, and shows notifications.

**Read first.** `frontend/state.md`, `frontend/gui-boundary.md`; `YapSession`, `MessageNotifier`,
`NotificationSink`, `MainActivity`, `YapYapApplication`; `docs/gui/08-feature-readiness.md` (notifications row).

**Steps.**

1. **Session ownership.** `YapYapApplication` creates the one `YapSession`; `MainActivity` only renders it, so
   rotation never restarts the core (`docs/gui/07` §2 already says so). `windowFocused` follows the activity's
   resume/pause or `ProcessLifecycleOwner`.
2. **`NodeService`.** A foreground service, declared in `androidApp`'s manifest,
   `foregroundServiceType="specialUse"` (with the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property) and a low-importance
   "connected" notification. Started with the app and on `BOOT_COMPLETED` (verify Android 15's boot-start
   restrictions allow `specialUse`). A prompt for the battery-optimization exemption
   (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). Briar (Tor P2P messenger on Android) is the precedent for keeping Tor
   alive in Doze; add alarms (`setExactAndAllowWhileIdle`) only if measurement shows the need.
3. **Notifications.** `AndroidNotificationSink` with channels for messages, calls and the service; the
   `POST_NOTIFICATIONS` runtime permission (API 33+). Extend the GUI-only `NotificationSink.notify(title, body)` with
   the room id so that tapping a notification opens that room (desktop sinks ignore it).

**Exit.** With the screen off and after `adb shell dumpsys deviceidle force-idle`, messages from the desktop arrive
as notifications; tapping one opens its room; rotation keeps Tor up; after a reboot the service is running again.

**Verify.** `./gradlew check`; Android unit tests; the manual checks above with `adb logcat`.

**Docs.** guide §8 (Android background behaviour); `docs/gui/08-feature-readiness.md` (notifications on Android).

## Phase 4 — Periodic-sync mode, background setting, battery and relay policy

**Goal.** The user chooses always-on or periodic sync; phones don't become relays by accident; the battery cost
is known.

**Read first.** `architecture/config-and-limits.md` (the four kinds of number), `routing/router/RouterConfig.kt`,
`routing/policy/RelaySelectionPolicy.kt`, `routing/presence/PingProvider.kt` (`currentSelfScore`),
`frontend/state.md`.

**Steps.**

1. **Setting.** A GUI preference with two values, always-on (default) and periodic, in the Notifications or
   Advanced settings pane.
2. **Periodic mode.** No service. After the app goes to the background, a grace period, then the node stops. A
   WorkManager `PeriodicWorkRequest` (15 min minimum, network constraint) starts the node, gives sync a
   time-boxed window well under the worker's ~10-minute limit, notifies, and stops. Start time-boxed; add a core
   "sync settled" signal only if measurement shows the box is wrong.
3. **Relay policy (owner decision to confirm before coding).** An always-on phone earns a relay score and would be
   picked to store and forward other people's messages and files, costing battery and mobile data. Recommendation:
   opt phones out by default with a local-mechanics `RouterConfig` field that makes the self-reported score 0;
   `RelaySelectionPolicy` already treats 0 as opted out.
4. **Battery.** Measure always-on over hours with `dumpsys batterystats` (and Battery Historian if useful). Tune
   ping or keepalive cadence only on evidence, and record the numbers here.

**Exit.** Both modes work; periodic mode delivers within its window; the always-on battery cost is recorded in
this file.

**Verify.** `./gradlew check`; Android unit tests; WorkManager runs forced with
`adb shell cmd jobscheduler run -f org.yapyap <job-id>`; the battery measurement.

**Docs.** guide §8; `docs/router.md` if the relay opt-out lands; the settings docs (`docs/gui/05-settings.md`).

## Phase 5 — Compact and Medium shell: navigation and layout

**Goal.** The shell works on a phone-width screen. Built in `commonMain` and checked first on a narrow desktop
window.

**Read first.** `docs/gui/02-layout-and-adaptive.md` (whole), `docs/gui/10-windows.md` (Mobile, W9),
`docs/gui/03-ux-patterns.md`; `frontend/components.md`, `frontend/state.md`; `MainShell.kt`, `ShellRail.kt`,
`RoomList.kt`, `RightPanel.kt`, `UserPanel.kt`, `SettingsModal.kt`.

**Steps.**

1. Window size classes per `02` §2: Compact < 600 dp, Medium 600–1023, Expanded 1024–1439, Wide ≥ 1440. They
   replace the single `WIDE_BREAKPOINT` in `MainShell.kt`.
2. Compact: the room list is the root screen with a 56 dp top app bar; chat is a pushed screen with system and
   predictive back (CMP `BackHandler`); the rail becomes a drawer; the user panel becomes bottom navigation; members
   and profile open as bottom sheets.
3. Medium: rail plus one pane, as a navigation stack with a back affordance in the header.
4. Full-screen on Compact: settings, create room, quick switcher, profile editor and the invite overlays.

**Exit.** Every shell destination is reachable on a narrow desktop window and on the phone AVD; Expanded and Wide
look unchanged.

**Verify.** `./gradlew check`; desktop run resized below 600 and 1024 dp; the phone AVD (once Phase 2 is done) or
a build showing the setup screens before that.

**Docs.** `docs/gui/07-implementation-plan.md` M4 status; `02` if a recommendation changed in practice.

## Phase 6 — Compact shell: touch and input polish

**Goal.** Full messaging flows work by touch.

**Read first.** `docs/gui/02` §3, `docs/gui/09-component-states.md` (touch: no hover), `ChatComposer.kt`,
`MessageActions.kt`, `SecondaryClick.kt` and its actuals, `composer/`.

**Steps.**

1. Long-press opens a context sheet, in place of the hover toolbar and right-click (`SecondaryClick.android.kt`).
   Hit targets ≥ 48 dp; 64–72 dp rows on Compact.
2. Composer: `imePadding`, `WindowInsets.safeDrawing` on the shell, a send button with multiline input (no
   Shift+Enter), the emoji picker as a sheet, autocomplete popups above the keyboard.
3. The message list stays at the bottom when the keyboard opens.
4. The setup wizard and the recovery-key modal work on a phone. Push-to-talk and keyboard shortcuts are hidden on
   touch.

**Exit.** On the phone AVD: set up, open a room, send with mentions, emoji and replies, use the message menu,
search, and change settings, all by touch.

**Verify.** `./gradlew check`; the phone AVD; desktop unchanged.

**Docs.** `docs/gui/07` M4 → done; `docs/gui/08` where touch changes readiness.

## Phase 7 — Android files, sharing and QR scanning

**Goal.** Attach, open, save and share files on Android; optionally scan invite QR codes.

**Read first.** `docs/gui/11-files-and-embeds.md`, `gui/platform/LocalFiles.kt` and its JVM actual,
`gui/files/`, `orchestrator/file/FileSource.kt`; guide §8 (file actions on mobile).

**Steps.**

1. `LocalFiles.android.kt`: `pickFiles` through `OpenMultipleDocuments` with a persistable URI permission,
   returning `FileSource.ContentUri`; `openFile` through a `FileProvider` URI (declared in `androidApp`'s manifest)
   and `ACTION_VIEW`; `saveFileCopy` through `CreateDocument`; `fileDropTarget` stays a no-op. An activity-result
   bridge (launchers registered in `MainActivity`, a `CompletableDeferred`) that survives activity recreation.
2. Check Coil, `AnimatedImage`, `VideoView`, `readImageSize` and `readVideoShape` on Android.
3. Receive `ACTION_SEND` / `ACTION_SEND_MULTIPLE`: pick a room, put the files in the attach tray.
4. Optional: scan invite QR codes with CameraX and ZXing core (no Google dependencies, so F-Droid-friendly).

**Exit.** A gallery photo goes Android → desktop; a file goes desktop → Android and opens and saves there; a file
above the small-file limit transfers over the WebRTC pull path.

**Verify.** `./gradlew check`; Android unit tests; the two-node runs above.

**Docs.** guide §8 (file actions on mobile done); `docs/gui/11-files-and-embeds.md` (Android notes).

## Phase 8 — Android voice calls

**Goal.** Voice calls between Android and the desktop.

**Read first.** `docs/av/design.md` (§8 media, §13), `docs/av/plan.md`, `media/MediaNative.kt`,
`JvmMediaNative.kt`, the Android sender actuals, `gui/state/CallController.kt`, `screens/shell/Call*.kt`;
`backend/concurrency.md` (native WebRTC objects closed only after joining their coroutines).

**Steps.**

1. `AndroidMediaNative` media: `JavaAudioDeviceModule` (hardware echo cancellation and noise suppression);
   `openMic` with the MIC role id; `setVolume` per track; `devices()` and `setPlayoutDevice` through `AudioManager`
   communication devices (earpiece, speaker, wired, Bluetooth); `voiceActivity` an empty flow (documented, as
   `MediaNative` allows).
2. Check the existing Android `tuneSender`, `receiverMid` and `addTrackOnOwnTransceiver` against a live call.
3. Permissions and audio: `RECORD_AUDIO`, `BLUETOOTH_CONNECT`; the `microphone` foreground-service type during
   calls; `MODE_IN_COMMUNICATION`, audio focus, a proximity wake lock on the earpiece.
4. Ringing: a full-screen-intent call notification with accept and decline. Telecom `ConnectionService` is
   deferred.
5. Capabilities: `video` and `screenShare` off on Android; the compact call bar and strip layouts.

**Exit.** Android and the desktop hear each other; mute, deafen and route switching work; the call survives screen
off; an incoming call rings while the app is in the background (always-on mode).

**Verify.** `./gradlew check`; Android unit tests; two-node calls on a real phone (an emulator's audio is not
enough for echo cancellation).

**Docs.** guide §8 (mobile media: voice on Android); `docs/av/design.md` §13; `docs/gui/08` (voice on Android).

## Phase 9 — Android release hardening and docs

**Goal.** A signed, minified release APK built by CI, survived a soak test.

**Read first.** `androidApp/build.gradle.kts` (the release build type), `composeApp/build.gradle.kts` (the desktop
ProGuard TODO and its notes on reflectively loaded classes), `.github/workflows/{android,desktop-release}.yml`,
`global/conventions.md`, `global/documentation.md`.

**Steps.**

1. R8 minify for the release build in `:androidApp`, with keep rules for the crypto providers, SQLCipher, `org.webrtc`
   JNI, kmp-tor, ktor and SQLDelight; the release APK passes the Phase 2 and 8 two-node checks.
2. Signing from env or `~/.gradle/gradle.properties`, never the repo; `versionCode` derived from `appVersion`
   (`gradle.properties`).
3. Per-ABI and universal APKs.
4. `.github/workflows/android-release.yml`: on a tag, build the signed APKs and attach them to the GitHub release
   (keystore from secrets).
5. Soak: Wi-Fi ↔ cellular switches, airplane mode toggles, hours of Doze, the OS killing the process, low storage.
6. F-Droid readiness notes (no proprietary dependencies, reproducible build settings).

**Exit.** A tagged build produces signed APKs that pass the soak list.

**Verify.** The CI release run; the soak list on a real phone.

**Docs.** guide §8, `.maister/docs/project/{tech-stack,roadmap,vision}.md`, README (install), INDEX.md.

---

## Phases 10–13 — iOS (outline; needs a Mac with Xcode)

Detail is worked out when this work starts; the compact shell (phases 5–6) already serves iOS.

- **10 — bring-up.** SQLCipher replaces the system `-lsqlite3` link (native-driver plus `PRAGMA key`); Tor
  through kmp-tor noexec / `resource-lib-tor`; the WebRTC framework for Ktor's iOS engine. `IosPlatform`: a
  Keychain keyring (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`), an `NWPathMonitor` network monitor, an
  os_log logger, Foundation file access with security-scoped URLs, a no-op config watcher, a media stub,
  `DeviceType.APPLE`.
- **11 — lifecycle.** The node runs only in the foreground; `beginBackgroundTask` flushes the outbox on the way
  out; `BGAppRefreshTask` gives opportunistic syncs with local notifications; resume triggers `WOKE` recovery.
  Without push, messages arrive when the app opens or in the windows the OS grants.
- **12 — GUI platform.** Document picker, share sheet, QuickLook, `UNUserNotificationCenter`, clipboard.
- **13 — voice.** `AVAudioSession` and CallKit. Incoming calls ring only while the app is in the foreground unless
  push exists.

## Future (not phased)

- **Relay-triggered push wake-ups** (`docs/push notification diagram.mmd`): UnifiedPush (Android, no Google), FCM or
  APNs. Needs a protocol addition (push-token registration with relays) and a relay-side sender, and sits against
  the "no dependent servers" premise: an owner design decision first.
- **More mobile media:** camera video, receive-only rendering of remote video and screen shares, screen share via
  MediaProjection (Android) or a ReplayKit extension (iOS; `docs/av/design.md` §13.5).
