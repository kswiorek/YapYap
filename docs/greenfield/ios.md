# iOS

**Status: v1 designed and approved 2026-12-25, being built on the `ios` branch. Notifications through Bark are in
[`bark.md`](bark.md).**

The core and the app on iPhones. The platform interfaces exist, as Android uses them; what is new is how a node lives on
a system that does not let it keep running in the background.

## Scope

v1 is an iPhone that joins a network (by QR too), exchanges messages with the other devices over Tor and WebRTC, and
sends, receives, opens and saves files. It notifies locally while its node runs.

Not in v1: calls (`AVAudioSession`, CallKit), video, screen share, an App Store release, installable builds from CI.

## Decisions

| # | Decision | Why |
|---|---|---|
| 1 | Signed with a free Apple ID (Personal Team) | The owner's choice. A profile lasts 7 days, then the app is installed again from Xcode over the old one, which keeps its data. No APNs, no time-sensitive notifications, no associated domains |
| 2 | Messages and files first, calls later | The owner's choice |
| 3 | The node runs while the app is on screen | iOS suspends an app off screen, and its sockets die. There is no always-on mode, and the GUI offers no choice of one |
| 4 | Tor runs inside the process (kmp-tor's `noexec` loader) | iOS starts no child processes |
| 5 | SQLCipher replaces the system's SQLite, and opening fails without it | Plain SQLite ignores `PRAGMA key` without an error, so the database would be left unencrypted unnoticed |
| 6 | One database connection | `DatabaseInitializer` opens its transaction and checks foreign keys as separate statements. The native driver's own second connection for reads would not see the migration it checks |
| 7 | Native libraries come through Swift packages and an xcframework, without CocoaPods | Fewer tools to install |

## What each platform interface becomes

`IosPlatform` implements `wiring/Platform.kt`, as `AndroidPlatform` does. The device type is `APPLE`, whose defaults
(no relaying, no push forwarding) are in `runtimeDefaultsFor` already.

| Interface | On iOS |
|---|---|
| `KeyringSessionFactory` | Keychain generic passwords, readable after the first unlock and never leaving the device |
| `DriverFactory` | SQLCipher under SQLDelight's native driver, the master key's hex as passphrase like the other platforms, WAL, one connection |
| `FileAccess` | POSIX calls, with the semantics of `NioFileAccess` |
| `NetworkMonitor` | `PollingNetworkMonitor` over `getifaddrs`, with a clock that counts sleep, so a suspension shows as `WOKE` |
| `AppLogger` | `FileAppLogger`, as on the other platforms, with the system log as its console |
| `MediaNative` | Ktor's iOS engine for data channels only; it lists no devices and opens no media |
| `ConfigFileWatcher` | None: nobody edits the settings file by hand on a phone |
| `torFetcher` | The system's HTTP client through Tor's SOCKS port. When it cannot, the fetch fails; it never connects outside Tor |

## Lifecycle

- The process owns one `YapSession`; the view controller only renders it.
- **On screen:** the node starts if it is stopped.
- **Off screen:** a background task gives the outbox a short time to finish, then the node stops cleanly. iOS sets the
  limit, about 30 seconds; when it runs out first, the app ends the task at once.
- **Background refresh:** iOS may run a short sync now and then, when it likes. Tor's bootstrap can use up that time, so
  nothing relies on it. Messages wait in the senders' outboxes and relays and arrive when the app opens.
- iOS allows one Tor per process. The node stops and starts within the same process, so a restart of Tor there is part of
  what has to be tested.
- **Joining:** copying the invite code to another app takes YapYap off screen, which stops the newcomer's node. A sponsor
  who dials it then waits a minute for that dial to fail, so the newcomer should come straight back. The app does not say
  so yet.

## Building and signing

- **WebRTC and SQLCipher:** prebuilt frameworks, pinned with their checksums in the local Swift package
  `iosApp/NativeFrameworks`. WebRTC is exactly the version Ktor's WebRTC client is built against; its own package
  (`webrtc-sdk/Specs`) has a manifest that Xcode refuses at that version, which is why ours exists.
- **No `-lsqlite3`:** no target may link the system's SQLite, not by a linker option, and not by SQLDelight's
  `linkSqlite`, which is on by default.
- **Tor:** Gradle plugin `io.matthewnelson.kmp.tor.resource-frameworks` makes `LibTor.xcframework`. The app embeds and signs
  it but does not link it. Xcode looks for it before Gradle runs, so a fresh clone runs `./gradlew help` once first.
- **Release:** built without Kotlin/Native's whole-program analyses (`composeApp/build.gradle.kts`), which ran out of
  memory at 6 GB. Without them it still took 25 minutes on an Intel Mac with 16 GB, so work goes on in Debug.
- **CI:** `ios.yml` checks each pull request and push to `master`: it builds the app in Debug without signing it, so the
  result installs on no phone, and runs the core's tests on the simulator (`:core:iosSimulatorArm64Test`).
- **Icon:** Android's launcher icon as one opaque square. iOS rounds the corners itself and paints transparent ones black.
- **Version:** the build phase "Set Version" writes `appVersion` from `gradle.properties` into the app.
- **Extensions:** the broadcast and the share extension are targets of their own with their own app ids, and meet the app
  in one app group. A free Apple ID gets ten new app ids a week.
- **Team id:** in `iosApp/Configuration/Local.xcconfig`, which is not committed.
- **Intel Macs:** the video player library has no build for the Intel simulator, so the app runs on a phone only there.
  `:core` has the `iosX64` target for its tests. Compose 1.11 drops that target, and Kotlin 2.5 drops Intel Macs as a host.

## Security

- Keys are in the Keychain only and do not leave the device. The data directory is excluded from backups, since a restored
  database could not be opened without them.
- The Keychain outlives the app: deleting YapYap leaves its entries. A new install must start clean next to old ones.
- Tor's clearnet fetches fail rather than fall back to a direct connection.

## Build order

A box is ticked when its result was seen, not when its code was written.

- [x] **1 Build:** the native libraries are linked and the framework builds for a phone.
- [ ] **2 Core:** every interface above, with tests.
- [ ] **3 GUI:** session and lifecycle, notifications, files, QR scanning.
- [ ] **4 iPhone:** the matrix below.

### On a real phone

- [x] The database file does not start with `SQLite format 3`, in Debug and in Release
- [ ] Joining a network by QR
- [ ] Messages both ways over Tor, and over WebRTC
- [ ] A file both ways, opened and saved
- [x] A GIF link plays in the message
- [ ] An attached GIF plays in the message
- [ ] Off screen and back, twice: Tor starts again
- [ ] Wi-Fi to cellular and back
- [x] The app closed and opened again
- [ ] The app deleted and installed again
- [ ] A photo, a file and a link shared into YapYap from other apps
- [ ] Paste by a long press, text and a picture

## Notifications through Bark

Designed and tracked in [`bark.md`](bark.md).
