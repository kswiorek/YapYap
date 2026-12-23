# Mobile — consolidated plan, state and remaining work

Status updated 2026-12-18. This is the **single mobile document**: it replaces the former `plan.md`,
`android-finish.md`, `follow-ups.md` and `pragmatic-review.md` (merged here and removed 2026-12-18).

- **Done:** implementation Phases 1–9 and finish Phases A–H; all review cleanups (M1–M3, L1–L8 and the
  follow-up pragmatic reviews), spaces-on-a-phone gaps. Phase H was completed by the owner 2026-12-18: GitHub
  secrets set, CI built the signed release APKs and the app installs fine; master's tag-driven versioning is merged.
- **Next:** push notifications + proper process management so the app does not have to run in the background all the
  time; design settled 2026-12-18 (FCM sent by the sending device, one Firebase project per network), implementation
  next (see [What is left](#what-is-left), item 1).
- **Then (owner-led):** real-phone session (I), battery measurement (J), tagged release/F-Droid (K). iOS Phases
  10–13 are outlined for later on a Mac.

Session-start prompt (paste with N filled in):

> Work on item N of `docs/mobile/plan.md`. Read its What is left, Current state, Decisions and Ground rules first,
> follow `CLAUDE.md`, and update this file when done.

## What is left

Order of work. Item 1 is next (design settled, implementation steps listed); item 2 (Phase H) is done; items 3–5 are the
remaining owner-led
release sequence. Items already verified in the 2026-12-18 emulator pass are noted under
[Verification log](#verification-log-2026-12-18).

- [ ] **1. Push notifications and proper process management** — design settled 2026-12-18: FCM high-priority
  wake pushed by the sending device, a Firebase project per network, `PUSH` background mode; next is the spike.
- [x] **2. Phase H** — done 2026-12-18: owner set the four GitHub secrets; CI built signed release APKs and the
  app installs fine. Release version is tag-driven after the master merge (`v<major>.<minor>.<patch>[-suffix]`).
- [ ] **3. Phase I** — real-phone calls/QR/active + passive soak; judge audio/proximity/Telecom hardware/camera.
- [ ] **4. Phase J** — real-phone overnight battery measurement and `WOKE`/Tor refresh question.
- [ ] **5. Phase K** — tag/release + install over H; decide STUN defaults and F-Droid submission.
- [ ] **6. iOS Phases 10–13** — outline only, later on a Mac.
- [ ] **7. Future** — mobile video/screen share, optional emulator CI for device tests, push follow-on details.

### 1. Push notifications and proper process management — NEXT (design settled 2026-12-18, implementation next)

**Goal.** Stop relying on an always-running Android foreground service keeping Tor (and WebRTC) alive. The sending
device wakes the phone through Google's push service (FCM) when it has something for it; the phone boots the node,
syncs, shows what arrived and stops again. A slow periodic sync stays as the fallback, always-on becomes an opt-in.
No server of our own and no third-party relay: Google and Apple are the only outside services, accepted because an
Android or iOS phone already talks to them.

**Reference:** `docs/push notification diagram.mmd` (early idea; corrected by the research below).

#### Research findings (2026-12-18)

- **Sending always needs the app developer's credential.** FCM's keyless legacy API was shut down in July 2024;
  every send now uses the HTTP v1 API with an OAuth2 access token minted from a service-account key. APNs needs a
  `.p8` key of the team that owns the app's bundle ID (JWT, refreshed every 20–60 min). There is no keyless push to a
  native app on either platform (Web Push/VAPID is browsers only). Messengers (Signal, Discord, WhatsApp) and Home
  Assistant all keep the key on a server they run: HA's home server POSTs `{push_token, message}` to a `push_url`
  operated by the HA project (`mobile-apps-fcm-push`, holds the Firebase credentials, 150 pushes/device/day).
  We rejected that model: a relay anyone can run leaks the key as surely as the APK does, and a server we or another
  company run would become an essential dependency.
- **Cost:** FCM is free on every Firebase plan (Spark, no billing account needed). APNs is free with the Apple
  developer membership.
- **What a leaked FCM key allows:** sending pushes only to installs registered in that Firebase project, and only to
  devices whose tokens are known. It cannot read content, forge a YapYap message, or reach other projects. Worst cases:
  spam wake-ups (battery) and Google suspending the project. Limit it: a dedicated service account with only the
  FCM-send role (`roles/firebasecloudmessaging.admin`), project on Spark (no billing, so no bill), rotate on leak.
- **Android wake rules:** `onMessageReceived` gets a few seconds. A **high-priority** data message briefly exempts
  the app from the Android 12+ ban on starting a foreground service from the background, and expedited WorkManager
  jobs scheduled right after it are exempt too. FCM **deprioritizes** high-priority messages that do not lead to a
  user-visible notification (`RemoteMessage.getPriority()` vs `getOriginalPriority()` shows it).
- **iOS wake rules (for later):** a Notification Service Extension runs ~30 s with a 24 MB memory limit and always
  ends in a visible notification (silencing needs Apple's `usernotifications.filtering` entitlement); booting Tor in it
  is not realistic, so iOS needs the content inside the push. A VoIP (PushKit) push must report a CallKit call in the
  same handler or iOS kills the app. Background (`content-available`) pushes are throttled and unreliable.
- **Without Google (considered, not chosen):** UnifiedPush needs a distributor app (ntfy, Sunup on Mozilla's servers,
  NextPush) and somebody's push server; sending is a keyless encrypted POST (RFC 8291). A distributor, like our
  always-on service, is an ordinary app under Doze/vendor battery managers; only Play Services is exempt. The owner's
  experience on Xiaomi is that vendor managers kill background apps whatever the settings, so FCM it is. iOS has no
  alternative to APNs (local push via `NEAppPushProvider` only on listed Wi-Fi networks, with an entitlement).

#### Owner decisions (2026-12-18)

1. **FCM, sent by the sending device itself.** No relay, no server of ours.
2. **One Firebase project per network, owned by the network owner.** When creating the network the owner enters the
   Firebase client config (project id, app id, API key, sender id) and the scoped service-account key; the owner can
   change them, and a new owner (handover, `docs/global events.md` owner slot) sets their own. Every member device
   reads them, so members can extract the key: accepted (no different from shipping it, but no YapYap-wide secret,
   per-network blast radius, rotation without an app update). A network without a config has no push; its phones use
   periodic sync.
3. **Google Play Services becomes a dependency of the push build.** The release APK carries `firebase-messaging`;
   the F-Droid question (Phase K) is answered by a flavor without it (see Build below).
4. **iOS deferred to Phases 10–13.** APNs device tokens belong to the app's bundle ID, so only the app owner's team
   key can send to them (one or two keys per team, not one per network). Options recorded for then: the app owner's
   key entered only in their own network (other networks' iPhones get no push), the key shipped in the iOS app, or
   per-network iOS builds (unrealistic).

#### Design

- **Push only what the user sees:** a message that would raise a notification and a ringing call. Never receipts,
  pings, sync traffic, reactions or edits (FCM deprioritization; iOS later forces a visible notification anyway).
- **Who pushes and when (router):** the sending device, when an outbox entry for a message push or call ring targets
  a device that has a push target and **no open link**. One push per target device per coalescing window (measured,
  config field), so a burst wakes the phone once; nothing when a link is open. A push is a latency optimization like
  the outbox push (guide §6): a lost or refused push is never a loss; the pull path and the periodic fallback still
  deliver. Relays do not push for others in the first version.
- **Push target (device-scoped, on the chain):** the phone publishes its FCM registration token (later: kind APNs)
  and republishes on `onNewToken`, on reinstall and when the network's Firebase project changes; stale targets are
  dropped on FCM's `UNREGISTERED`/`NOT_FOUND` answers (locally, and the phone republishes when it next runs). The
  router reads targets through `DeviceDirectory`, like a device's declared Tor endpoint. Target kind is a closed
  vocabulary so APNs (and UnifiedPush, if ever) are new kinds, not a new mechanism.
- **Network push config:** the owner's Firebase client config + service-account key, read from the current owner.
  Candidate existing mechanism: the owner account's `UpdateAccountMetadata` entries (whole replace, follows the fold,
  handover moves ownership to the successor's metadata). Check the metadata text budget (a service-account JSON is
  ~2.3 KB) and whether it fits before adding any new event kind (`design-additions-necessity`).
- **Payload, stage 1: wake only.** A high-priority data message with no readable content (at most an opaque
  version byte). The phone does not need to know who pushed: on wake it boots the node, whose links/pings/sync pull
  everything pending.
- **Payload, stage 2: sealed envelope (needed for iOS, faster on Android).** When the envelope fits under FCM's 4 KB,
  the push carries it encrypted to a per-device push key (WebPush-style ECDH + AES-GCM, RFC 8291 shape) published with
  the push target. The phone feeds it into the normal inbound path and notifies without Tor; the later Tor copy is a
  ratchet duplicate and is ACKed as such (existing rule). Larger envelopes and call rings stay wake-only. Decide when
  stage 1 has real-phone timings.
- **Android receive and process lifecycle:**
    - A `FirebaseMessagingService` in the push flavor gets the wake and, inside the high-priority exemption, takes a
      node hold through `BackgroundRunner`: foreground service for a sync window (pick between the existing `specialUse`
      `NodeService` and a `shortService` (3 min) after checking that `shortService` may start under the FCM exemption).
      Reuse the periodic `SyncWorker` window logic; stop deterministically when the window ends, extended while traffic
      keeps arriving or a call rings.
    - Nothing else keeps the process resident: no `START_STICKY` service and no boot start in push mode. Activity
      resume still boots the node; the linger after leaving the screen stays.
    - Multiple pushes during a window extend it; a push while the app is on screen is ignored. Notifications keep the
      `MessageNotifier` per-room replace, so a wake never duplicates one; the app posts no "new message" placeholder in
      stage 1 (if the window ends with nothing new, nothing is shown — accepted, the next sync catches up).
    - Calls: a ringing call wakes the phone like a message; `CallNotifier`/Telecom ring once call presence arrives.
      Measure wake-to-ring on a real phone; if too slow, stage 2 carries a sealed call hint.
- **Background modes:** `PUSH` (push + periodic fallback, default when the network has a push config and the build has
  FCM), `PERIODIC` (default otherwise), `ALWAYS_ON` (opt-in). Decide the migration of stored `BackgroundMode` values
  (proposal: keep a stored choice, new default only where none was chosen) and the settings wording/battery trade-off.
- **Sending code (core, all platforms):** the FCM HTTP v1 client is plain HTTPS + an RS256 JWT exchanged for an
  OAuth2 token (cached ~1 h) — no Google library, so the desktop and headless nodes push too. Ktor client is already
  in the catalog; sends go direct (IP leak to Google accepted), not over Tor. Layer placement: a sender port the
  router declares, implemented with the HTTP client; credentials reach it from the orchestrator through a port, like
  `FrontierSnapshotProvider`.
- **Build:** product flavors on `:androidApp` (flavors live in the app module; KMP library modules have none):
  `play` with `firebase-messaging` + the service, `foss` without (periodic/always-on only). Firebase is initialized at
  runtime from the network's config (`FirebaseApp.initializeApp(context, options, name)`, no `google-services.json`);
  verify early that `FirebaseMessaging` works on a non-default `FirebaseApp` ("receive from multiple senders"). R8
  keep rules per `global/release-build.md`, checked on a release build. Release workflow builds both flavors.

#### Implementation steps (each its own commit, tests per the testing standards)

1. **Spike (Android, throwaway):** runtime-initialized Firebase on the owner's test project; get a token; send a
   high-priority data message from a JVM script via HTTP v1; start a foreground service from `onMessageReceived` on
   the emulator (Google APIs/Play image) and on a real phone; record timings. Settles `shortService` vs `specialUse`.
2. **Core:** push target + network push config in the identity model (mechanism from the check above); FCM HTTP v1
   sender (JWT/token cache, error mapping: `UNREGISTERED`, quota, auth); router push trigger (no open link, user-visible
   kinds only, coalescing); in-memory fake push channel for tests (router: pushes only without a link, coalesces,
   never on receipts; sender: request shape, token caching, error mapping).
3. **Android:** `play`/`foss` flavors, `FirebaseMessagingService`, token publish/refresh, `PUSH` background mode,
   `BackgroundRunner` wake hold and window, no resident service in push mode.
4. **GUI:** owner's network push settings (enter/replace config + key), background mode choice, wording.
5. **Real phone (with Phase I/J):** wake-to-notification and wake-to-ring times, FCM deprioritization check, Xiaomi-
   style vendor kill behaviour, overnight battery in push mode vs always-on. Then decide stage 2.
6. **Docs:** guide §6/§8, `docs/transport.md` or a new push doc, `design-constraints.md` (Google/Apple as accepted
   outside services), tech-stack (`firebase-messaging`), architecture, this file.

**Exit:** a phone in `PUSH` mode with no resident service gets a message notification and a ringing call from a
desktop sender within measured times; a network without push config and the `foss` build fall back to periodic.

Relevant current code/state: `YapYapApplication`, `NodeService`, `BackgroundRunner`, `SyncWorker`, `LingerWorker`,
`BootReceiver`, `CallDeclineReceiver`, `CallNotifier`, `MessageNotifier`, `YapSession.start/stop/startIfStopped`,
`NotificationPrefs.background`/`BackgroundMode`, `DeviceDirectory`, `UpdateAccountMetadata`,
`.maister/docs/standards/backend/`,
`architecture/config-and-limits.md`.

**Sources:** [FCM v1 migration](https://firebase.google.com/docs/cloud-messaging/migrate-v1),
[FCM Android priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority),
[Android FGS background start](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start),
[APNs token auth](https://developer.apple.com/documentation/usernotifications/establishing-a-token-based-connection-to-apns),
[Firebase pricing](https://firebase.google.com/pricing),
[HA push API](https://contributors.home-assistant.io/companion/mobile-app-api/notifications/),
[UnifiedPush server spec](https://unifiedpush.org/developers/spec/server/).

### 2. Phase H — release key and CI release build (done 2026-12-18; owner-led)

**Goal.** The release key exists (owner holds it) and GitHub secrets carry it; a manual run of
`android-release.yml` produces signed APKs.

**Depends on:** owner decision on merging/pushing `mobile` to `master`/default branch (a by-hand run needs the
workflow on the default branch).

Steps:
1. Owner pushes `mobile` and merges into `master` as decided; Claude does not push unless asked.
2. Owner creates the keystore in their terminal with `keytool -genkeypair` (RSA 4096, long validity, alias), keeps
   it and passwords in their password manager (lost key requires uninstall to update).
3. Owner sets the four secrets with `gh secret set` (or jars): `ANDROID_KEYSTORE_BASE64` (`base64 -w0` of the
   keystore), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
4. Optionally the same four as `yapyap*` Gradle properties in `~/.gradle/gradle.properties`.
5. Run `gh workflow run android-release.yml`; Claude checks the run, artifacts, `apksigner verify`, checksums and
   downloaded APK.

**Exit:** green run with three signed APKs (`arm64-v8a`, `x86_64`, universal) and `SHA256SUMS-android.txt`.
**Verify:** run log/artifact; `apksigner verify --print-certs` shows the owner's certificate.

**Outcome (2026-12-18).** Owner created and stored the release key, set the four GitHub secrets, and confirmed that
CI builds the signed APKs and that the app installs fine. Master's auto-version-tagging change (merged 2026-12-18)
makes the tag the release version: `v<major>.<minor>.<patch>` with an optional suffix (e.g. `-beta`) is resolved by
both `android-release.yml` and `desktop-release.yml` and passed to Gradle as `-PappVersion`; a tag without three
numbers fails. `appVersion` in `gradle.properties` is only the local/untagged fallback (keep it near the latest
release); README/workflows/gradle.properties updated. Phase H is complete.

### 3. Phase I — real-phone session: calls, soak, QR (owner + Claude)

**Goal.** Judge what the emulator cannot: call audio (echo cancellation, earpiece/proximity, speaker, wired/Bluetooth
switching, reconnects), speaking ring (Phase D), locked-phone incoming call through Telecom, headset/car controls,
cellular call hold (`gsm call`), camera QR scanning, real networks/Doze/vendor battery managers, active and passive
soaks.

**Depends on:** A, B, D, F and H completed (done); use the release build from H for the phone.

Steps:
1. Install release APK (or debug, note which) on owner's phone on USB; onboard against desktop node; start
   `adb logcat -v time -s YapYap > phone.log` for the whole session. Note model, Android version, maker.
2. Calls (30–60 min): earpiece echo/proximity; speaker; wired headset/Bluetooth mid-call switch and reconnect;
   mute/deafen; speaking ring while talking/silent (judge threshold on `levels.self`, adjust with measured levels
   if needed); locked-phone incoming call; ringing in periodic mode; call sound judged both sides.
3. QR: scan desktop invite off laptop screen and onboard a second desktop instance.
4. Active soak (~1 h): Wi-Fi → cellular → Wi-Fi, airplane mode 1 min, swipe app away from recents, reboot; after
   each a message both ways and a large file from desktop, timed from logs.
5. Passive soak (a day): use normally in always-on; desktop sends every hour or so; note notification times,
   lateness, service survival, vendor battery kills.
6. Write all results/failures; add follow-up work here or backlog by owner; check roadmap technical debt notes about
   WebRTC/Tor flapping.

**Exit:** call items judged and recorded; each soak case recovers without restart; failures fixed in a follow-up
or backlogged by owner.

**Emulator-only residuals still to confirm here:** locked-screen Telecom incoming call UI and answer, `gsm call`
holding ours, headset/car controls, real camera QR decode (scanner/permission flow already exercised on emulator;
see Verification log), real microphone/echo/proximity, notification delivery from another node while background/closed
(channels and session notifier exist; actual notification not re-triggered in the 2026-12-18 pass).

### 4. Phase J — battery measurement (owner + Claude)

**Goal.** Measure always-on cost over an overnight unplugged phone, and check whether every resume from suspend
logs `WOKE` and refreshes Tor (`NetworkStateTracker` 30 s wake gap); optional second night periodic mode.

Steps:
1. Evening: debug build installed and onboarded, room open, always-on, battery exemption granted;
   `adb shell dumpsys batterystats --reset`, unplug, screen off; desktop sends occasionally noting times.
2. Morning: plug in and immediately capture `dumpsys batterystats > all.txt`,
   `dumpsys batterystats org.yapyap > yapyap.txt`, `dumpsys battery`. Read hours on battery, level drop, app mAh and
   share, CPU time, wake locks, Wi-Fi/mobile bytes, deep-idle time; read night's `NETWORK_CHANGED` lines for
   `change=WOKE` (read log file via `run-as` on debug, or `adb logcat -G 16M` before night on release).
3. If `WOKE` shows on most resumes, record follow-up about refreshing Tor and 30 s gap; do not fix in this phase.
4. Optional periodic-mode comparison night.
5. Only tune ping/keepalive cadence from this evidence as a separate follow-up.

**Exit:** numbers recorded (replace TODO in Phase 4 history below / update this file), verdict acceptable or
follow-up named.

### 5. Phase K — first tagged release and F-Droid (owner-led)

**Goal.** Tagged GitHub release with signed Android APKs beside desktop's; F-Droid question settled.

**Depends on:** H, I passed; owner decisions on STUN defaults and F-Droid submission.

Steps:
1. Decide STUN defaults (`stun.l.google.com` currently in `WebRtcBackendConfig.iceServers`; F-Droid may tag
   `NonFreeNet`): keep and explain, replace with other public servers, or ship none/user-configured (direct links
   only on open networks). If changed, update config/docs and verify before tag.
2. Choose the version and tag it on `master` as `v<major>.<minor>.<patch>` (or `-beta<n>` after it for a beta) and
   push the tag; both release workflows resolve the version from the tag and pass `-PappVersion` (no need to bump
   `gradle.properties` `appVersion`; keep it near the latest release for local/untagged builds). If a release
   already exists race occurs, rerun the workflow.
3. Claude checks release APKs/checksums and arm64 APK installs over H build.
4. If F-Droid yes: prepare metadata recipe for `fdroiddata` (one ABI per build, versionCode scheme, commit, STUN
   explanation, prebuilt natives names, `-PupdateCheck=false` so the app does not look for releases itself); owner opens GitLab MR and answers reviewers (weeks).

**Exit:** public release, signed APKs install over H build; F-Droid decision recorded/MR open if yes.
**Verify:** release page; `apksigner verify`; install on phone.

### 6. iOS Phases 10–13 — later (needs a Mac with Xcode)

Outline only; detail when work starts. Compact shell already serves iOS.
- **10 bring-up:** SQLCipher replaces system `-lsqlite3` (native-driver + `PRAGMA key`); Tor via kmp-tor
  noexec/`resource-lib-tor`; WebRTC framework for Ktor iOS engine. `IosPlatform`: Keychain keyring
  (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`), `NWPathMonitor`, os_log logger, Foundation file access with
  security-scoped URLs, no-op config watcher, media stub, `DeviceType.APPLE`.
- **11 lifecycle:** node runs only foreground; `beginBackgroundTask` flushes outbox on exit; `BGAppRefreshTask`
  opportunistic syncs with local notifications; resume triggers `WOKE`; push later with same design as item 1.
- **12 GUI platform:** document picker, share sheet, QuickLook, `UNUserNotificationCenter`, clipboard.
- **13 voice:** `AVAudioSession` and CallKit; incoming rings only foreground unless push exists.

### 7. Not in this plan / future

- Mobile video and screen share (camera video, remote video/screen reception, MediaProjection/ReplayKit; see
  `docs/av/design.md` §13.5).
- Running `:core` device tests (18) in CI on an emulator via action (optional; local command works).
- Push stage 2 (sealed envelope in the push), APNs/iOS push, UnifiedPush: after item 1's real-phone timings.

## Current state / architecture

### Build and versions (2026-12-18)

- Gradle 9.9.4, AGP 9.1.0 (held back for IntelliJ IDEA 2026.2's Android plugin sync; AGP 9.5.3 worked earlier),
  Kotlin 2.3.20, Compose Multiplatform 1.10.3, JBR 25 daemon (`gradle/gradle-daemon-jvm.properties`).
- `:core` and `:composeApp` are Android-KMP libraries (`com.android.kotlin.multiplatform.library`, configured in
  `kotlin { android { } }`); `:androidApp` is the app module (`MainActivity`, manifest, launcher resources,
  `applicationId`, ABI filters, packaging, build types, AGP built-in Kotlin). Android actuals and
  `YapYapApplication` stay in `composeApp`; components declared in manifest may live in either module; manifest is
  `androidApp`'s. `enableAndroid` decided once in `settings.gradle.kts`; without an SDK `:androidApp` is omitted.
- Version metadata: release workflows take the version from the pushed tag (`v<major>.<minor>.<patch>`, optional
  suffix; `-PappVersion`), Android `versionCode` follows from it; `appVersion` in `gradle.properties` (currently
  0.2.2) is the local/untagged fallback. No Google Play Services; F-Droid-friendly. Dependencies added this cycle:
  `io.github.g0dkar:qrcode-kotlin:4.5.0` (MIT), CameraX 1.5.3, ZXing core 3.5.3 (Apache-2.0).
- Release build (Phase 9 + finish + Phase H): R8 with `androidApp/proguard-rules.pro` (BouncyCastle provider rule),
  resource shrinking, signing from `yapyap*` Gradle properties locally or GitHub secrets in CI, per-ABI APKs
  (`arm64-v8a`, `x86_64`) plus universal; both release workflows run on `v*` tags and take the tag as version.
  CI with the real owner key built and installed signed APKs (Phase H done 2026-12-18); `assembleRelease` also
  passes locally (unsigned without signing properties).

### Core platform

- `JvmPlatform`/`AndroidPlatform` implement the platform primitives. Shared both JVMs: `core/src/jvmCommonMain`
  (`NioFileAccess`/`ChannelPositionedHandle`, `FileAppLogger`, `networkKey`) and
  `PollingNetworkMonitor` (commonMain, 2 s polls with settle and sleep clock).
- Android core: `AndroidKeystoreKeyringSessionFactory` (per-entry AES-256-GCM KeyStore key, AAD service/account,
  `AtomicFile` under `noBackupFilesDir/keyring`), `AndroidEncryptedDriverFactory` (SQLCipher for Android 4.21.0
  under `AndroidSqliteDriver`, WAL after open, one connection, no delete on corruption), `AndroidNetworkMonitor`
  (`ConnectivityManager` default-network callback, `elapsedRealtime` sleep clock),
  `AndroidFileAccess` (content URIs via ContentResolver), `DataDirLock.android.kt` (file lock + process id), Tor
  `resource-lib-tor` exec (`TorBackend.android.kt`/`ResourceLoaderTorExec`, `libtorexec.so` via
  `useLegacyPackaging`; noexec fallback exists but exec preferred for crash isolation), WebRTC sender actuals
  through `getNative()`/`withTransceivers`.
- Media: `core/src/androidMain/kotlin/org/yapyap/media/AndroidMediaNative.kt` — one `PeerConnectionFactory` around
  `JavaAudioDeviceModule` with phone AEC/NS where available; voice only, no video/screen/desktop audio, no voice
  detector. Since M3 it is the **single owner of call audio mode, focus, routing and proximity lock**, entered on
  first microphone/playout start and left when the last stops (`CallAudioTracker` pure ref-count class +
  `CallAudioTrackerTest` in `core/src/androidHostTest`). `setPlayoutDevice` routes communication devices (API 31+) or
  speakerphone/SCO (older); `active` is unused on Android (routing follows playout callbacks). `openMic` disposes
  partial native objects on failure; late callbacks after `close()` are guarded.
- Device tests (`core/src/androidDeviceTest`, 18): keyring (including AAD binding), SQLCipher driver,
  `AndroidFileAccess`, network monitor, transceiver sender. **All 18 pass on `tablet_test` API 31 via
  `:core:connectedAndroidDeviceTest` (2026-12-18).**

### Lifecycle, background modes, notifications

- `YapYapApplication` builds factory + one `YapSession` and never stops it; `MainActivity` renders it, tracks
  `windowFocused`, handles config changes in place (`configChanges`), asks `POST_NOTIFICATIONS` and (always-on only)
  battery-optimization exemption through `PermissionRequests` queue.
- `YapSession` owns one `MessageNotifier` and one `CallNotifier` per running node. `BackgroundRunner` implements:
  - **Always on** (default): `NodeService` (`specialUse` foreground service, plus `microphone` during calls) tracks
    node Running; started from `BackgroundRunner` on Running or leaving screen during boot, stopped otherwise;
    `BootReceiver` starts on `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`; service uses `START_STICKY`.
  - **Periodic:** no node service; unique `PeriodicWorkRequest` (15 min, network constraint) + `SyncWorker`
    (3 min sync window) and `LingerWorker` (holds 1 min after app pauses); node boots on activity resume and stops
    when last hold ends; JobScheduler/Doze can stretch runs (observed 15–46 min).
  - Background setting is `NotificationPrefs.background` in `ui-prefs.json`, shown in Notifications settings via
    `backgroundModeChoice()` (Android only).
- Notifications (L2 shared `AndroidNotifications.kt`): channels `messages` (high), `node` (low, ongoing service),
  `calls` (high, ringtone). IDs in `AndroidNotifications` (`MESSAGE_NOTIFICATION_ID=1`, `CALL_NOTIFICATION_ID=2`,
  `NODE_NOTIFICATION_ID=3`). One message notification per room (tag=`roomKey`), replaced by next message; tap opens
  room via `RoomIntents.open` (`OPEN_ROOM` action + room URI, ignores recents replay). `MessageNotifier` burst:
  first message alerts, messages within **2 s** per room update silently (measured from 2026-12-18 emulator log:
  72 ingested events, synced clusters 12/25/32, max intra-burst gap 0.686 s, next separate 5.38 s+; desktop
  libnotify `replacesId`/`suppress-sound`; AWT fallback lacks replace/silence). Permission denial means no posts.
- Calls: `CallNotifier` feeds `CallSink` (`AndroidCallSink`): ringing notification (`calls` channel, full-screen
  intent, Answer opens app/`CallIntents.answer`, Decline via `CallDeclineReceiver` without opening, tap opens room) +
  Android Telecom self-managed integration (`AndroidTelecom.kt`, `YapTelecomService.kt`,
  `MANAGE_OWN_CALLS`, `BIND_TELECOM_CONNECTION_SERVICE` service). All Telecom state and calls confined to main
  looper; hold/unhold queued in order; pending incoming keyed by room; connection advertises hold/support-hold only;
  room title set as caller display name. `AndroidMediaNative` remains audio owner; Telecom maps answer/reject/
  disconnect/hold/unhold to session operations and muted/deafened while held (restores prior flags).
- The Android node/always-on services still keep the process running continuously; replacing that is item 1.

### GUI shell, spaces, touch, files, QR

- Width classes (`components/WidthClass.kt`): Compact < 600 dp, Medium < 1024, Expanded < 1150, Wide ≥ 1150.
  Compact: top bar, room list, bottom nav (Chats, Friends, Inbox, You), chat as pushed screen, drawer for rail,
  bottom sheets for You/members/profiles; Medium rail+list+chat stack; Expanded/Wide desktop layouts. Back via
  `components/BackPressHandler.kt`; overlays/sheets/settings pop in order. Insets edge-to-edge +
  `AppRoot` safeDrawing; `adjustResize`; `KeepEndOnResize` keeps newest message visible with keyboard.
- Touch behaviour asks `touchInput()` (`gui/platform/TouchInput.kt`, true Android/iOS), layout asks width class.
  `Modifier.yapTouchTarget()` (`components/YapTouchTarget.kt`) gives ≥48 dp touch targets on `YapIconButton`,
  `YapButton`, `YapSwitch`, `YapChip`, `YapTextField` and the screen-level search pill, space header profile row,
  folder colour swatches. Action menus: `YapActionMenuArea` (`components/YapActionMenu.kt`) chooses desktop popup
  vs touch bottom sheet (`LocalOpenSheet`/`YapActionList`); `components/SecondaryClick.kt` has secondary-click and
  touch long-press modifiers. Message long-press sheet includes reply/thread/copy/add reaction/edit/pin/delete
  (`Soon` where unimplemented); reaction opens emoji picker bottom sheet on Compact.
- Spaces (post-merge cleanup §3): `SpacePane` touch path opens action sheets with same items as popup; admin room
  move up/down from visible rows via pure `SpaceRoomTree.moveTargets` (unit tested), move items disabled while
  `busy` (`SpaceMoveMenu.kt` shared with Compact drawer); pointer drag only wider/pointer; always-visible ellipsis on
  touch. Compact drawer renders rail spaces/folders with expand/collapse and long-press Move up/down. Folder
  styling/creation/moving-between-folders stay desktop/rail; folder styling pointer-only (touch long press is
  reorder drag). Category rename sheet/hover; Compact profile card is `YapBottomSheet`; Inbox bottom nav shows
  `YapCountBadge` (cap 99+); `ReadOnlyNotice` unchanged.
- Files/sharing: `LocalFiles.android.kt` + `platform/FileSources.android.kt` + `DocumentRequests.kt` process-level
  bridges (cancellable continuations; activity recreation such a result offered as share; created doc deleted if
  unclaimed), `StoredFileProvider`, persistent grants, copy-only shares, `ShareReceiver`/`ShareIntents` for
  `ACTION_SEND`/`SEND_MULTIPLE` (room picker list filtered to writable rooms; text in composer, files in tray).
  `ReadHeader.android.kt`/`ReadHeader.jvm.kt` + `FileSources` helpers shared for media size/video shape. Attachment
  long press sheet has name/size/Open/Save copy; playing video controls show on tap 3 s.
- Invite QR: `screens/shell/InviteQr.kt` draws base64 invite as QR (error correction M) in 280 dp white slot with
  4-module quiet zone via `qrcode-kotlin` 4.5.0; `PendingInviteOverlay` uses it; `invite_qr_soon` placeholder
  removed; `InviteQrBitmap` shared test fixture; `InviteQrTest` (JVM) and `QrCodeDecoderTest` (Android host) decode
  with ZXing. Android scanning: `platform/QrScanner.kt` `expect scanQr(): QrScanner?` (null desktop/iOS; Android
  checks `FEATURE_CAMERA_ANY`), `QrScanner.android.kt` requests CAMERA through `PermissionRequests`, launches
  full-screen `QrScanActivity` via `QrScanRequests` (single active scan; cleanup on activity destroy), CameraX
  preview+`ImageAnalysis` with `QrCodeAnalyzer` (reused luminance buffer, catches bad frames) feeding
  `QrCodeDecoder.decodeQr`; scanned text fills Sponsor dialog through `SponsorController.codeChanged`. Manifest has
  CAMERA permission, optional camera feature, scanner activity configChanges. Denial shows toast and paste still
  works; `SponsorDialog` disables Scan while scanning, catches errors with `sponsor_scan_failed`.
- Calls: space voice rooms join/leave call via session; `CallController` speaking ring uses native detector if
  capability `voiceDetection` is on, otherwise same `SpeakingDetector` over `levels.self` gated by
  unmuted-and-transmitting (Phase D); `levels.self` is outgoing track `audioLevel`. Capabilities: `video=false`,
  `screenShare=false`, `voiceDetection=false`, `callOutputRoutes=true` (Android) / false elsewhere; phone-only output
  control is nullable `CallStrip.outputControl`.
- Permissions bridge: `PermissionRequests` queues requests one dialog at a time, resumes waiters on destroy;
  `QrScanRequests` single waiter similarly. `MainActivity` registers Document/Permission/QrScan bridges.
- Manifest includes: INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE,
  RECEIVE_BOOT_COMPLETED, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, POST_NOTIFICATIONS, RECORD_AUDIO,
  MODIFY_AUDIO_SETTINGS, BLUETOOTH_CONNECT, WAKE_LOCK, FOREGROUND_SERVICE_MICROPHONE, USE_FULL_SCREEN_INTENT,
  MANAGE_OWN_CALLS, CAMERA + optional camera feature; `allowBackup=false` and data extraction excludes all.
  Declares `MainActivity` (singleTask, share filters, configChanges), `NodeService`, `QrScanActivity`,
  `YapTelecomService`, `CallDeclineReceiver`, `BootReceiver`, `StoredFileProvider`.

## Decisions

### Owner decisions (2026-12-13/16)

1. **Android first.** iOS outlined (Phases 10–13) for later on a Mac.
2. **Background behaviour is a user setting:** always-on (default today; foreground service keeps node/Tor up) or
   periodic sync (WorkManager ≥15 min). **Next change (item 1): push wake-ups + proper process management;**
   always-on becomes opt-in, push (or periodic without push) becomes default.
3. **Voice calls in scope**; camera video/screen share future.
4. **Distribution sideloaded signed APKs / F-Droid-friendly, not Google Play:** no Google Play Services dependency
   except FCM in the push flavor (2026-12-18, item 1; a `foss` flavor stays free of it);
   `specialUse` foreground service and battery-optimization exemption are fine; F-Droid submission decision still
   open (Phase K); STUN defaults decision still open (Phase K).
5. **Phones don't relay for others unless user opts in:** `relayForOthers` setting off by default on phones,
   `runtimeDefaultsFor(ANDROID/APPLE)` off, desktop/headless on; availability 0 means opted out.

### Finish decisions and settled items

- **Telecom integration chosen:** hand-written self-managed `ConnectionService`/`PhoneAccount` over androidx
  `core-telecom`; no new Jetpack dependency; `MANAGE_OWN_CALLS`; `CAPABILITY_SELF_MANAGED` required despite
  deprecation warning on newer targets. Owner agreed to do it; code done, emulator outgoing call verified; hardware
  call cases remain Phase I.
- **WebRTC gaps fixed (finish A/B):** `answerTimeout = 40 s` (under `sessionAwaitTimeout = 45 s`, measured from
  Tor logs: normal 0.1–5 s, slow first/restart 9.4–22.8 s, outliers 55.8/60.6 s due dial); session-tagged signals
  `WebRtcSessionId` UUIDv7 + `REFUSAL` kind; late stale signals dropped/refused; peer restart/reinstall cases
  recover without half-open links; residual Tor transport gaps backlogged in roadmap/webrtc-health (described in
  Phase B outcome below).
- **One owner for Android call audio (M3, 2026-12-16):** mode/focus/proximity/routing in `AndroidMediaNative`,
  entered on first mic/playout start, left on last stop; `AndroidCallSink` only ringing/Telecom/service state.
- **Touch target rule (L5, 2026-12-16):** tap-target **size follows input** (on touch every clickable ≥48 dp,
  centralized via `yapTouchTarget()`); **layout follows width class**. Responsive standard updated.
- **Design choices from finish C–G:** apostrophe/quote checks and plain `'`/`"`; notification burst window 2 s;
  `qrcode-kotlin` 4.5.0; CameraX 1.5.3 + ZXing 3.5.3; self-managed Telecom; QR slot 280 dp (docs updated).
- **Push (2026-12-18, item 1):** FCM sent by the sending device, no relay or server of ours; one Firebase project
  per network set by the owner (members can read the key: accepted); iOS push deferred. Details in item 1.
- **Still open for owner later:** STUN defaults (Phase K), F-Droid submission (Phase K), push background-mode
  migration and stage 2 (item 1), real-phone judgments (Phase I/J); Phase H is done (secrets/CI signed APKs/install
  confirmed
  2026-12-18).

## Ground rules

- **Start of work:** read `.maister/docs/INDEX.md` and the standards named by the work; most work uses
  `architecture/composition-root.md`, `backend/structure.md`, `frontend/gui-boundary.md`, `frontend/state.md`,
  `global/minimal-implementation.md`, testing standards; mobile-specific standards already updated under
  `.maister/docs/standards/{frontend/{responsive,resources,components},global/release-build,architecture/config-and-limits}.md`.
- **Platform shape:** `Platform` member for platform inputs (Android `Context`) or test replacement; `expect fun`
  otherwise. Platform code supplies primitives, never GUI components. Keep governance tests green:
  `ArchitectureTest` scans every `*Main`; `PublicApiSurfaceTest`; `GuiApiBoundaryTest` scans `composeApp/src` and
  `androidApp/src`; declare source-tree inputs when tests read files.
- **Build/test commands** (use `ANDROID_HOME=/home/krzys/.local/bin/Android/Sdk`, `-PenableAndroid=true`):
  - Full gate: `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`
    (JVM+Android host tests; `checkComposeStringValues` has a pre-existing config-cache warning but succeeds).
  - Device tests: start emulator, then `:core:connectedAndroidDeviceTest` (18 tests).
  - Debug APK: `./gradlew -PenableAndroid=true :androidApp:assembleDebug`; install
    `androidApp/build/outputs/apk/debug/androidApp-universal-debug.apk`.
  - Release: `:androidApp:assembleRelease` (R8; unsigned unless signing properties).
  - Integration (desktop JVM, real natives): `-PintegrationTests` for
    `WebRtcInMemorySignalingIntegrationTest` (opt-in; natives can be flaky — rerun once before reading a failure).
- **Emulators/AVD:** local available AVD is `tablet_test` (Pixel Tablet, Android 12/API 31, x86_64); start headless
  with `-no-window -no-audio -gpu auto` (`-gpu swiftshader_indirect` segfaulted; long command timeout). Old
  `yapyap_phone`/`yapyap_tablet` API 36 AVDs from the original plan may not exist in this environment. adb:
  `/home/krzys/.local/bin/Android/Sdk/platform-tools/adb`. Phone-size checks on tablet: `adb shell wm size
  1080x2340; adb shell wm density 420`, reset with `wm size reset; wm density reset`. Use `adb shell uiautomator
  dump /sdcard/window.xml` + parse `text`/`content-desc`/bounds to tap by label (`input tap x y`); `input swipe x y
  x y+1 900` for long press; `input text` (`%s` for space); home keyevent 4 can exit app at root, sheet back first.
  Debug build allows `run-as org.yapyap`.
- **Real phone (I/J):** owner's phone on USB, use `-s`/`ANDROID_SERIAL`; touch only `org.yapyap`; never `pm clear`/
  uninstall without asking (identity may be kept); release build is non-debuggable so read logs from logcat tag
  `YapYap` (`adb logcat -v time -s YapYap > phone.log`), not `run-as`; release and debug use different keys so
  switching requires uninstall and loses identity. Decide build before onboarding.
- **Network/soak tools:** Wi-Fi `svc wifi disable/enable`; airplane `cmd connectivity airplane-mode enable/disable`;
  deep idle `dumpsys deviceidle force-idle` with screen off + `dumpsys battery unplug` (`battery reset`);
  `am kill org.yapyap` or `kill -9` under `adb root`; timings from logs not screen. `adb emu gsm call <number>`
  for cellular hold.
- **Desktop driving:** original Xwayland/loopback instructions: run `Xwayland :99 -geometry 1400x900 -decorate`,
  `env -u WAYLAND_DISPLAY DISPLAY=:99 YAPYAP_X11=1 ./gradlew :composeApp:run --args="--data-dir <scratch>
  --loopback --keyring-ns <ns>"`; XTEST for clicks; two loopback instances share clipboard; clean scratch data and
  secret-tool ns afterwards. A real desktop YapYap may be running on the host using `~/.yapyap`; do not disturb its
  data/keys unless testing explicitly.
- **Measured values:** every new timeout/threshold is a config field documented with measured logs/numbers, not
  invented; owner-led phases (H/J/K) Claude prepares commands, owner types secrets in own terminal or `!` session.
- **Owner decisions:** do not make owner-decided choices (release key/merge, real-phone use, battery measurement,
  F-Droid/STUN, push provider) autonomously; prepare options/recommendation.

## File map

Core:
- `core/src/commonMain/kotlin/org/yapyap/wiring/{Platform,OrchestratorFactory,DefaultNodeAssembler}.kt`,
  `core/src/{jvmMain,androidMain,iosMain}/kotlin/org/yapyap/wiring/OrchestratorFactory.*.kt`
  (`JvmPlatform`, `AndroidPlatform`).
- Android primitives: `core/src/androidMain/kotlin/org/yapyap/{crypto/AndroidKeystoreKeyringSessionFactory.kt,
  persistence/AndroidEncryptedDriverFactory.kt,transport/network/AndroidNetworkMonitor.kt,
  media/AndroidMediaNative.kt,media/CallAudioTracker.kt,orchestrator/file/io/AndroidFileAccess.kt,logging/Logcat.kt}`
  and shared `core/src/jvmCommonMain/kotlin/org/yapyap/{orchestrator/file/io/{NioFileAccess,ChannelPositionedHandle},
  logging/FileAppLogger,transport/network/NetworkKeys}.kt`, `core/src/commonMain/.../PollingNetworkMonitor`.
- Platform interfaces: `core/src/commonMain/kotlin/org/yapyap/{crypto/store/KeyringSession.kt,
  transport/network/NetworkMonitor.kt,persistence/DatabaseFactory.kt,persistence/DatabaseInitializer.kt,
  logging/AppLogger.kt,config/ConfigFileWatcher.kt,orchestrator/file/io/FileAccess.kt,
  orchestrator/file/FileSource.kt,media/MediaNative.kt}`.
- Platform expect funs: `transport/tor/backend/TorBackend.kt` (`resource-lib-tor`), `orchestrator/boot/DataDirLock.kt`,
  `transport/webrtc/backend/{TrackSending,SenderTuning,SenderTrackId}.kt` (Android via
  `core/src/androidMain/.../transport/webrtc/backend/Transceivers.kt`).
- Tests: `core/src/androidDeviceTest/` (18), `core/src/androidHostTest/` (fixtures + `CallAudioTrackerTest`),
  `core/src/jvmTest/.../{ArchitectureTest,PublicApiSurfaceTest,GuiApiBoundaryTest}`,
  `core/src/commonTest/.../WebRtcInMemorySignalingIntegrationTest.kt`.

Build/app:
- `settings.gradle.kts`, `core/build.gradle.kts`, `composeApp/build.gradle.kts`, `androidApp/build.gradle.kts`,
  `androidApp/proguard-rules.pro`, `gradle/libs.versions.toml`, `gradle.properties`,
  `gradle/gradle-daemon-jvm.properties`, `.github/workflows/{android,android-release,desktop-release}.yml`,
  `README.md`.
- `androidApp/src/main/AndroidManifest.xml`, `androidApp/src/main/kotlin/org/yapyap/MainActivity.kt`,
  `androidApp/src/main/res/` (`xml/data_extraction_rules.xml`, `xml/file_paths.xml`).

composeApp Android:
- `composeApp/src/androidMain/kotlin/org/yapyap/{YapYapApplication,NodeService,BootReceiver,BackgroundRunner,
  SyncWorker,LingerWorker,CallDeclineReceiver}.kt`
- `.../gui/session/{NotificationSink.android,AndroidNotifications,ShareReceiver,AndroidCallSink,AndroidTelecom,
  YapTelecomService}.kt`
- `.../gui/platform/{LocalFiles.android,FileSources.android,DocumentRequests,StoredFileProvider,PermissionRequests,
  CallPermissions.android,QrScanner.android,QrScanRequests,QrScanActivity,QrCodeAnalyzer,QrCodeDecoder}.kt`
- `.../gui/media/{ReadHeader.android,ImageSize.android,VideoShape.android}.kt`
- `composeApp/src/androidMain/res/values/strings.xml`, `composeApp/src/{jvmMain,iosMain}/...` platform actuals:
  `ReadHeader.jvm.kt`, `QrScanner.jvm.kt`, `QrScanner.ios.kt`; `io/JvmMediaNative` etc.

composeApp common (`composeApp/src/commonMain/kotlin/org/yapyap/gui/`):
- `session/{YapSession,NotificationSink,DataDir,BackgroundModeChoice,CallSink,IncomingShare}.kt` (Android's
  `ShareReceiver.kt` in the Android map holds `ShareIntents`; there is no separate common file).
- `prefs/{UiPreferences,SpaceRail}.kt`, `capabilities/Capabilities.kt`, `platform/{LocalFiles,TouchInput,
  CallPermissions,QrScanner}.kt`.
- `screens/shell/{MainShell,CompactShell,ChatHeader,ChatComposer,MessageRow,MessagePane,MessageMarkdown,InviteQr,
  FolderMenu,ProfileCard,ProfileEditorModal,SpacePane,SpaceRailColumn,SpaceMoveMenu,CallBar,CallStrip,
  AudioOutputControl,InboxPopout,PendingInviteOverlay,ShellOverlays,MainShell...}.kt`.
- `screens/settings/{SettingsModal,VoicePane}.kt`, `screens/setup/{SponsorDialog,SponsorController,Base64Encoder}.kt`,
  `components/{WidthClass,BackPressHandler,YapModal,YapBottomSheet,YapActionList,YapActionMenu,YapTouchTarget,
  YapCountBadge,SecondaryClick,ScrimOverlay,YapContextMenu,YapButton,YapIconButton,YapChip,YapSwitch,YapTextField}.kt`,
  `state/{CallController,CallNotifier,MessageNotifier,SpacesController,SpaceRoomTree,SpeakingDetector,RoomListItem,
  MonotonicClock}.kt`, `composer/EmojiPicker.kt`, `files/{AttachmentView,FileActions,AttachTray}.kt`,
  `media/{VideoPlayer,Lightbox}.kt`.
- Resources: `composeApp/src/commonMain/composeResources/values/strings*.xml` (check script
  `checkComposeStringValues` rejects `\'`, `\"`, `%%` and checks plural items).
- Tests: `composeApp/src/{commonTest,jvmTest,androidHostTest}/...` including `InviteQrTest`, `InviteQrBitmap`,
  `QrCodeDecoderTest`, `MessageNotifierTest`, `CallControllerTest`, `SpaceRailTest`, `SpaceRoomTreeTest`,
  `BelowAnchorPositionProviderTest`.

Docs/standards:
- `docs/guide.md` §5/§8, `docs/transport.md`, `docs/gui-api.md`,
  `docs/gui/{02-layout-and-adaptive,04-screens,05-settings,07-implementation-plan,08-feature-readiness,10-windows,
  11-files-and-embeds}.md`, `docs/webrtc-health.md`, `docs/av/design.md` §8.3/§13, `docs/envelope-redesign.md`,
  `docs/push notification diagram.mmd`, `docs/mobile/plan.md` (this file).
- `.maister/docs/standards/{frontend/responsive,frontend/resources,frontend/components,frontend/state,
  global/release-build,global/design-constraints,architecture/config-and-limits,backend/transport}.md`,
  `.maister/docs/project/{roadmap,tech-stack,architecture}.md`, `.maister/docs/INDEX.md`.

## Completed work summary

### Implementation Phases 1–9 (done 2026-12-13/14)

- **1 — Android build bring-up and CI:** Android targets compiled; Tor exec (`libtorexec.so` extracted
  `useLegacyPackaging`; crash isolation preferred; noexec fallback exists); WebRTC Android engine via
  `stream-webrtc-android`; ABIs `arm64-v8a`/`x86_64`; `.github/workflows/android.yml` runs
  `:androidApp:assembleDebug :core:testAndroidHostTest :composeApp:testAndroidHostTest`; launcher CI works.
- **1b — Gradle 9/AGP 9/app module:** Gradle 9.9.4 + AGP 9.1.0 (AGP 9.5.3 worked, back to 9.1.0 with
  `android.suppressUnsupportedCompileSdk=37.0` for IDEA sync; bump when IDE supports); `:androidApp` owns
  `MainActivity`, manifest, launcher; `:core`/`:composeApp` KMP libraries; AGP built-in Kotlin, JBR 25; host tests
  wired; governance tests include Android source trees; CI no `setup-java`.
- **2 — Android core/platform/first message:** `OrchestratorFactory.android`, AndroidKeyStore keyring (AES-GCM AAD
  bound entries), SQLCipher for Android WAL single connection, `AndroidNetworkMonitor` (`elapsedRealtime`),
  no-op config watcher, Tor exec, media stub; same `BootConfig.localDeviceType=ANDROID`; device tests 16/16 then;
  two-node real Tor message/file between desktop harness and tablet verified (needs re-check with real desktop GUI,
  arm64 already covered on S25+ in Phase 4).
- **3 — Lifecycle/always-on/notifications:** `YapYapApplication` builds one session; `MainActivity` renders/sets
  focus/configChanges; `MessageNotifier` in session; `AndroidNotificationSink` per room `messages` channel,
  replace by tag, tap `OPEN_ROOM` via `RoomIntents`; `NodeService` `specialUse` foreground service (started when
  Running, stops otherwise, `START_STICKY`, `BootReceiver` on boot/update); permissions POST_NOTIFICATIONS + battery
  exemption; emulator checks message arrival in Doze/background, rotations, reboot/update/kill restart; emulator
  never suspends so 30 s wake gap question and battery left for real phone.
- **4 — Periodic sync/background setting/relay policy:** `BackgroundMode` setting (ALWAYS_ON default / PERIODIC);
  `BackgroundRunner`, `SyncWorker` (3 min window), `LingerWorker` (1 min), periodic WorkManager (15 min, unique,
  network constraint, KEEP); session lifecycle lock; `relayForOthers` setting off on phones via
  `runtimeDefaultsFor`; WorkManager 2.12 no Play Services; measured JobScheduler batching 15–46 min; Galaxy S25+
  always-on delivery verified; **battery NOT yet measured (Phase J)**; `%%` string bug found/fixed in Phase 6;
  backlog notification burst fixed in finish C.
- **5 — Width-class shell:** `WidthClass` boundaries Compact<600, Medium<1024, Expanded<1150, Wide≥1150; Compact
  shell top bar/drawer/bottom nav/You sheet/pushed chat; Medium rail + stacked list; dialogs `YapModal` full-screen
  on Compact, cards on wider; `BackPressHandler` via navigationevent-compose + Esc desktop; overlays/sheets/
  settings back order; resizing keeps room/docks panel; safeDrawing insets. Verified on Galaxy S25+ and
  tablet/desktop.
- **6 — Touch/input polish:** `touchInput()` true Android/iOS; behaviour by input, sizes by width class; message
  long-press action sheet (`YapActionList` in `LocalOpenSheet`), links/attachments sheet; common `SecondaryClick`
  long-press/right-click; Compact 48 dp targets; composer send button on touch + emoji picker sheet; `adjustResize`
  + `KeepEndOnResize`; hidden touch-inapplicable settings; no drawer edge swipe; string `%` fix; scrim tap-through
  fix; sheet max 640 dp centered. Updated later by L5 `yapTouchTarget()`.
- **7 — Android files/sharing:** `LocalFiles.android` picker/open/save via system picker/viewer/create-document;
  `DocumentRequests` process-level continuation bridge (unclaimed result handled via share/delete); persisted
  grants (`FileSource.ContentUri`), copy-only grant fallback; `StoredFileProvider`; `ShareReceiver`/`ShareIntents`
  `ACTION_SEND`/`MULTIPLE`; `ReadHeader.android` media sizes; Coil content-URI images/GIF, Media3 video;
  attachment long-press actions; video controls on tap; **QR scan deferred** then completed in finish E/F.
- **8 — Android voice calls:** `AndroidMediaNative` voice stack (`JavaAudioDeviceModule`, communication devices/
  route, `setVolume`, no video/detector), `CallController`/`CallNotifier` session flows, `CallSink`/
  `AndroidCallSink` ringing notification (`calls` channel, fullscreen intent, Answer/Decline, lock screen alert),
  `CallDeclineReceiver`, NodeService microphone type during calls; calls survive screen off; **updated in finish
  D/G/M3** (speaking ring, Telecom, audio ownership). Real-phone audio judgment left Phase I.
- **9 — Release hardening/soak/docs:** R8 minify/resource shrink, BouncyCastle keep rule, signing properties,
  ABI+universal APKs, versionCode from app version, CI release workflow on tags; soak on emulator/desktop found
  WebRTC lost-offer and peer-restart/reinstall gaps (fixed in finish A/B); release docs/workflows. CI with real
  owner key completed in Phase H (2026-12-18); tag-driven version/auto versioning merged from master 2026-12-18.

### Finish Phases A–G (done 2026-12-14/18)

- **A — WebRTC unanswered offer fails session:** `WebRtcBackendConfig.answerTimeout=40 s` (measured under
  `sessionAwaitTimeout=45 s`; normal offers 0.1–5 s, slow/dial 9.4–22.8 s, outliers 55.8/60.6 s), answer watch in
  session scope; failed renegotiation fails whole session (files failover as normal); flap backoff checked.
  Integration tests: first offer dropped, ICE restart dropped, both-offers-lost glare. Soak exit met for airplane
  and desktop start, partial for network switch due to Tor path (backlogged): Tor descriptor refresh after peer
  re-publish; dial budget expiry doesn't refresh onion lookups.
- **B — WebRTC signals name session:** `WebRtcSessionId` UUIDv7 in `SignalHeader` (sender + optional target
  session, 33 bytes max), new sealed `REFUSAL` kind; receiver refuses unknown/unapplied offer; newer first offer
  replaces paired session; stale signals dropped; early ICE keyed by session; sender `WebRtcTransport.isCurrent`
  filters signals whose session is no longer current; polite rollback stops watch; glare resend. Six new opt-in
  integration tests (17/17 with `-PintegrationTests`). Soak: desktop restart and killed process recover without
  restart; reinstall occasionally delayed by Tor gaps (backlogged: send waiting on dial won't move to newly adopted
  stream; dead peer stream stays winner until 20 s send timeout; late descriptor fetch).
- **C — Small fixes:** all 50 `\'` converted to `'`; `checkComposeStringValues` refuses `\'`, `\"` and checks
  plural `<item>` values (reports `name[quantity]`); `search_none_body` quote fixed; `MessageNotifier` 2 s burst
  window (measured: 72 events, clusters 12/25/32, max intra gap 0.686 s, next 5.38 s; desktop libnotify replacement
  + `suppress-sound`, AWT fallback none); `TrackingPacketOutbox` recording under lock + test double locks; docs
  updated.
- **D — Speaking ring:** `CallController` takes `Capabilities.voiceDetection`; without detector runs
  `SpeakingDetector` over `levels.self` gated by unmuted/transmitting, clears detector when not transmitting; with
  detector keeps `selfSpeaking`. `levels.self` is outgoing track level via WebRTC stats; real-phone threshold still
  judged Phase I. Tests cover quiet/loud/hold/native path.
- **E — Invite QR:** `qrcode-kotlin` 4.5.0 (MIT, commonMain, no transitive deps) chosen over porting Nayuki; QR
  contents = same base64 invite overlay shows/copies; 300-byte invite = 400 base64 chars, error correction M;
  `InviteQr` draws modules with 4-module quiet zone on white in 280 dp slot; placeholder `invite_qr_soon`/`SoonChip`
  removed; `InviteQrTest` decodes with ZXing; GUI docs/tech-stack updated.
- **F — QR scanning:** `scanQr()` expect/actual null desktop/iOS; Android checks FEATURE_CAMERA_ANY; CAMERA via
  `PermissionRequests`; full-screen CameraX 1.5.3 + `ImageAnalysis` + ZXing core 3.5.3 `QrCodeDecoder`; `QrScanner`
  Activity via `QrScanRequests` process bridge; scanned text -> SponsorDialog `codeChanged`; manifest optional
  camera feature + activity configChanges; host decode test; R8 release build passes. Emulator denial/toast +
  dialog verified 2026-12-18; real camera decode in Phase I.
- **G — Telecom:** hand-written self-managed `ConnectionService`/`PhoneAccount` (`AndroidTelecom`,
  `YapTelecomService`; `MANAGE_OWN_CALLS`, BIND_TELECOM_CONNECTION_SERVICE permission guard); ringing notification
  remains `AndroidCallSink` UI; maps answer/reject/disconnect/hold/unhold to session; mutes/deafens while held and
  restores previous flags; audio owner stays `AndroidMediaNative`; all state/calls confined to main looper, ordered
  hold queue, pending incoming keyed by room, caller display name = room title, hold capabilities only,
  `CAPABILITY_SELF_MANAGED` deprecation warning accepted (required for self-managed). Release build + host tests
  pass. Emulator outgoing voice-room call verified Telecom `DIALING -> DISCONNECTED LOCAL` on leave 2026-12-18;
  incoming/locked/cellular/headset/car in Phase I.

### Post-merge review cleanup, spaces phone, reviews (2026-12-18)

Old `pragmatic-review.md` (2026-12-16) found no critical/high; all its items done:
- **M1:** `FileSources.android.kt` shared open/size helpers (`openDescriptor`, `openInput`, `descriptorSize`,
  `fileUri`) used by `LocalFiles.android` and `ReadHeader.android`.
- **M2:** `ChatHeaderAction(s)` shared by full/Compact headers.
- **M3:** call audio single owner in `AndroidMediaNative` (see above).
- **L1:** `ReadHeader.jvm.kt`; **L2:** `AndroidNotifications.kt` shared channels/ids/intents; **L3:**
  `PermissionRequests.request` queue instead of MainActivity launcher (chains battery exemption); **L4:**
  `YapActionMenuArea` + `SecondaryClick.kt` shared menus/long-press; **L5:** `Modifier.yapTouchTarget()` + updated
  responsive standard; **L6:** `ConfigFileWatcher.NoOp`; **L7:** `Capabilities.callOutputRoutes` nullable output
  control; **L8:** `VoicePane` wrapped video section.
- **Spaces phone:** `SpacePane` long-press sheets with room reorder from visible rows, visible touch ellipsis,
  Leave/category rename sheets, touch targets; Compact drawer renders rail spaces/folders with expand/collapse and
  Move up/down sheets; pure `SpaceRoomTree.moveTargets` + tests; `SpaceMoveMenu.kt` shared move items; disabled
  while `busy`; `FolderMenuHost` pointer-only on touch reorder rails; Compact profile sheet; Inbox count badge;
  `ReadOnlyNotice` seen in Compact read-only room; folder creation/move-between folders/folder styling remain
  desktop/rail only (documented).
- **Follow-up pragmatic review 2026-12-18 (whole-work):** fixed all flagged issues: Telecom main-looper
  confinement/ordered hold/stale incoming correlation/failure callbacks/caller display name; pointer-vs-sheet
  action menu via `YapActionMenuArea` (removed `rememberActionSheet`), rail folder long-press conflict (styling
  pointer-only), QR scanner lifecycle/analyzer catch+buffer reuse/hint/single-waiter/SponsorDialog guard,
  PermissionRequests queue, AndroidMediaNative audio lock/routing/close guards/partial leak/CallAudioTracker tests,
  touch targets (search pill, profile row, colour swatches), docs drift; Low cleanups (stale wrapper removals,
  helper `moveUpDownItems`, `ProfileModalContent`, KDoc, shared `InviteQrBitmap`, header spacing, etc.). Review
  reports were in `/tmp` and not committed; old `docs/mobile/pragmatic-review.md` removed in consolidation.

## Verification log (2026-12-18)

**Master merge and Phase H:** merged `master` (`ea704b94`) into `mobile`; only `docs/mobile/android-finish.md`
conflicted (modify/delete) — file stays deleted and master's tag-driven release note was folded into this document.
Master's auto-versioning (`README`, both release workflows, `gradle.properties` comment), icon fixes and
`BelowAnchorPositionProviderTest` measured-window test merged; the leftover unused test field from auto-merge was
removed. Owner confirmed the GitHub secrets are set, CI builds the signed APKs and installs fine (Phase H done).

Commands run on the worktree (all Android with `ANDROID_HOME=/home/krzys/.local/bin/Android/Sdk`,
`-PenableAndroid=true`):
- `check :core:testAndroidHostTest :composeApp:testAndroidHostTest` — **passed**.
- `:androidApp:assembleRelease` — **passed** (unsigned arm64-v8a, x86_64, universal APKs).
- `:androidApp:assembleDebug` + install on `emulator-5554` (`tablet_test` API 31) — **passed**.
- `:core:connectedAndroidDeviceTest` — **18/18 passed** on `tablet_test` API 31.

Compact emulator walkthrough (`wm size 1080x2340`, `wm density 420`, debug APK, existing test data; reset size/
density afterwards):
- **Spaces/drawer:** opened drawer, saw test space; opened it, saw space header, room list (`buh`, `voice`) and
  Room options sheet (Mute/Hide); opened Space menu sheet (Leave space) and Back closed sheet; room Back returned
  to room list. Inbox count not visibly shown because no unread existed (badge component present).
- **Forms:** Create room (full-screen with optional name, search, member picker, Cancel/Create; Back closes);
  New space dialog (Back closes); Sponsor a newcomer dialog; profile editor via You -> Edit profile (Back closes);
  message long-press action sheet (Reply/Create thread/Copy text/Copy message ID/Add reaction/Edit Soon/Pin/Delete
  Soon) and Add reaction opened emoji picker bottom sheet. Invite overlay not live-opened (requires outstanding
  pending invite/newcomer state); QR code generation tested via JVM/host decode tests.
- **Settings/nav:** You -> Settings full-screen list; Appearance pushed a page and Back popped to Settings then
  closed settings.
- **Image picker:** tapping profile avatar opened system Recent images picker full-screen; Back returned to
  profile editor (shared `pickImage`/`DocumentRequests` path).
- **Read-only:** read-only notice rendered at bottom of Compact read-only space rooms (`buh`, `voice`).
- **Share-in:** `am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT ... -p
  org.yapyap` opened "Share to which room?" listing only writable DM `kswiorek` (read-only space rooms excluded);
  tapping it opened the DM with text in composer (not sent).
- **QR permission denial:** Sponsor -> Scan QR code opened system camera permission dialog; Deny showed toast
  "Camera permission is needed to scan an invite QR code." and dialog remained usable.
- **Voice/call/Telecom:** space `voice` room showed "No one is here yet" + Join call; Join produced Compact call
  strip (Unmute, Deafen, Audio output, Leave call, Calling… timer) and Telecom log showed self-managed call
  ACTIVE->DIALING; Audio output sheet listed Automatic/Speaker; Leave call teardown showed Telecom
  DIALING->DISCONNECTED (LOCAL). No audio/echo judgment (headless `-no-audio`).
- **Notifications:** `dumpsys notification` shows channels `messages`, `node`, `calls` and node foreground
  notification; actual incoming message notification/background/closed-window delivery and space-room naming were
  not re-triggered in this pass (requires another node sending; paired desktop was running but not driven at UI).
- **Pending for Phase I:** invite overlay live, admin-only manage-space/space-icon/space-room dialogs (current
  emulator account is a non-admin member; shared picker path verified via profile editor), locked-screen incoming
  Telecom call/cellular hold/headset controls, real camera QR decode, real-phone audio/proximity/echo, notification
  delivery/space-room naming with second node, plain-room call (voice-room join tested).

**Mobile UX pass (2026-12-18, after the log above):** same emulator resized to phone (`wm size 1080x2340`,
`wm density 420`, debug APK). Screenshots are in `/tmp/yapyap-mobile-screenshots` (before/after; not committed).
- **System bars (updated 2026-12-20):** the activity stays edge-to-edge with both system bars visible and
  transparent over the app's own background (`bgApp`: #2C2D32 dark, #DBDEE4 light), so the navigation buttons sit on
  the app background instead of a black or white strip. A non-auto `SystemBarStyle` with transparent scrims turns off
  Android's contrast scrim behind the 3-button navigation bar (the default `auto` style keeps it); the earlier
  immersive hide of the navigation bar was reverted. The status and navigation bar icon appearance follows the app's
  theme (light icons on the dark palette, dark icons on the light palette), verified by switching Dark/Light in
  Appearance on the phone-sized emulator (`tablet_test`, API 31, 3-button navigation, 1080×2340 at 420 dpi;
  screenshots in `/tmp/yapyap-system-bars-screenshots`: onboarding dark, shell dark, settings light, shell light,
  keyboard light; the navigation bar band pixels match `bgApp` in both themes). The soft keyboard still shows the
  system navigation row while it is open, as Android requires (screenshot 51 of the earlier pass).
- **Settings wrapping:** `SettingsRow` takes `stackOnCompact` for wide controls (chip groups, clear-cache button), and
  `YapChipChoice` is a wrapping `FlowRow` instead of a horizontally clipped row; `YapChip` centres its 14 sp label
  and uses 8 dp gaps (screenshots 37, 38, 40). Checked Appearance, Chat, Notifications, Voice, Files, Advanced,
  Account, Devices and Members at 100 % and 150 % interface zoom. While testing 150 % zoom, fixed `WithUiZoom`
  multiplying both density and fontScale (text scaled by the square of the zoom, clipping rows and the bottom
  navigation); sp now follow the multiplied density linearly.
- **Friends and tabs:** the friends tabs are now the Inbox-style underline tabs (`YapTab`, shared with
  `InboxPopout`) with Online/All/Pending/Blocked icons and the Pending count; Add friend/Close is a round icon
  button beside the title on Compact; the presence dot sits on the avatar instead of floating before row actions
  (screenshots 33, 34, 63, 70). Row actions remain 48 dp targets.
- **Onboarding / secret fields:** the recovery-key modal stacks its three actions as full-width buttons on Compact
  (no wrapped Continue button across from the secondary actions). The pending invite code is a one-line masked copy
  field on every width (`YapCopyField`): tapping it or Copy invite puts the full code on the clipboard without
  drawing it or growing the dialog; the QR slot shrinks to fit narrow/zoomed windows and the dialog scrolls.
  Sponsor's Scan QR code action is the QR icon inside the right edge of the masked invite field (tooltip and
  accessibility label, no separate button; screenshots 00-onboarding-*, 21, 21b). Advanced backend editable
  settings put Reset as an inline icon inside the field's right edge with a hover/focus tooltip instead of a text
  link beside Save (screenshot 16). Fresh-data walkthrough: Create a new network + recovery key, Join with a new
  account (QR invite overlay and bottom actions), Add this device to my account, Restore from a recovery key
  (screenshots 31, 32, 58, 59, 60, 62), then owner flow: create space, create text room in space, send message
  with keyboard, space members/invite sheets, quick switcher, Inbox tabs (45–56, 69, 70). The emulator's app data
  was reset for fresh onboarding; the previous test account was replaced (its keyring entries lived in `no_backup`).

**Invite QR compression (later 2026-12-18):** `InviteCodec` keeps the serialized invite bytes untouched (`Invite.encode`/`decode` and core unchanged) and only changes the text carried by the QR/copy field: raw DEFLATE (fixed Huffman, pure Kotlin in `InviteCodec.kt`) then RFC 4648 base32 with a `Y1` prefix. Base32's upper-case + digits alphabet is QR alphanumeric mode (5.5 bits/char), so the compressed text makes a smaller QR than raw base64; legacy base64 codes still decode (fallback in `InviteCodec.decode`, old invites start `AgE`). Measured on a real 633-byte invite: compressed 565 bytes; old base64 844 chars → QR 109×109 modules at 6 px/module; new `Y1…` 906 chars → QR 93×93 modules at 7 px/module in the same 280 dp slot (−15% modules per side, −27% module area). Tested: `InviteCodecTest` (roundtrip, base32 vectors, legacy fallback, malformed), new QR decode/roundtrip test in `InviteQrTest`, and emulator comparison saved at `/tmp/yapyap-mobile-screenshots/qr-compare/before-after-qr.png`.
