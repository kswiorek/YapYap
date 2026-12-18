# Mobile — implementation plan

Status: planned 2026-12-13; Phase 1 (build bring-up), Phase 1b (Gradle 9, AGP 9, the Android app module),
Phase 2 (the core on Android), Phase 3 (background service and notifications), Phase 4 (background mode setting,
periodic sync, relay opt-out; the battery measurement is still to do), Phase 5 (the Compact and Medium shell),
Phase 6 (touch and the soft keyboard), Phase 7 (files and sharing; QR scanning deferred to android-finish Phase F), Phase 8 (voice calls)
and Phase 9 (the release build; its soak found WebRTC links that don't recover, since fixed in android-finish
Phases A and B) done. This is how the codebase gets
from "the Android and iOS targets compile" to a usable Android app (messaging, files, voice calls), with iOS
outlined for later. What is open after the spaces merge (emulator check, review cleanup, spaces on a phone, push,
decisions) is in `follow-ups.md`. Each phase is its own change
that leaves the app working, and is meant to be executed in a **fresh session** from this file alone.

Session-start prompt (paste it, with N filled in):

> Execute Phase N of `docs/mobile/plan.md`. Read its Ground rules, Current state and Phase N first, follow
> CLAUDE.md, and update the status table when done.

## Status

| Phase | Title                                                     | State   | Commit / notes |
|-------|-----------------------------------------------------------|---------|----------------|
| 0     | This plan                                                 | done    | 2026-12-13     |
| 1     | Android build bring-up and CI                             | done    | 2026-12-13     |
| 1b    | Gradle 9, AGP 9 and the Android app module                | done    | 2026-12-13     |
| 2     | Android core platform and first message                   | done    | 2026-12-13     |
| 3     | Process lifecycle, always-on service and notifications    | done    | 2026-12-13     |
| 4     | Periodic-sync mode, background setting, battery and relay | done    | 2026-12-13; battery measurement left (TODO in Phase 4) |
| 5     | Compact and Medium shell: navigation and layout           | done    | 2026-12-13     |
| 6     | Compact shell: touch and input polish                     | done    | 2026-12-13     |
| 7     | Android files, sharing and QR scanning                    | done    | 2026-12-14; QR scanning completed in android-finish Phases E–F (2026-12-18) |
| 8     | Android voice calls                                       | done    | 2026-12-14; the real-phone call is left for the owner |
| 9     | Android release hardening and docs                        | done    | 2026-12-14; soak found WebRTC links that don't recover (Outcome; fixed in android-finish Phases A and B); CI run with the real key and real-phone soak left for the owner |
| 10–13 | iOS (outline; needs a Mac with Xcode)                     | outline |                |

What phases 1–9 left over (the two WebRTC recovery gaps, backlogged fixes, QR invites, the real-phone checks, the
battery measurement and the first release) is planned in [`android-finish.md`](android-finish.md), phases A–K.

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
5. **Phones don't relay for others unless their user opts in** (Phase 4). "Relay for others" is a user setting,
   off by default on phones and on elsewhere; off, a device reports an availability of 0, which relay selection
   already reads as opted out.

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
  `adb install -r androidApp/build/outputs/apk/debug/androidApp-universal-debug.apk`. The release APKs (R8, one per
  ABI and a universal one, since Phase 9): `:androidApp:assembleRelease`, signed when the `yapyapStoreFile`,
  `yapyapStorePassword`, `yapyapKeyAlias` and `yapyapKeyPassword` Gradle properties are set (README, Releasing),
  unsigned otherwise. A release build and a debug build are signed by different keys, so one does not install over
  the other: `adb uninstall org.yapyap` first. A release build is not debuggable (no `run-as`); `adb root` reads its
  files on the AVDs, and its stack traces are obfuscated (`androidApp/build/outputs/mapping/release/mapping.txt`, or
  `-dontobfuscate` in `proguard-rules.pro` for a local check). Host (local JVM) tests:
  `:core:testAndroidHostTest` and `:composeApp:testAndroidHostTest`, sources in `src/androidHostTest`. Device tests
  need `withDeviceTest { instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }` in the module's
  `kotlin { android { } }` block (`:core` has it since Phase 2); they live in `src/androidDeviceTest` and run on a
  started emulator with `:<module>:connectedAndroidDeviceTest`.
- **Driving the emulator.** `adb shell uiautomator dump` lists Compose text and content descriptions with their
  bounds, so a script can tap by label (`adb shell input tap x y`) and read what is on screen, such as an invite
  code; `adb shell input text` types (`%s` for a space). The soft keyboard's Enter adds a newline in the composer;
  hide the keyboard (`input keyevent 4`) and send with `adb shell input keyboard keyevent 66`. A debug build allows
  `adb shell run-as org.yapyap` to read the app's files. To recreate the activity behind a system screen (a picker),
  switch dark mode (`adb shell cmd uimode night yes`, then `no`): `uiMode` is not in `configChanges`. "Don't keep
  activities" set through adb (`always_finish_activities`) does not take effect.
- **Driving the desktop app.** The session is Wayland and has no xdotool, so run the app in a rootful Xwayland
  window: `Xwayland :99 -geometry 1400x900 -decorate`, then `env -u WAYLAND_DISPLAY DISPLAY=:99 YAPYAP_X11=1
  ./gradlew :composeApp:run --args="--data-dir <scratch> --loopback --keyring-ns <ns>"`. With no window manager a
  script can resize the window (`XMoveResizeWindow`) and click and type through XTEST (`libX11`/`libXtst` from
  Python's `ctypes`); `import -display :99 -window root shot.png` takes a screenshot. Two loopback instances on that
  display share its clipboard, so one can paste the other's invite code. With two windows and no window manager,
  give the one to drive the input focus (`XRaiseWindow`, `XSetInputFocus`) or its clicks are lost; raising a window
  reorders `XQueryTree`'s list, so find it by id. Afterwards delete the data directories and
  `secret-tool clear service org.yapyap.<ns>`.
- **IDE.** A sync with Android enabled needs an IDE that knows the project's AGP (9.1.0): Android Studio 2026.2.3 and
  IntelliJ IDEA 2026.2.3 both do. IDEA's Android plugin knows AGP only up to 9.1, which is why the project is held
  there. Without an SDK configured, IntelliJ syncs the desktop and core as before.
- **Emulators.** AVDs `yapyap_phone` (Pixel 8) and `yapyap_tablet` (Pixel Tablet), both API 36 `google_apis`
  x86_64. Start one headless with `~/Android/Sdk/emulator/emulator -avd yapyap_tablet -no-window -no-audio
  -no-boot-anim -no-snapshot-save` (drop `-no-window` to see it). The emulator must be ≥ 37.3: 36.6.11 segfaulted at
  boot on this machine. adb is `~/Android/Sdk/platform-tools/adb`; `adb root` works on these images.
- **Phones and tablets.** Since Phase 5 the shell fits a phone (Compact) as well as a tablet, so `yapyap_phone` or
  a real phone works for GUI checks. The tablet AVD covers Medium (portrait, 800 dp) and Wide (landscape, 1280 dp);
  `adb shell wm size 1080x2340` and `wm density 420` turn it into a phone-sized screen (`wm size reset`,
  `wm density reset` after). Two devices on one adb need `-s <serial>` (or `ANDROID_SERIAL`).
- **Two-node checks** pair a desktop instance (the `.run` configurations, e.g. `Desktop app`) with the emulator.
  The emulator reaches the host's Tor network like any device; both sides use real Tor.
- **Same-change docs.** Each phase ends by updating this file's status table, `docs/guide.md` §8 and any doc whose
  subject it changed.

## Current state (2026-12-14)

- The build runs Gradle 9.9.4 and AGP 9.1.0 on the JetBrains Runtime 25 (Phase 1b took AGP 9.5.3; it went back to 9.1.0
  on 2026-12-16, the fallback below, so IntelliJ IDEA syncs with Android enabled). `:core` and `:composeApp` are
  Android-KMP libraries (`com.android.kotlin.multiplatform.library`, configured in `kotlin { android { } }`: one
  variant, no build types); the Android app is its own module, `:androidApp` (`MainActivity`, the manifest, launcher
  resources, `applicationId`, ABI filters, packaging, build types, AGP's built-in Kotlin). Android actuals and
  `YapYapApplication` stay in `composeApp`. Components the manifest declares (services, receivers, providers) may live
  in either module; the manifest itself is `androidApp`'s.
- The core runs on Android (Phase 2). The common `expect class OrchestratorFactory` declares only `create()`; each
  platform's has its own constructor: the desktop's `(dataDirectory, mode, loopback, keyringNamespace)`, Android's
  `(context, dataDirectory, loopback, keyringNamespace)` (always `FULL_CLIENT`, `DeviceType.ANDROID`), iOS's
  `(dataDirectory)`, whose `create()` is still `TODO()`. The entry point builds it and hands it to `YapSession`;
  on Android that is `YapYapApplication`, so `:androidApp` depends on `:composeApp` only.
- `JvmPlatform` and `AndroidPlatform` implement the seven `Platform` primitives. Both JVMs share, in
  `core/src/jvmCommonMain`, `NioFileAccess` (java.nio paths), `FileAppLogger` (the file log plus a console:
  standard output, or logcat on Android) and `networkKey`; `PollingNetworkMonitor` (commonMain) runs both network
  monitors. The desktop: `JavaKeyringSessionFactory` (java-keyring), `JvmNetworkMonitor` (interfaces, wall clock),
  `JvmEncryptedDriverFactory` (willena SQLCipher JDBC, hex passphrase, WAL, foreign keys, one connection),
  `JvmMediaNative` (webrtc-java), `JvmConfigFileWatcher` (WatchService). Android:
  `AndroidKeystoreKeyringSessionFactory` (each entry sealed by an AES-256-GCM key in AndroidKeyStore, bound to its
  service and account, one `AtomicFile` per entry under `noBackupFilesDir/keyring`), `AndroidEncryptedDriverFactory`
  (SQLCipher for Android 4.21.0 under `AndroidSqliteDriver`, same passphrase, WAL, foreign keys, one connection),
  `AndroidNetworkMonitor` (default-network callback, `elapsedRealtime` as the sleep clock), `AndroidMediaNative`
  (voice since Phase 8: one `PeerConnectionFactory` around a `JavaAudioDeviceModule` with the phone's echo canceller,
  outputs as communication devices with an `AudioRoute`, no input listed, no video, no voice detector),
  `AndroidFileAccess` (content URIs through `ContentResolver`) and a config watcher that never fires.
- Platform pieces that already exist for Android: `DataDirLock.android.kt` (file lock + `Process.myPid`),
  `createResourceLoader` (`TorBackend.android.kt`, `ResourceLoaderTorExec`; see Phase 1 for exec), and the WebRTC
  sender actuals `tuneSender`, `receiverMid`, `addTrackOnOwnTransceiver` (through `getNative()`; the transceivers
  are read through `withTransceivers`, never `getTransceivers()`, which disposes the held sender; Phase 8).
  iOS has `DataDirLock.ios.kt` (posix `flock`), the noexec Tor loader, and stubbed sender actuals.
- `BootConfig.localDeviceType` comes from the factory (`DeviceType.ANDROID` and `APPLE` exist in the protocol).
- The Android host-test fixtures (`core/src/androidHostTest/.../PlatformTestFixtures.android.kt`) give an in-memory
  database (JDBC sqlite-driver) and `NioFileAccess`; the WebRTC engine fails, as the local JVM has no `org.webrtc`
  natives. Only the opt-in integration tests call them. CI runs `:core:testAndroidHostTest` and
  `:composeApp:testAndroidHostTest`. `:core` has device tests (`core/src/androidDeviceTest`, 18): the keyring, the
  SQLCipher driver, `AndroidFileAccess`, the network monitor and a sender kept usable after `receiverMid`; CI does
  not run them.
- GUI mobile actuals: `LocalFiles.android.kt` (Phase 7) picks, opens and saves through the system's picker, viewers
  and save dialog, with `DocumentRequests` as the activity-result bridge and `StoredFileProvider` serving stored
  copies; `LocalFiles.ios.kt` throws "Files are not available on this device yet";
  `platformNotificationSink()` is `AndroidNotificationSink` on Android and `NoOp` on iOS; `resolveDataDirectory()` is
  `filesDir/yapyap` on Android and `Library/Application Support/yapyap` on iOS. `platformCapabilities()` turns
  `video`, `screenShare` and `voiceDetection` off on Android and iOS; `askCallPermissions()` asks for the microphone
  (and Bluetooth) through `PermissionRequests` on Android and is true elsewhere (Phase 8).
- Lifecycle (Phase 3): `YapYapApplication` (in `composeApp`) builds the factory and the one `YapSession` and never
  stops it; `MainActivity` (in `androidApp`) only renders it, sets `windowFocused` from resume/pause, handles
  rotation in place (`configChanges`), and asks for `POST_NOTIFICATIONS`, then once for the battery-optimization
  exemption (always-on mode only). `YapSession` owns the `MessageNotifier` and the `CallNotifier`, one each per
  Running node; the latter hands a ringing call (window not focused) and the current call to `CallSink`, which is
  `AndroidCallSink` on Android (Phase 8: a call notification on the `calls` channel and the Telecom self-managed
  account from android-finish Phase G; the call audio mode, audio focus, routing and proximity lock live in
  `AndroidMediaNative`, android-finish M3). In the always-on
  mode `NodeService` (`specialUse` foreground service) runs while the node is Running: `BackgroundRunner` starts it
  on Running, or as the app leaves the screen during a boot (later Android 12+ refuses a background start without
  the battery exemption), and stops it in every other settled state; `BootReceiver` starts it on `BOOT_COMPLETED` and
  `MY_PACKAGE_REPLACED`, and the service then starts the session. During a call the service is a `microphone`
  service too; in the periodic mode it runs only during a call. The manifest also asks for `INTERNET` and `ACCESS_NETWORK_STATE` and turns backup off
  (`allowBackup="false"`, `res/xml/data_extraction_rules.xml` excludes everything).
- Touch (Phase 6): input-dependent behaviour asks `touchInput()` (`gui/platform/TouchInput.kt`, true on Android
  and iOS), sizes ask the width class. A long-press on a message opens its actions as a bottom sheet
  (`components/YapActionList.kt` in a sheet the shell hosts, opened through `LocalOpenSheet`); right-click is the
  desktop's (`components/SecondaryClick.kt`, common). The composer has a send button (the keyboard's Enter adds a
  newline), and the emoji picker is a sheet on Compact. Messages are not selectable on touch. Settings hide Keybinds,
  "Send with Enter" and push-to-talk. Since Phase 7 a long-press on an attachment leads the sheet with its name, Open
  and Save a copy (`LocalPressedTarget` says what the press was on), and a tap shows a playing video's controls.
  Since Phase 8 a long-press on a call participant gives its mute and volume as a sheet, and the call controls take
  48 dp on Compact.
- The shell picks its layout by `WidthClass` (Phase 5; `components/WidthClass.kt`, measured at `AppRoot` after the
  interface zoom and provided as `LocalWidthClass`): Compact < 600 dp, Medium < 1024, Expanded < 1150, Wide. Compact
  (`screens/shell/CompactShell.kt`): a 56 dp top bar (menu, title, find), the room list, Friends or the inbox above a
  bottom navigation bar (Chats, Friends, Inbox, You); the chat is a pushed screen; the rail is a drawer; You, members
  and profiles are bottom sheets (`components/YapBottomSheet.kt`); search, pinned and threads cover the chat. Medium:
  the rail beside one pane, the chat stacked over the room list with a back arrow in its header. Expanded and Wide
  are the desktop layouts. Dialogs that use `components/YapModal.kt` (create room, add members, quick switcher,
  profile editor, sponsor, the invite overlay) and settings fill a Compact window; short cards (the recovery key,
  confirmations, a member's actions, leaving a room, an incoming call) stay cards.
- Back: `components/BackPressHandler.kt` wraps navigationevent-compose's `NavigationBackHandler` (system and
  predictive back on Android, Esc on the desktop); the last one composed and enabled wins. Every `ScrimOverlay` takes
  back (it dismisses, or swallows it when the overlay has no dismiss), settings pop a pushed pane first, and the
  stacked shell walks outwards: the panel over the chat, the chat, the Compact inbox, Friends. The drawer opens from
  its button only (no edge swipe, by decision in Phase 6), and the predictive-back gesture has no preview
  animation.
- Insets: the activity is edge-to-edge with `windowSoftInputMode="adjustResize"`, and `AppRoot` pads by
  `WindowInsets.safeDrawing` (system bars, cutout and the keyboard), so the app shrinks above the keyboard. A message
  list at its newest message stays there when it shrinks (`KeepEndOnResize`, `screens/shell/MessagePane.kt`).
- `NotificationSink.notify(roomId, title, body, silent)`: Android posts one notification per room (tag = room id)
  on the `messages` channel, and a tap sends an `OPEN_ROOM` intent that `RoomIntents.open` turns into
  `YapSession.openRoom`; the shell opens `roomToOpen`. Android-only resources (notification icon, channel names) live
  in `composeApp/src/androidMain/res` (`org.yapyap.composeapp.R`).
- `NetworkStateTracker` (in `transport/network/NetworkMonitor.kt`) is pure change detection; `PollingNetworkMonitor`
  wraps it for both platforms (2 s polls, a change settles over two, a sleep-clock jump over 30 s is a wake-up).
- `FileSource.ContentUri` reads through `AndroidFileAccess`; the picker produces it, with the read grant persisted
  (Phase 7). Other apps' shares (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`) arrive through `ShareReceiver` as
  `YapSession.incomingShare`; the shell asks for the room and fills its tray (copy-only) and composer. `MainActivity`
  is `singleTask`, so a share reaches the running app through `onNewIntent`.
- Background mode (Phase 4): the user picks always on (the Phase 3 node service) or periodic (no service; the node
  stops a minute after the app leaves the screen, and WorkManager boots it every 15 to 45 minutes for a sync window),
  in Notifications → "In the background". `BackgroundRunner` (`composeApp` androidMain) carries both.
- Relaying: `DefaultRelaySelectionPolicy` picks relays by self-reported reliability; a score of 0 means "opted out".
  Phones report 0 unless their user turns "Relay for others" on (`RouterConfig.relayForOthers`, default by device
  type in `wiring/runtimeDefaultsFor`).
- Release build (Phase 9): R8 with `androidApp/proguard-rules.pro` (BouncyCastle's provider package; the libraries
  bring the rest), resource shrinking, signing from Gradle properties, an APK per ABI and a universal one,
  `versionCode` from `appVersion` (times ten, plus the ABI's digit), no dependency-info block. A `v*` tag runs
  `.github/workflows/android-release.yml`, which builds them signed and attaches them to the GitHub release.
- An earlier push design exists in `docs/push notification diagram.mmd` (a relay sends an APNs/FCM data push, the
  app wakes, boots Tor and syncs). It is not part of this plan (§Future).

## File map

- Core platform: `core/src/commonMain/kotlin/org/yapyap/wiring/{Platform.kt, OrchestratorFactory.kt,
  DefaultNodeAssembler.kt}` (`createOrchestrator`), `core/src/{jvmMain,androidMain,iosMain}/kotlin/org/yapyap/wiring/
  OrchestratorFactory.*.kt` (`JvmPlatform`, `AndroidPlatform`). Android's primitives under
  `core/src/androidMain/kotlin/org/yapyap/`: `crypto/AndroidKeystoreKeyringSessionFactory.kt`,
  `persistence/AndroidEncryptedDriverFactory.kt`, `transport/network/AndroidNetworkMonitor.kt`,
  `media/AndroidMediaNative.kt`, `orchestrator/file/io/AndroidFileAccess.kt`, `logging/Logcat.kt`. Shared by both
  JVMs: `core/src/jvmCommonMain/kotlin/org/yapyap/{orchestrator/file/io/{NioFileAccess,ChannelPositionedHandle},
  logging/FileAppLogger,transport/network/NetworkKeys}.kt`.
- Platform member interfaces (under `core/src/commonMain/kotlin/org/yapyap/`): `crypto/store/KeyringSession.kt`,
  `transport/network/NetworkMonitor.kt`, `persistence/DatabaseFactory.kt` + `DatabaseInitializer.kt`,
  `logging/AppLogger.kt`, `config/ConfigFileWatcher.kt`, `orchestrator/file/io/FileAccess.kt`,
  `orchestrator/file/FileSource.kt`, `media/MediaNative.kt`.
- Platform `expect fun`s: `transport/tor/backend/TorBackend.kt` (`createResourceLoader`),
  `orchestrator/boot/DataDirLock.kt`, `transport/webrtc/backend/{TrackSending,SenderTuning,SenderTrackId}.kt`
  (Android's read transceivers through `core/src/androidMain/.../transport/webrtc/backend/Transceivers.kt`).
- Build: `settings.gradle.kts` (the `enableAndroid` rule, `:androidApp` inclusion), `core/build.gradle.kts`,
  `composeApp/build.gradle.kts`, `androidApp/build.gradle.kts` (release build, signing, ABI splits),
  `androidApp/proguard-rules.pro`, `gradle/libs.versions.toml`, `gradle.properties` (`appVersion`),
  `gradle/gradle-daemon-jvm.properties`, `.github/workflows/{android,android-release,desktop-release}.yml`; install
  and release steps in `README.md`.
- Android app: `androidApp/src/main/AndroidManifest.xml`, `androidApp/src/main/kotlin/org/yapyap/MainActivity.kt`,
  `androidApp/src/main/res/` (`xml/data_extraction_rules.xml`, `xml/file_paths.xml`).
- GUI: `composeApp/src/androidMain/kotlin/org/yapyap/{YapYapApplication,NodeService,BootReceiver,BackgroundRunner,
  SyncWorker,LingerWorker,CallDeclineReceiver}.kt`,
  `composeApp/src/androidMain/kotlin/org/yapyap/gui/session/{NotificationSink.android,AndroidNotifications,
  ShareReceiver,AndroidCallSink,AndroidTelecom,YapTelecomService}.kt`,
  `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/{LocalFiles.android,FileSources.android,DocumentRequests,
  StoredFileProvider,PermissionRequests,CallPermissions.android,QrScanner.android,QrScanRequests,QrScanActivity,
  QrCodeAnalyzer,QrCodeDecoder}.kt`,
  `composeApp/src/{jvmMain,androidMain,iosMain}/kotlin/org/yapyap/gui/capabilities/Capabilities.*.kt`, `composeApp/src/androidMain/kotlin/org/yapyap/gui/media/{ReadHeader.android,ImageSize.android,
  VideoShape.android}.kt`,
  `composeApp/src/androidMain/res/`,
  `composeApp/src/iosMain/kotlin/org/yapyap/MainViewController.kt`, and under
  `composeApp/src/commonMain/kotlin/org/yapyap/gui/`: `session/{YapSession,NotificationSink,DataDir,
  BackgroundModeChoice,CallSink}.kt`, `prefs/UiPreferences.kt` (`BackgroundMode`),
  `platform/{LocalFiles,TouchInput,CallPermissions}.kt`, `screens/shell/{MainShell,CompactShell,ChatHeader,
  ChatComposer,MessageRow,MessagePane,InviteQr,FolderMenu,ProfileCard,SpacePane,SpaceRailColumn,CompactShell,
  ShellOverlays,CallBar,CallStrip,AudioOutputControl}.kt`,
  `state/{CallController,CallNotifier,MessageNotifier,MonotonicClock}.kt`, `composer/EmojiPicker.kt`,
  `screens/settings/{SettingsModal,VoicePane}.kt`, `session/IncomingShare.kt`, `files/{AttachmentView,FileActions,AttachTray}.kt`,
  `media/{VideoPlayer,Lightbox}.kt`,
  `components/{WidthClass,BackPressHandler,YapModal,YapBottomSheet,YapActionList,YapActionMenu,YapTouchTarget,
  YapCountBadge,SecondaryClick,ScrimOverlay}.kt`,
  `capabilities/Capabilities.kt`.
- Tests: `core/src/androidHostTest/.../PlatformTestFixtures.android.kt`, `core/src/androidDeviceTest/`,
  `core/src/jvmTest/.../ArchitectureTest.kt`,
  `PublicApiSurfaceTest`, `GuiApiBoundaryTest` (scans `composeApp/src` and `androidApp/src`).
- Docs: `docs/guide.md` §5 and §8, `docs/transport.md` (network changes), `docs/gui-api.md`,
  `docs/gui/{02-layout-and-adaptive,07-implementation-plan,08-feature-readiness,10-windows,11-files-and-embeds}.md`,
  `docs/webrtc-health.md`,
  `docs/av/design.md` §8.3 and §13, `docs/push notification diagram.mmd`.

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

**Outcome (2026-12-13).**

- **Factory.** The common class declares only `create()`. The desktop's constructor keeps its shape
  `(dataDirectory, mode, loopback, keyringNamespace)`; Android's is `(context, dataDirectory, loopback,
  keyringNamespace)`, with no mode (a phone is a `FULL_CLIENT`) and the dev options kept for two-instance profiles;
  iOS's is `(dataDirectory)`. `YapSession` takes the factory; `PublicApiSurfaceTest` and `GuiApiBoundaryTest` needed
  no change (`OrchestratorFactory` was already listed). `:androidApp` now depends on `:core`, because `MainActivity`
  builds the factory; once Phase 3 moves the session into `YapYapApplication` (in `composeApp`), that class can build
  it and the dependency can go.
- **`jvmCommonMain`** is wired by hand (`dependsOn`), which turns the default hierarchy template off unless
  `applyDefaultHierarchyTemplate()` is called explicitly; without it the iOS source sets lose `iosMain`. It holds
  `NioFileAccess` (was `JvmFileAccess`) with `ChannelPositionedHandle`, `FileAppLogger` (was `JvmAppLogger`; it takes
  the platform's console as a function) and `networkKey`. The poll, settle and wake loop of `JvmNetworkMonitor` moved
  to `PollingNetworkMonitor` in commonMain, so both monitors share it; `NoEngineTracks` moved to commonMain too.
- **Keyring.** One file per entry, named by the hex of its service and account, holding the GCM IV and ciphertext;
  the service and account are the AAD, so an entry copied onto another name does not open. `AtomicFile` keeps the
  old value if a write is cut off. Reading a missing entry throws, as java-keyring does (`DefaultKeyStore` maps that to
  absent); deleting one is a no-op. The Keystore key (`org.yapyap.keyring`) needs no user authentication, because
  the node must run unattended (Phase 3). One process-wide lock covers key creation and the files.
- **SQLCipher for Android** (4.21.0, with `androidx.sqlite` 2.7.1) does not load its native library itself:
  `System.loadLibrary("sqlcipher")` runs once. The database opens without the WAL flag, so the pool keeps one
  connection, and then switches with `PRAGMA journal_mode = WAL`. A wrong key fails at open (SQLCipher reads the
  schema there), and the corruption handler never deletes the file.
- **Network monitor.** One per process. The default-network callback keeps the current key set and
  `PollingNetworkMonitor` reads it every 2 s, with `SystemClock.elapsedRealtime` as the sleep clock (it counts deep
  sleep). Airplane mode on the emulator: OFFLINE put Tor in `NoNetwork` at once; on return, ONLINE, then SWITCHED 4 s
  later when the IPv6 address arrived (one extra Tor refresh, harmless). The session to the desktop reopened within
  a second, and the transport was `Online` again after 3 min 24 s, when Tor had re-uploaded the descriptor for the
  new IP and the self-dial passed (the same code path as on the desktop). Not handled yet: `onBlockedStatusChanged`
  (Doze or data saver blocking the app while the default network stays up), and the 30 s wake gap may fire on every
  screen-off suspend. Phase 3 measures both.
- **Media.** `PeerConnectionFactory.initialize` runs once per process. The factory builder's default audio device
  module is created although nothing uses it yet; Phase 8 configures it. `withSound` is ignored. The media methods
  throw "Calls are not built on Android yet"; the device lists are empty.
- **Config watcher:** `ConfigStore.updateUser` updates the config flow without a watcher (checked in the code), so
  Android's never fires.
- **Manifest:** `INTERNET` and `ACCESS_NETWORK_STATE`; backup off (`allowBackup="false"`, and
  `data_extraction_rules.xml` excludes every domain from cloud backup and device transfer).
- **Checked.** `check` without an SDK: core `jvmTest` 1792, composeApp `jvmTest` 460 (unchanged). Android host
  tests: core 1351, composeApp 320. `:core:connectedAndroidDeviceTest` on `yapyap_tablet`: 16 of 16 (keyring 8,
  SQLCipher 3, file access 3, network monitor 2). Two-node run, real Tor on both sides: the desktop node (a temporary
  harness on the public GUI API, with its own keyring namespace; not committed) created a network; the tablet chose
  "Join with a new account", and its invite code, read off the screen, was pasted into `sponsorNewcomer`; the tablet
  joined within seconds. A room, then messages both ways; a 20 KB file desktop → Android landed in the Android file
  store with the same SHA-256. Both restarted (the app force-stopped, the desktop node stopped and started on the
  same data): both came straight back to `Running` with the same accounts, room and history, and exchanged a message
  each way again. The test data was wiped afterwards (`resetApp` on the desktop, `pm clear` on the tablet).
- **Found for later phases:** the soft keyboard's Enter adds a newline in the composer and there is no send button
  (Phase 6 step 2); the two-node run sent with a hardware-keyboard Enter.
- **Left for the owner:** the same run with the real desktop GUI (`Desktop app`) in place of the harness, and on an
  arm64 device (only the x86_64 emulator ran).

## Phase 3 — Process lifecycle, always-on service and notifications

**Goal.** The node outlives the activity, keeps running in the background, and shows notifications.

**Read first.** `frontend/state.md`, `frontend/gui-boundary.md`; `YapSession`, `MessageNotifier`,
`NotificationSink`, `MainActivity`, `YapYapApplication`; `docs/gui/08-feature-readiness.md` (notifications row).

**Steps.**

1. **Session ownership.** `YapYapApplication` creates the one `YapSession`; `MainActivity` only renders it, so
   rotation never restarts the core (`docs/gui/07` §2 already says so). `windowFocused` follows the activity's
   resume/pause or `ProcessLifecycleOwner`. `YapYapApplication` then builds the `OrchestratorFactory` too, and
   `:androidApp`'s dependency on `:core` (added in Phase 2 for `MainActivity`) goes.
2. **`NodeService`.** A foreground service, declared in `androidApp`'s manifest,
   `foregroundServiceType="specialUse"` (with the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property) and a low-importance
   "connected" notification. Started with the app and on `BOOT_COMPLETED` (verify Android 15's boot-start
   restrictions allow `specialUse`). A prompt for the battery-optimization exemption
   (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). Briar (Tor P2P messenger on Android) is the precedent for keeping Tor
   alive in Doze; add alarms (`setExactAndAllowWhileIdle`) only if measurement shows the need.
3. **Notifications.** `AndroidNotificationSink` with channels for messages, calls and the service; the
   `POST_NOTIFICATIONS` runtime permission (API 33+). Extend the GUI-only `NotificationSink.notify(title, body)` with
   the room id so that tapping a notification opens that room (desktop sinks ignore it).
4. **Network monitor in the background** (Phase 2 outcome). With the service running and the screen off, watch
   `NETWORK_CHANGED` in logcat: whether the 30 s wake gap fires on every suspend (each one refreshes Tor), and
   whether Doze or data saver block the app while the default network stays up (`onBlockedStatusChanged`, which
   `AndroidNetworkMonitor` ignores). Change the monitor only on what this shows.

**Exit.** With the screen off and after `adb shell dumpsys deviceidle force-idle`, messages from the desktop arrive
as notifications; tapping one opens its room; rotation keeps Tor up; after a reboot the service is running again.

**Verify.** `./gradlew check`; Android unit tests; the manual checks above with `adb logcat`.

**Docs.** guide §8 (Android background behaviour); `docs/gui/08-feature-readiness.md` (notifications on Android).

**Outcome (2026-12-13).**

- **Session ownership.** `YapYapApplication` builds the factory and the one `YapSession` and never stops it;
  `MainActivity` only renders it, so `:androidApp` depends on `:composeApp` alone. `windowFocused` follows the
  activity's resume and pause, and starts false (nothing is on screen until an activity resumes). The activity also
  handles rotation, resizing and keyboard changes in place (`configChanges`), so the GUI keeps the open room, scroll
  positions and drafts. `App` starts the session only if nothing has (the service may have), since a second
  `start()` would boot the core twice.
- **Notifier in the session.** `MessageNotifier` moved from the shell's composition into `YapSession`: one per
  Running node, so notifications need no window (the desktop behaves as before). `YapSession.roomToOpen` carries a
  room asked for from outside the shell; the shell opens it like a room-list click.
- **`NotificationSink.notify(roomId, title, body, silent)`.** The desktop sinks ignore the room and `silent` (the
  desktop plays its own sound through `NotificationSound`); on Android `silent` makes the in-app sound switch work.
  `AndroidNotificationSink` posts one notification per room on the `messages` channel (importance high), replaced by
  the room's next message (tag = room id). A tap sends an `OPEN_ROOM` intent with the room in its data URI (so each
  room keeps its own pending intent) and `NEW_TASK | CLEAR_TOP | SINGLE_TOP`; `RoomIntents.open` ignores other intents
  and
  ones replayed from recents. No calls channel yet: Phase 8 adds it with the ringing notification.
- **`NodeService`** (`specialUse`, with the subtype property; a quiet ongoing notification on the `node` channel,
  importance low). `YapYapApplication` starts it when the node is Running and stops it when the node settles anywhere
  else (setup, reset, failed, stopped), so a device without an account never shows it. `BootReceiver` starts it on
  `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` (both exempt from the background-start limits, and `specialUse` is not
  among Android 15's boot-restricted types); the service then starts the session itself. `START_STICKY`; a refused
  foreground stops the service. Android-only resources (status-bar icon from the mono logo, channel and service
  text) live in `composeApp/src/androidMain/res`, which the KMP library plugin packs with `androidResources`.
- **Permissions.** `MainActivity` asks for `POST_NOTIFICATIONS` (Android 13+), then once (a flag in
  `SharedPreferences`) for the battery-optimization exemption.
- **Checked on `yapyap_tablet`** (API 36) against a desktop node (a temporary harness on the public GUI API, real
  Tor, deleted after). No service during setup; once Running the service is foreground with type `0x40000000`. No
  notification while the activity is resumed. Screen off and `deviceidle force-idle`: a message arrived as a
  notification within 5 s, also after the activity was destroyed. A tap opened the room both on a cold start and
  through `onNewIntent` (one activity instance). Two rotations kept the process, the Tor child (same PIDs) and the
  open room. After `adb reboot`, after `adb install -r` and after `kill -9` the service came back on its own (boot
  and update through `BootReceiver`, the kill as a sticky restart in about 2 s), with Tor, and messages notified.
- **Network monitor in the background (step 4).** In about 1 h 40 min of screen-off time and forced deep idle the
  monitor logged no change, and Tor kept working. A foreground service keeps network access in Doze and under Data
  Saver: with Data Saver on, and separately in forced deep idle with the battery exemption removed, messages still
  notified within 5 s. Even the sticky restart after a kill entered the foreground without the exemption. So the
  exemption is for vendors' battery managers, app standby and background starts, and `onBlockedStatusChanged` needs
  no handling. The 30 s wake gap could not be measured: the emulator holds `emulator_wake_lock` and its kernel never
  suspended (`suspend_stats` 0). A real phone with the screen off will suspend between packets, so whether every
  resume reports `WOKE` (and refreshes Tor) is left for Phase 4's battery measurement on a phone. `AndroidNetworkMonitor`
  is unchanged.
- **Tests.** `check` without an SDK: core `jvmTest` 1792, composeApp `jvmTest` 460 (`MessageNotifierTest` now asserts
  the room and `silent`). Android host tests: core 1351, composeApp 320. The test data was wiped afterwards
  (`resetApp` on the desktop node, `pm clear` on the tablet).
- **For Phase 4.** The mode setting plugs into `YapYapApplication.keepNodeServiceWithNode` (the service follows the
  node in always-on mode) and `BootReceiver`; the battery prompt in `MainActivity` belongs to always-on mode only.
- **Left for the owner:** the same checks on a real arm64 phone, with the real desktop GUI on the other side.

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
4. **Battery.** Measure always-on over hours with `dumpsys batterystats` (and Battery Historian if useful), on a
   real phone: the emulator never suspends. Check there too whether each resume from suspend reports `WOKE` and
   refreshes Tor (Phase 3 outcome). Tune ping or keepalive cadence only on evidence, and record the numbers here.

**Exit.** Both modes work; periodic mode delivers within its window; the always-on battery cost is recorded in
this file.

**Verify.** `./gradlew check`; Android unit tests; WorkManager runs forced with
`adb shell cmd jobscheduler run -f org.yapyap <job-id>`; the battery measurement.

**Docs.** guide §8; `docs/router.md` if the relay opt-out lands; the settings docs (`docs/gui/05-settings.md`).

**Outcome (2026-12-13).**

- **Setting.** `NotificationPrefs.background` (`BackgroundMode.ALWAYS_ON`, the default, or `PERIODIC`) in the GUI's
  `ui-prefs.json`, shown as "In the background" in the Notifications pane where `backgroundModeChoice()` is true
  (an `expect fun`: Android only).
- **`BackgroundRunner`** (`composeApp` androidMain, built by `YapYapApplication`) follows the mode. Always on: what
  Phase 3 built (the node service follows the node) and no workers. Periodic: the service stops, a unique
  `PeriodicWorkRequest` (15 min, network constraint, `KEEP`) is scheduled on every process start, the node boots
  when the activity resumes, and when it pauses a `LingerWorker` holds the node for `LINGER` (1 min after the last
  pause). `SyncWorker` boots the node and holds it for `SYNC_WINDOW`. Both are holds: the node stops when the last
  one ends while the app is off screen and the mode is still periodic, also when WorkManager cancels a worker; that
  is judged under the session's lock, when the stop would run. The
  linger runs as a worker because Android freezes a cached process: a coroutine timer would not fire until the next
  thaw. `BootReceiver` starts the service only in the always-on mode (the broadcast's process start re-schedules the
  periodic work); `MainActivity` asks for the battery exemption only in the always-on mode.
- **`YapSession`.** Boots, stops, resets and the desktop's shutdown (`awaitStop()`) hold one lock, so a stop asked
  for during a boot waits for it instead of finding nothing to stop; `stopNode()` stops the node and keeps the
  session, and `startIfStopped()` boots it again, each deciding under the lock. Callers create the
  orchestrator from the main thread (the runner switches to it), so the activity, the service and the workers create
  one.
- **Relay policy** (owner decision 5). `RouterConfig.relayForOthers`, a user setting ("Relay for others", Advanced →
  Router). `wiring/runtimeDefaultsFor(deviceType)` makes the defaults the settings apply onto: off for `ANDROID` and
  `APPLE`, on for `DESKTOP` and `HEADLESS`; `ConfigStore` and the derivation helpers take those defaults instead of
  `RuntimeConfig()`. Off, `PingProvider` reports an availability of 0, which `DefaultRelaySelectionPolicy` already
  reads as opted out. Until a peer's first ping after it restarts, it judges a phone by its measured score alone, so
  a deposit can still land in that window. `WorkManager` 2.12.0 (`work-runtime`) brings no Google Play Services
  (checked in the release runtime classpath).
- **Checked on `yapyap_tablet`** (API 36) against a desktop node (a temporary harness on the public GUI API, real
  Tor, deleted after):
  - *Choosing Periodic* stopped the node service and scheduled the periodic work, whose first run starts at once.
  - *Leaving the app:* the node stopped 60 s after Home when nothing else held it, and when a sync window was
    running it stopped 2 s after that window ended (3 min after it began). A switch away and back within the
    minute kept the node up; it stopped 60 s after the second Home. Opening the app booted it again (Tor up in 2 s,
    no Stopped screen seen).
  - *Delivery:* a message sent while the node was stopped notified 5 s after its sync run began (Tor came up in
    1 s from its cached state, and the desktop pushed as soon as the link opened). The run stopped the node 3 min
    after it began.
  - *Scheduling, measured:* JobScheduler gave each run a 5-minute timeout (the plan assumed 10), so
    `SYNC_WINDOW` (3 min) keeps a margin both ways. The run due at 16:15 was still waiting at 16:26 with every
    constraint met: on this idle device JobScheduler had started no job of any app for 40 minutes, holding ready
    jobs of apps outside the active standby bucket until five are ready or 31 minutes pass
    (`max_non_active_job_batch_delay_ms`), and Doze stretches it further. So periodic runs come 15 to about 46
    minutes apart; the setting's text says "every 15 to 45 minutes, less often while the phone sleeps". This run was
    then forced (`cmd jobscheduler run -f -n androidx.work.systemjobscheduler org.yapyap <id>`). WorkManager
    declines a forced run before the period is due (the job ends within milliseconds), so the plan's forced-run check
    works only once the run is due. The time box held; no "sync settled" signal is needed.
  - *Reboot in periodic mode:* the process came up on the boot broadcasts with no service, node or Tor, and the
    periodic job was still scheduled. *Back to Always on:* the job was cancelled, the service started with the node,
    Tor stayed up in the background, and a message notified within 1 s.
- **Checked on a Galaxy S25+** (SM-S936B, Android 17, arm64) in the always-on mode: it joined the harness's network
  through the setup screens (invite code read off the screen), received messages in the open room, and with the app
  in the background a message raised its notification at once. The phone's data was wiped afterwards (`pm clear`).
- **Tests.** `check` without an SDK: core `jvmTest` 1796 (`SettingsTest`: phone defaults and the opt-in surviving a
  reload; `PingProviderTest`: the reported availability with and without relaying), composeApp `jvmTest` 460.
  Android host tests: core 1353, composeApp 320. The background runner has no unit test: it is glue over
  WorkManager and the activity lifecycle, checked on the device as above. The harness node was wiped (`resetApp`),
  the tablet cleared (`pm clear`).
- **Found for later:** the connection banner reads "Connecting to Tor… 14%%": Compose resources leave `%%` as it is,
  on every platform and in three more strings (in the roadmap's technical debt). A sync that pulls a backlog posts each message to its room's notification in turn, so a long
  backlog may alert repeatedly (only single messages were checked).
- **Battery: not measured yet (TODO, owner).** The phone was needed back before a run of hours could start; see
  the procedure below. Until then the always-on cost is unknown, and so is whether each resume from suspend reports
  `WOKE` (Phase 3's open question). Ping and keepalive cadences are unchanged.

**Battery measurement (TODO).** On a real phone (the emulator never suspends), overnight if possible:

1. Install the debug APK, onboard against the desktop app, open a room; choose the mode (always on first; periodic
   on another night for comparison). In the always-on mode grant the battery exemption.
2. On USB: `adb shell dumpsys batterystats --reset`, then unplug, turn the screen off and leave the phone. If
   someone can, send it a message from the desktop now and then and note when it notifies.
3. Plug back in and at once: `adb shell dumpsys batterystats > all.txt`, `adb shell dumpsys batterystats
   org.yapyap > yapyap.txt`, `adb shell dumpsys battery`. Record here: the hours on battery and the level drop, the
   app's estimated power (mAh) and share, its CPU time, wake locks and Wi-Fi/mobile bytes, and the time in deep idle.
4. `adb shell run-as org.yapyap grep NETWORK_CHANGED files/yapyap/logs/yapyap.log`: if `change=WOKE` shows up on
   most resumes, each one refreshes Tor, and the 30 s wake gap (`NetworkStateTracker`) needs a rethink.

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

**Outcome (2026-12-13).**

- **Width classes** (`components/WidthClass.kt`): Compact < 600 dp, Medium 600–1023, Expanded 1024–1149, Wide
  ≥ 1150. Wide starts at 1150, not the 1440 of `02` §2: that is where the old `WIDE_BREAKPOINT` docked the side
  panel, so the default 1280 dp desktop window keeps its docked panel and Expanded and Wide look as before. `AppRoot`
  measures the window after the interface zoom and provides `LocalWidthClass`; `MainShell` switches on it.
- **Compact** (`screens/shell/CompactShell.kt`). The root is a 56 dp top bar (menu, app name, find, which opens the
  quick switcher) over the room list, with a bottom navigation bar: Chats, Friends, Inbox and You. Friends and the
  inbox (`InboxPage`, the popout's content) replace the list in place; You opens a sheet with the account, Edit
  profile and Settings (the desktop user panel). The drawer holds the rail: Home, Friends, Inbox, New room, Sponsor
  a device. A chat is a pushed screen whose header has a back arrow, the search as an icon (no search field) and no
  close button. Members and profiles open as a bottom sheet (`components/YapBottomSheet.kt`: drag the handle down to
  dismiss); search, pinned messages and threads cover the chat and swallow its taps.
- **Medium**: the rail beside one pane, the room list or the chat stacked over it with the same back arrow; the side
  panel floats over the chat and the inbox is the popout, as on Expanded.
- **Dialogs.** `components/YapModal.kt` is a scrim card on wider windows and fills a Compact window; create room
  (whose roster then takes the free height), the quick switcher, the profile editor (no height cap), sponsor and
  the invite overlay use it. Settings fill a Compact window (and one under 600 dp high, as before). The
  recovery-key modal stays a card. Its buttons and the invite overlay's now wrap: on a phone they cut "Continue",
  and on the desktop's 480 dp invite card "Done".
- **Back** (`components/BackPressHandler.kt`) is navigationevent-compose 1.0.1
  (`org.jetbrains.androidx.navigationevent`), the line Compose Multiplatform 1.10 is built on; CMP's own
  `BackHandler` is deprecated for it. The same handler takes Android's back (and its predictive gesture, without a
  preview) and the desktop's Esc, which the dispatcher sends when no key handler consumed it, so the existing Esc
  handlers keep priority. Each `ScrimOverlay`, the lightbox, the inbox popout and the stream full view take back;
  settings pop a pushed pane first; the stacked shell walks outwards (the panel over the chat, the chat, the Compact
  inbox, Friends).
- **Resizing** keeps the open room. The panel follows the class: it docks when the window grows to Wide and closes
  when it shrinks out of it; a stacked chat opens without it; the drawer and the You sheet close when the window
  leaves Compact.
- **Insets:** `AppRoot` pads by the system bars and the display cutout (the activity is edge-to-edge). The keyboard
  still pans the window (Phase 6).
- **Checked on the Galaxy S25+** (Android 17; 411 dp wide, Compact) against `yapyap_tablet` over real Tor: the
  phone ran genesis, the tablet joined with a new account (its invite code read off the screen and typed into the
  phone's sponsor dialog with `adb shell input text`), the phone made a room and sent a message. Every destination
  above, each sheet and full-screen panel, and back out of each (also through a dialog over a sheet). In landscape
  the phone is Medium. On the tablet: landscape is Wide (1280 dp, the desktop layout with the docked panel), portrait
  Medium (800 dp); set to 1080 × 2340 at 420 dpi it showed the newcomer's recovery-key modal and invite overlay at
  phone width. Found and fixed on the way: the full-screen panel let taps through to the chat header under it.
- **Checked on the desktop** in a nested display (see Ground rules) with two loopback instances, one onboarding the
  other, a room and a message: the same window at 1280 (unchanged), 1100 (Expanded), 800 (Medium) and 480 dp
  (Compact); Esc as back from the chat, the drawer, the You sheet and a settings pane; resizing with the room and the
  members sheet open.
- **Standards** (owner-approved): back goes through `BackPressHandler` and covering layers swallow taps
  (`frontend/components.md`); layout follows `LocalWidthClass` and dialogs are `YapModal`s (`frontend/responsive.md`).
- **Tests.** `check`: core `jvmTest` 1796, composeApp `jvmTest` 464 (`WidthClassTest`, the class boundaries).
  Android host tests: core 1353, composeApp 324. The layouts and back paths have no UI tests (the GUI has none);
  they were checked as above. The phone had no YapYap before and has none now (uninstalled); the tablet was cleared
  and its display reset; the desktop profiles' data and keyring entries were deleted.

## Phase 6 — Compact shell: touch and input polish

**Goal.** Full messaging flows work by touch.

**Read first.** `docs/gui/02` §3, `docs/gui/09-component-states.md` (touch: no hover), `ChatComposer.kt`,
`MessageActions.kt`, `SecondaryClick.kt` and its actuals, `composer/`.

**Steps.**

1. Long-press opens a context sheet, in place of the hover toolbar and right-click (`SecondaryClick.android.kt`).
   Hit targets ≥ 48 dp; 64–72 dp rows on Compact (Phase 5 left the room list rows and the chat header's icons at
   their desktop size; the drawer rows are 48 dp). `02` §3's drawer edge swipe is not built: on Android it would
   compete with the back gesture from the same edge, so decide whether it is wanted.
2. Composer: `imePadding`, `WindowInsets.safeDrawing` on the shell, a send button with multiline input (no
   Shift+Enter), the emoji picker as a sheet, autocomplete popups above the keyboard. Phase 5 pads `AppRoot` by the
   system bars and the cutout only and lets the keyboard pan the window; the composer needs `adjustResize` (or
   `adjustNothing`) in the manifest with the IME inset handled in Compose.
3. The message list stays at the bottom when the keyboard opens.
4. The setup wizard and the recovery-key modal work on a phone (Phase 5 made the modal's buttons wrap; check the
   rest by touch). Push-to-talk and keyboard shortcuts are hidden on touch.

**Exit.** On the phone AVD: set up, open a room, send with mentions, emoji and replies, use the message menu,
search, and change settings, all by touch.

**Verify.** `./gradlew check`; the phone AVD; desktop unchanged.

**Docs.** `docs/gui/07` M4 → done; `docs/gui/08` where touch changes readiness.

**Outcome (2026-12-13).**

- **Touch or not** (`gui/platform/TouchInput.kt`): `touchInput()` is true on Android and iOS. Behaviour that depends
  on the input asks it; sizes ask the width class. So a tablet gets long-press and the send button in the desktop
  layout, where Compose's 48 dp minimum touch target pads the small icon buttons.
- **Message actions.** A long-press (touch only) opens a bottom sheet (`components/YapActionList.kt`) under the author
  and time: Open link and Copy link first when the press was on a link (`LocalPressedLink`), then the message's
  actions (the popup menu's, with their `Soon` chips), then "Hide link previews" when it shows any. The rest of the
  press is consumed, so lifting the finger does not open the link. `MainShell` hosts the sheet (`LocalOpenSheet`), as
  a `ScrimOverlay` covers only its parent. On the desktop the hover toolbar and right-click are unchanged;
  `SecondaryClick.kt` is common now (`buttons.isSecondaryPressed`) and its three actuals are gone. Messages are not
  selectable on touch, since selection would take the long-press: Copy text is in the sheet, and a code block's copy
  button always shows.
- **Compact sizes:** room rows 64 dp with 40 dp avatars; a 56 dp chat header with 48 dp targets (back, call, search,
  members, and More, a sheet with threads, pinned and leave); 48 dp settings nav rows.
- **Composer on touch:** a send button (brand-tinted when there is text or an attachment), 48 dp buttons, sentence
  capitalisation; the keyboard's Enter adds a newline. The emoji picker (grid now `Adaptive`) is a sheet on Compact:
  the keyboard drops while it is open and comes back with the emoji inserted. Autocomplete sits above the composer.
- **Keyboard:** `adjustResize` in the manifest and `safeDrawing` at `AppRoot`. `KeepEndOnResize` keeps the chat and a
  thread at the newest message when the keyboard opens. `LazyListState.scrollToEnd()` now reaches the end of the last
  row: scrolling to the last row showed its top, which hid the newest messages whenever the newest group was taller
  than the list (with the keyboard up, or on the desktop after a long run from one author).
- **Hidden on touch:** the Keybinds tab, "Send with Enter", the input mode and push-to-talk rows.
- **No drawer edge swipe**, by decision: Android's gesture navigation takes back from both screen edges.
- **Found and fixed on the way:** "Connecting to Tor… 67%%": Compose's `stringResource` does not unescape `%%`, so
  four strings now write `%`, and `checkComposeStringValues` refuses `%%` (the roadmap's debt item). The
  recovery-key modal's scrim let taps through to the screen under it (a `ScrimOverlay` without a dismiss now
  swallows them). A sheet spanned a tablet's whole width (now at most 640 dp, centred).
- **Checked on the Galaxy S25+** (411 dp, Compact) with `yapyap_tablet` over real Tor, all by touch: genesis and the
  recovery-key modal; the phone sponsored the tablet's new account from the drawer and made a room; a mention picked
  above the keyboard, an emoji from the sheet, a reply from the long-press sheet; a link's long-press (no browser on
  release); Hide link previews; an own message's sheet and its `Soon` toast; the header's More sheet; a thread made
  from the sheet, with a reply; search and a result's sheet (Jump to message); Chat and Voice & Video settings; back
  closes a sheet before the chat; with 14 new messages the list kept the newest above the keyboard. On the tablet at
  1280 dp (Wide): the long-press sheet (centred) and the send button.
- **Checked on the desktop** (nested display, two loopback instances, a room and messages): right-click opens the
  message menu with the hover toolbar; the emoji popup (8 columns, footer); no send button; Keybinds still listed.
- **Standards** (owner-approved): behaviour follows the input (`touchInput()`), sizes the width class
  (`frontend/responsive.md`); action menus are one `ContextMenuItem` list shown as a popup or, on touch, a
  `YapActionList` sheet through `LocalOpenSheet` (`frontend/components.md`); a percent sign is a single `%`
  (`frontend/resources.md`).
- **Tests.** `check`: core `jvmTest` 1796, composeApp `jvmTest` 464. Android host tests: core 1353, composeApp 324.
  No UI tests (the GUI has none); checked as above. The phone has no YapYap again; the tablet was cleared and its
  display reset; the desktop profiles' data and keyring entries were deleted.

## Review of Phases 1–6 (2026-12-13)

A spec conformance review (`.maister/reviews/spec-conformance-review.md`) found no critical gap; its findings are
fixed:

- **Always on, leaving during a boot.** The node service started only on Running, so an app left while the node
  booted, without the battery exemption, could reach Running in the background, where Android 12+ refuses the start:
  no service, and a frozen process. `BackgroundRunner` now also starts it the moment the app leaves the screen while
  the node is Created or Starting (judged with the node's state in one collector, so a leave never undoes a later
  settle). Checked on `yapyap_phone` (API 36, no exemption, `BootReceiver` disabled for the run: a cold start
  after a force-stop delivered `BOOT_COMPLETED`, and so did one after `kill -9`, and the receiver's start would hide
  the path): the service started 4 ms after the pause, a second before Tor started, and stayed in the foreground
  through Running; with the app kept on screen it started only at Running.
- **Periodic, stop and boot decided under the lock.** `YapSession.stopNode(stillWanted)` asks whether the stop is
  still wanted (no hold, periodic, off screen) under the lifecycle lock, and `startIfStopped()` reads the state
  there too, so a return to the app or a switch to Always on during a boot no longer ends in a stop, and a stop in
  flight is followed by the boot. `LingerWorker` holds whatever the node's state, since a boot asked for just before
  the app left may still be waiting for a stop. Checked on `yapyap_phone`: the node stopped when the first sync window
  ended, booted again on reopening, and stopped between 45 and 70 s after the second of two leaves a minute apart.
- **Desktop shutdown.** `awaitStop()` writes the preferences, then stops under the lock, so a window closed during a
  boot stops the node once it is up (within `SHUTDOWN_TIMEOUT`); the uncalled `YapSession.stop()` is gone.
- **Add members** is a `YapModal` (its list takes the free height on Compact); the responsive standard names the
  dialogs that stay cards.
- **Keyring.** A device test now checks that an entry copied onto another name does not open (the AAD binding).
- **Docs.** guide §5 and `gui-api.md` name `YapYapApplication` as Android's entry point; guide §8 no longer counts
  WebRTC data channels as working on Android (built, first checked in Phase 7); `docs/gui/07`, `08` and `10` and the
  INDEX summaries caught up.
- **Tests.** `check`: core `jvmTest` 1796, composeApp `jvmTest` 464. Android host tests: core 1353, composeApp 324.
  Device tests (`yapyap_phone`): core 17. The emulator's YapYap was uninstalled afterwards.

## Phase 7 — Android files, sharing and QR scanning

**Goal.** Attach, open, save and share files on Android; optionally scan invite QR codes.

**Read first.** `docs/gui/11-files-and-embeds.md`, `gui/platform/LocalFiles.kt` and its JVM actual,
`gui/files/`, `orchestrator/file/FileSource.kt`; guide §8 (file actions on mobile).

**Steps.**

1. `LocalFiles.android.kt`: `pickFiles` through `OpenMultipleDocuments` with a persistable URI permission,
   returning `FileSource.ContentUri`; `openFile` through a `FileProvider` URI (declared in `androidApp`'s manifest)
   and `ACTION_VIEW`; `saveFileCopy` through `CreateDocument`; `fileDropTarget` stays a no-op. An activity-result
   bridge (launchers registered in `MainActivity`, a `CompletableDeferred`) that survives activity recreation.
2. Check Coil, `AnimatedImage`, `VideoView`, `readImageSize` and `readVideoShape` on Android. Give touch a path to
   what hover shows (Phase 6 left these): the attachment's info panel and file actions (`MediaHoverPanel` in
   `files/AttachmentView.kt`, shown only `if (hovered && !playing)`) and a playing video's controls
   (`media/VideoPlayer.kt` shows them when hovered or paused).
3. Receive `ACTION_SEND` / `ACTION_SEND_MULTIPLE`: pick a room, put the files in the attach tray.
4. Optional: scan invite QR codes with CameraX and ZXing core (no Google dependencies, so F-Droid-friendly).

**Exit.** A gallery photo goes Android → desktop; a file goes desktop → Android and opens and saves there; a file
above the small-file limit transfers over the WebRTC pull path.

**Verify.** `./gradlew check`; Android unit tests; the two-node runs above.

**Docs.** guide §8 (file actions on mobile done); `docs/gui/11-files-and-embeds.md` (Android notes).

**Outcome (2026-12-14).**

- **File actions** (`gui/platform/LocalFiles.android.kt`; `docs/gui/11` §3.6). `pickFiles` opens the system picker
  (`OpenMultipleDocuments`, any type) and makes each read grant persistent, so a picked file can go as a reference
  (`FileSource.ContentUri`); one whose grant cannot be kept is copy-only (`LocalFile.copyOnly`: the tray hides its
  switch). `openFile` and `saveFileCopy` now take the file's name and MIME type, since a stored copy is named by its
  `fileId`: Open is `ACTION_VIEW` on the original's URI or on `StoredFileProvider` (a `FileProvider` over
  `files/store/` that reports the name and type), Save a copy is `ACTION_CREATE_DOCUMENT` with the file's type and a
  copy on IO (a failed copy deletes the document). `fileDropTarget` stays a no-op.
- **The bridge** (`gui/platform/DocumentRequests.kt`). `MainActivity` registers the launchers on every instance; a
  request waits in the process on a cancellable continuation, not the `CompletableDeferred` step 1 named. Found in
  the checks: with a deferred, an activity recreated while the picker was open (a dark-mode switch) delivered the
  pick to a deferred whose waiter Compose had already cancelled (the waiter's own cleanup runs only at its next
  dispatch), and the pick was lost without a word. A continuation stops being active at once, so such a result is
  known to be unclaimed: a pick is offered as a share ("Share to which room?"), a created document is deleted. The
  same holds after process death, where the result registry still delivers the result.
- **Media on Android.** `readImageSize` and `readVideoShape` read headers through a file descriptor
  (`media/ReadHeader.android.kt` through `platform/FileSources.android.kt`), so Android sends `mediaSize` like the desktop. Coil showed images from a content URI and
  from the store, `coil-gif` played a GIF, and Media3 played a stored video and a gallery video by its content URI,
  posters included.
- **Touch** (what hover shows on the desktop). A long-press on an attachment leads the message's sheet with the
  file's name and size, Open and Save a copy (`attachmentMenuItems`; `LocalPressedTarget` replaces
  `LocalPressedLink` and records a pressed link or attachment). A playing video shows its controls on a tap, for 3 s
  after the last touch on them; a second tap hides them. The lightbox cuts a long name short so its buttons stay on
  screen.
- **Sharing in** (`gui/session/ShareReceiver.kt`, `IncomingShare.kt`). `ACTION_SEND` and `ACTION_SEND_MULTIPLE` of any
  type; `YapSession.incomingShare` holds it until the shell asks "Share to which room?" (the quick switcher with its
  own title), then the room opens with the files in its tray (copy-only: the share's grant ends with the receiving
  activity) and any text in the composer. `MainActivity` is `singleTask`; a share replayed from recents is ignored.
- **QR scanning (step 4) is deferred to `android-finish.md` Phases E–F** (done 2026-12-18): the invite is shown
  as a QR code, and Android scans one on CameraX with ZXing core.
- **Checked** on `yapyap_phone` (API 36) over real Tor with a desktop node (a temporary test harness on the GUI API,
  deleted after): the phone joined by invite; a gallery photo went to the desktop as a reference with its size
  (1600×1200) and the same bytes; a PDF, a video and a 25 MB file came from the desktop, the 25 MB one over a WebRTC
  file data channel (the first direct link checked on Android); the PDF opened in the PDF viewer under its own name
  and back returned to the chat; Save a copy put the PDF and the 25 MB file in Downloads, bytes identical; a 15 MB
  file picked on the phone went to the desktop over WebRTC, served from its content URI. By touch: the tray with its
  switch, the long-press sheet (Open handed the photo to Photos), tap-to-show video controls that hide after 3 s, the
  lightbox, a photo shared from Photos, a text share and two files shared from the Files app, a cancelled pick, and a
  pick and a save across a recreated activity.
- **Found, not fixed: a half-open WebRTC link** after a peer restarts within the disconnect grace
  (`docs/webrtc-health.md` §1, "The restart gap"). The phone's reinstall left the desktop writing into a link the
  phone did not have, for seven minutes, until the phone's process stopped; the fix changes the signal, and the owner
  put it on the backlog (the roadmap's technical debt). Fixed in [`android-finish.md`](android-finish.md) Phase B
  (2026-12-14): every signal names its session.
- **Tests.** `ChatControllerFilesTest`: a copy-only file keeps its copy above the limit. `check`: core
  `jvmTest` 1796, composeApp `jvmTest` 465. Android host tests: core 1353, composeApp 324. The emulator's YapYap was
  uninstalled and the pushed files removed; the desktop node's data and keyring entries were deleted.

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
4. Ringing: a full-screen-intent call notification with accept and decline, on a calls channel (Phase 3 made only
   `messages` and `node`). Telecom `ConnectionService` is deferred here; android-finish Phase G added the
   self-managed Telecom account (2026-12-18).
5. Capabilities: `video` and `screenShare` off on Android; the compact call bar and strip layouts.

**Exit.** Android and the desktop hear each other; mute, deafen and route switching work; the call survives screen
off; an incoming call rings while the app is in the background (always-on mode).

**Verify.** `./gradlew check`; Android unit tests; two-node calls on a real phone (an emulator's audio is not
enough for echo cancellation).

**Docs.** guide §8 (mobile media: voice on Android); `docs/av/design.md` §13; `docs/gui/08` (voice on Android).

**Outcome (2026-12-14).**

- **Media** (`media/AndroidMediaNative.kt`; `docs/av/design.md` §8.3). Since android-finish M3 (2026-12-18),
  `AndroidMediaNative` also owns the call audio mode, audio focus, routing and proximity lock, entered from the first
  microphone or playout start until the last stops; `AndroidCallSink` no longer touches `AudioManager`. Originally:
  a `JavaAudioDeviceModule` with the phone's
  echo canceller and noise suppressor where it has them (its recording and playout errors are logged); the
  `PeerConnectionFactory` is built around it, and Ktor's engine on that factory. `openMic` needs `RECORD_AUDIO`
  (without it, it throws and the call goes on listening only), creates the track under the MIC role id and sets
  libwebrtc's processing from `AudioOptions`; `setVolume` is the remote track's gain. The outputs are the
  communication devices (before Android 12 the output devices), each a speaker `MediaDevice` with an `AudioRoute`
  (earpiece, loudspeaker, headset, Bluetooth; a headset's id survives a reconnect), listed live through an
  `AudioDeviceCallback`; no input is listed, as the microphone follows the route. The chosen output is routed only
  while playout runs (the module's playout start and stop) and handed back to the system after it; before Android 12
  through the speakerphone and SCO. No camera, screens or desktop sound: opening a camera finds it gone.
- **No voice detector: decided differently from step 1.** An empty `voiceActivity` flow would have kept the
  microphone shut for good, since `DefaultMedia.speech` waits for the detector's first speech under the default gate.
  `MediaNative.voiceActivity` is nullable instead, and null makes the voice check pass. Android sends while unmuted;
  its voice settings offer no detection (the `voiceDetection` capability).
- **Sender actuals (step 2): a bug, fixed.** Android's `PeerConnection.getTransceivers()` disposes every wrapper it
  returned before, the transceiver and sender `addTransceiver` returned included. After the first received track
  (`receiverMid`) the held microphone sender would throw "RtpSender has been disposed" at its next `replaceTrack` (a
  deafen, a reopened microphone, a second call on the link). `transport/webrtc/backend/Transceivers.kt` reads them
  through the private `nativeGetTransceivers` (reflection) and disposes its own copies; `receiverMid` and the codec
  order use it (`docs/av/design.md` §13.7). `tuneSender` and `addTrackOnOwnTransceiver` were right as they were. In
  the calls below a deafen and a rejoin reopened the microphone on the held sender.
- **Permissions and audio (step 3).** Joining a call or starting the mic test asks for `RECORD_AUDIO` and, from
  Android 12, `BLUETOOTH_CONNECT` (`askCallPermissions`, through `PermissionRequests`, a bridge like
  `DocumentRequests`); without the microphone the call joins listening only, and a toast says so. `CallNotifier` (one
  per running node, in `YapSession`) hands the current call to `AndroidCallSink` and the call is now registered with
  Telecom (android-finish Phase G); the audio mode, focus, routing and proximity lock moved to `AndroidMediaNative`
  in M3 (2026-12-18). Originally `AndroidCallSink` set `MODE_IN_COMMUNICATION`, audio focus and the proximity lock. `NodeService` follows the call itself: `specialUse|microphone` while it runs (when the
  microphone is granted), with "In a call" and the room in its notification. In the periodic mode the service runs
  only through a call, and `BackgroundRunner` keeps the node until the call ends; off screen, the node then lingers
  as after the app leaves the screen. The manifest adds `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`,
  `BLUETOOTH_CONNECT`, `WAKE_LOCK`, `FOREGROUND_SERVICE_MICROPHONE`, `USE_FULL_SCREEN_INTENT`, the `microphone`
  service type and `CallDeclineReceiver`.
- **Ringing (step 4).** While the window is not focused (the in-app dialog rings otherwise), a call-style
  notification on the `calls` channel (high importance, the ringtone, insistent) with a full-screen intent. Answer
  opens the app and joins (`CallIntents.answer`, `YapSession.answerCall`; the shell joins and opens the room), Decline
  declines in a broadcast without opening the app, a tap opens the room. Originally no activity showed over the
  lock screen and Telecom's `ConnectionService` was deferred; android-finish Phase G added the self-managed Telecom
  account (`AndroidTelecom`, `YapTelecomService`) with system call surfaces, headset/car controls and cellular hold.
- **Capabilities and layout (step 5).** `platformCapabilities()` (expect/actual) turns `video`, `screenShare` and
  `voiceDetection` off on Android and iOS: no camera or share button and no video settings, and the call strip never
  watches a camera (`CallStrip`'s `cameras`). The call controls take 48 dp on Compact, with an output control beside
  them when the outputs have routes (`AudioOutputControl`: a sheet with Automatic and each output, saved like the
  settings' choice); settings name such outputs by route (Phone, Speaker, a headset by its name). A long-press on a
  participant opens its mute and volume as a sheet, the right-click popup's items.
- **Checked on `yapyap_phone`** (API 36, host audio) over real Tor with a desktop node (a temporary harness on the
  GUI API, deleted after). The phone joined by invite. With the app in the background (always on) the desktop's call
  rang the call notification; Decline took it away and declined (no dialog on opening the app). Answer opened the
  app, asked for the microphone and nearby devices, and joined: the desktop saw the phone connected with its
  microphone stream, and the phone was in `MODE_IN_COMMUNICATION` with voice focus, playout and recording running and
  the service `specialUse|microphone`. Mute and deafen reached the desktop, and the desktop's mute showed on the
  phone. The output sheet listed Automatic and Speaker (the emulator has no earpiece) and the routing followed each
  pick. A minute with the screen off: the call stayed connected and the recording was not silenced. Leaving gave the
  audio mode, the focus and the microphone type back; rejoining on the same link brought the stream back. In the
  periodic mode the service ran through the call, the node outlived the linger off screen, and it stopped a minute
  after the call ended off screen. With the app on screen the in-app dialog rang and no notification was posted.
  With the microphone refused the call joined listening only, with the toast and without the microphone type.
- **Left for the owner: a call on a real phone.** The emulator cannot judge the echo canceller, the earpiece with
  the proximity lock, Bluetooth or wired headsets, or how a call sounds.
- **Found, not fixed.** The half-open link after a restart (Phase 7) in a second shape: after the phone's
  reinstall both sides stayed without a direct link for the nine minutes watched (`docs/webrtc-health.md` §1; fixed
  in android-finish Phase B). A
  `\'` in a Compose string value shows its backslash (the new toast did; 31 existing values do, such as
  "Couldn\'t …"), like `%%` in Phase 6; the new string writes a plain apostrophe. Our own speaking ring is lit
  whenever the microphone is on, as no detector reports speech; to judge on a phone. The owner put the apostrophes
  and the speaking ring on the backlog (the roadmap's technical debt, 2026-12-14).
- **Tests.** `DefaultMediaTest`: the voice check without a detector. `CallNotifierTest` (4): rings only while the
  window is not focused, the current call, both cleared when the node stops. `CallControllerTest` (3): the output
  choice saved and applied, joining with and without the microphone. `AndroidTransceiversTest` (device): the sender
  stays usable after `receiverMid`. `check`: core `jvmTest` 1797, composeApp `jvmTest` 472. Android host tests:
  core 1354, composeApp 324. Device tests 18 of 18 on `yapyap_phone`. The emulator's YapYap was uninstalled
  and the desktop node wiped (`resetApp`).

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

**Outcome (2026-12-14).**

- **R8 (step 1).** The release build shrinks, optimizes and obfuscates (`proguard-android-optimize.txt`), and shrinks
  resources. The libraries ship their own keep rules for everything the step named: org.webrtc (Stream's
  `-keep class org.webrtc.** { *; }` also keeps the private `nativeGetTransceivers` that `Transceivers.kt` reaches
  by reflection), SQLCipher, kmp-tor, WorkManager, ktor, kotlinx-serialization, coroutines, Coil and Media3.
  SQLDelight generates plain code and needs none. `androidApp/proguard-rules.pro` adds two rules. First, BouncyCastle's provider package:
  cryptography-kotlin asks BouncyCastle's JCA provider for its algorithms by name, and the provider loads their
  classes by name. Without the rule a release build has no Ed25519 ("no such algorithm: Ed25519 for provider BC"),
  and setup fails. The whole package (about 2.8 MB per APK), so that an algorithm used later is there too. Second,
  a `-dontwarn` for `java.lang.management`, which kmp-process reads on a desktop JVM only. The signed APKs: 26.7 MB
  each per ABI, 37.3 MB universal; a release build takes one to one and a half minutes.
- **Signing and versions (step 2).** Four Gradle properties, `yapyapStoreFile`, `yapyapStorePassword`,
  `yapyapKeyAlias` and `yapyapKeyPassword`, from `~/.gradle/gradle.properties` or the environment
  (`ORG_GRADLE_PROJECT_<name>`, as CI passes them). Without them the release APKs come out unsigned, as F-Droid builds
  them. `versionCode` is `appVersion` as a number (`major*10000 + minor*100 + patch`, each 0–99, so 0.2.2 is 202)
  times ten; `versionName` is `appVersion`.
- **APKs (step 3).** ABI splits with a universal APK. The per-ABI APKs add their digit to the `versionCode`:
  arm64-v8a 1, x86_64 2, the universal 0 (0.2.2 gives 2021, 2022 and 2020). So where an installer picks among a
  release's APKs it takes the device's own. `ndk.abiFilters` stays beside the splits: without it the
  universal APK carried armeabi-v7a and x86 too, which the libraries ship. A debug build makes only the universal APK
  (`androidApp-universal-debug.apk`; Ground rules). No dependency-info block in the signing block (`dependenciesInfo`
  off): it is encrypted to Google's key and F-Droid refuses it.
- **Release workflow (step 4).** `.github/workflows/android-release.yml`, on a `v*` tag or by hand. It refuses a tag
  that is not `v` + `appVersion`, writes the keystore from secrets, builds `:androidApp:assembleRelease`, deletes the
  keystore, checks each APK's signature (`apksigner verify`), and names them `YapYap-<version>-<abi>.apk` with a
  `SHA256SUMS-android.txt`. On a tag it attaches them to the release, which `desktop-release.yml` may have made first
  (the same action, which makes it otherwise); if both jobs finish together one may fail on the release already
  existing, and rerunning it attaches. Secrets: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`,
  `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` (README, Releasing). Not run on GitHub: the repository has no key yet.
  Its steps were run locally on APKs signed with a throwaway key, and the YAML parses.
- **Two-node checks, release APK** on `yapyap_phone` against a desktop node (a temporary harness on the GUI API,
  deleted after), over real Tor. First with R8 not obfuscating (readable traces while finding the BouncyCastle rule),
  then again with the final build. The phone joined by invite; messages went both ways; a 20 KB file (over Tor) and a
  25 MB one (WebRTC pull) arrived with identical checksums. After a force-stop the app came back with its identity,
  room and history. A call rang the call notification with the app in the background and joined on Answer, with
  the microphone stream on the desktop; mute and deafen reached it, and leaving and rejoining brought the stream
  back. The final obfuscated build installed over the earlier one's data, then after `pm clear` set up a new
  account (key generation, recovery key) and joined.
- **Soak (step 5), on the emulator** with the obfuscated release APK, always-on mode, a desktop node.
  - *Wi-Fi → cellular:* Tor was back online in 5 s, but a message from the desktop waited 22 minutes, until the
    desktop restarted. The desktop's ICE-restart offer went into a Tor link that had died with the old network. As
    the impolite side it ignored the phone's offer and wrote into its half-open link. *Cellular → Wi-Fi:* the
    glare resolved (the phone rolled back); 3 s to the phone, 2 s back.
  - *Airplane mode* (40 s off): the text sent meanwhile arrived 17 s after the network came back. But the
    desktop's fresh offer, sent while the phone was offline, was lost, and no direct link formed again: a 60 MB file
    waited 25 minutes, until a desktop restart. (A first run was spoiled by the previous step's stuck offer.)
  - *Doze:* screen off, unplugged, forced into deep idle (`dumpsys deviceidle force-idle`). A message notified 2 s
    after sending, and another 3 s after ten minutes of it. The app holds the battery-optimization exemption.
  - *The OS killing the process* (`kill -9` while in the background): the service was back in 2 s and Tor online in
    18 s. A message from the desktop then waited 11 minutes, until the desktop restarted: the restart gap's first
    shape (the phone took the desktop's ICE-restart offer as a new session).
  - *Low storage:* `/data` filled to Android's FULL level (no space for apps). The process stayed up, the database
    refused writes (`SQLiteFullException`), so the phone did not ACK and the desktop retried each minute; the logger
    and Tor's state file failed quietly. The app shows no sign of it; Android posts its own storage warning. Once the
    space was freed, the held text arrived 83 s later and a 60 MB file announced while full was fetched (once a
    direct link formed), checksum identical.
  - **So the exit is not fully met:** a network switch, airplane mode and a killed process leave the WebRTC link
    unrecovered, which holds messages (when the sender believes the link is up) or large files until a node
    restarts. One cause is new: an offer that is lost is never answered, and nothing gives up on it
    (`docs/webrtc-health.md` §1, with a proposed fix: fail a session whose offer has had no answer within a
    timeout). The other is the backlogged restart gap. The owner put both on the backlog (the roadmap's technical
    debt, 2026-12-14); the core is unchanged here.
  - **Followed up** in [`android-finish.md`](android-finish.md) Phase A (2026-12-14): an offer with no answer
    within 40 s now fails its session, and these cases recover without a restart. Phase B (2026-12-14): every
    signal names its session, so the killed process's case recovers too (the message in 8 s, the link in 72 s).
  - **Left for the owner:** hours of Doze, real cellular networks and the battery, on a real phone.
- **F-Droid readiness (step 6).** No proprietary dependencies: nothing from Google but Accompanist and Guava (both
  Apache 2.0), no Play Services or Firebase on the release runtime classpath. The default STUN servers are Google's
  (`stun.l.google.com`, `WebRtcBackendConfig`). They see an address, not content, but F-Droid may tag that as a
  non-free network service (`NonFreeNet`) unless the defaults change or the listing explains them. Native code
  comes prebuilt in Maven Central artifacts: Tor (kmp-tor), libwebrtc (Stream's `stream-webrtc-android`) and
  SQLCipher. Whether F-Droid accepts them prebuilt or asks to build them from source is its reviewers' call. Two
  unsigned release builds of the same commit (the second with `--rerun-tasks` and no build cache) gave bit-identical
  APKs, on one machine and path; another machine's build is unchecked. The APK records the commit
  (`META-INF/version-control-info.textproto`), so a reproducible-build check needs the same commit.
  Without a key the build makes the unsigned APKs F-Droid signs itself. An F-Droid recipe takes one ABI's APK per
  build, with the `versionCode` scheme above.
- **Tests.** No new tests: the build and its rules are checked by the release builds and the runs above.
  `check`: core `jvmTest` 1797, composeApp `jvmTest` 472. Android host tests: core 1354, composeApp 324. One core run
  failed on a race in a test double: `TrackingPacketOutbox.setDueForTarget` (`RouterTestFixtures.kt`) records its
  call outside its lock, from `Dispatchers.Default`, and the exception leaked into the next test, `SyncHandlerTest`.
  The rerun passed; not fixed here. The emulator's YapYap was uninstalled, the desktop node and its keyring entries deleted, and the throwaway key stayed outside the
  repository.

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
