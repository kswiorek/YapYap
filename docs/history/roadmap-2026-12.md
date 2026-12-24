# Development Roadmap

## Current State

- **Version**: 0.0.6 (pre-release); 299 commits since 2026-04-21, last commit 2026-11-25
- **Key Features** (working, per `docs/guide.md` §8 and codebase analysis):
    - Tor transport (embedded kmp-tor) and WebRTC data channels with signaling over Tor
    - Router: outbox with retries, store-and-forward relays, ACK/NACK, dedup, pings, peer availability/uptime scoring
    - 1:1 and group E2EE (X3DH + Double Ratchet, per-device fan-out)
    - DAG-based room history, global + room folds, sponsor-QR onboarding/recovery, pull-based sync
    - SQLCipher-encrypted persistence with keyring-held master key; typed key hierarchy
    - Compose Multiplatform desktop GUI (chat, setup, settings, room creation, quick switcher)
    - Friends and DMs (Dec 2026, `docs/modules/friends/friends.md`): one pair-derived `DIRECT` room per account pair, friend
      requests (the GUI holds a declined account's next request back for 30 days), silent blocks, room placement into Main / Message requests / Blocked; the
      synced self room for private settings is future work
    - Architecture enforcement via governance tests (`ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`)
- **Recent Updates** (Nov 2026): envelope redesign — single signed `BinaryEnvelope` for all 5 packet families
  (`docs/modules/envelope-redesign.md`); file-transfer redesign implemented; both file sides reviewed and cleaned up
  (`docs/history/file/cleanup.md` for routing, `docs/history/file/orchestrator-cleanup.md` + `docs/history/file/code-review-report.md` for the
  orchestrator)

## Planned Enhancements (Next 3-6 Months)

### High Priority (owner-selected)

- [ ] **Finalize the file branch** — reviewed end to end (routing: `docs/history/file/cleanup.md`; orchestrator:
  `docs/history/file/orchestrator-cleanup.md` + `docs/history/file/code-review-report.md`, Nov 2026). Remaining: clean the
  `[File cleanup]` TODOs (send-state timing dependency in `DefaultMessagingService`, async-loop questions in
  `OutgoingAttachments`, push-start concurrency cap); add the missing soak test matrix (`docs/modules/file/design.md`
  describes the seals-and-hops model as built)
- [x] **Wire the GUI file-transfer surface** — built on the desktop (Nov 2026): attachment previews with
  download/progress, the lightbox, sending with a tray and drag-and-drop, the Files settings section, and link
  embeds on one Coil image pipeline (`docs/modules/gui/11-files-and-embeds.md`). Android's file actions followed in the
  mobile plan's Phase 7 (Dec 2026); iOS's stay stubs.
- [ ] **Updates and network settings** — built (`docs/modules/updates.md`, U1–U9). Left: the signing key, the first release
  through it, and checks on Windows, arm64 and Discover.
- [ ] **Mobile version** (owner-selected 2026-12-13) — phased in `docs/modules/mobile/plan.md`: Android first (core platform,
  background modes, compact shell, files, voice calls, signed sideload/F-Droid APKs with R8), iOS outlined for later on
  a Mac; mobile video stays future work, and push wake-ups + proper process management are built (`docs/modules/mobile/plan.md`
  item 1: first as P0–P9, then redesigned 2026-12-21 and rebuilt by 2026-12-23; left are the owner's real-phone runs and
  the "join this project" setup in `docs/modules/mobile/push-notifications.md` Phase 6), then the owner-led real-phone session,
  battery and first tagged release. Phase 1 done 2026-12-13: the Android app builds and launches, CI (`android.yml`)
  keeps it building. Phase 2 done 2026-12-13: the core runs on Android (Keystore keyring, SQLCipher for Android, network
  monitor); a desktop and the tablet emulator onboard, message both ways over Tor and send a file. Phase 3 done
  2026-12-13: the node outlives the activity in a foreground service (started again at boot), and messages notify on
  Android and open their room. Phase 4 done 2026-12-13: the background mode is a setting (always on, or periodic sync
  through WorkManager), and phones don't relay for others unless their user opts in; the always-on battery cost is still
  to be measured on a phone (a TODO in the plan). Phase 5 done 2026-12-13: the shell adapts to the window's width class
  (a phone gets a top bar, bottom navigation, a drawer, sheets and system back; a narrow tablet the rail beside one
  pane). Phase 6 done 2026-12-13: touch works (a long-press sheet for a message's actions, 48 dp targets, a send button,
  the emoji picker as a sheet) and the app shrinks above the soft keyboard with the chat kept at its newest message.
  Phase 7 done 2026-12-14: files on Android (the system's picker, viewers and save dialog, other apps' share sheets into
  a room, touch paths for an attachment's actions and a playing video's controls), and a large file over a direct WebRTC
  link between Android and the desktop; QR scanning followed in mobile finish Phases E–F (2026-12-18). Phase 8 done
  2026-12-14: voice calls between Android and the desktop (the phone's echo canceller, the output picked in the call, a
  ringing call notification with Answer and Decline, the call going on with the screen off, in either background mode),
  checked on the emulator; the real-phone call (echo, earpiece, Bluetooth) is left for the owner. Phase 9 done
  2026-12-14: the release build runs R8 (one keep rule of our own, for BouncyCastle's provider), is signed with a key
  from Gradle properties or CI secrets, splits into an APK per ABI plus a universal one with `versionCode` derived from
  the version, and builds reproducibly; `android-release.yml` attaches the signed APKs to a tag's GitHub release (the
  tag supplies the version since master's auto-versioning, 2026-12-18). The release APK passed the onboarding, message,
  file and call checks against the desktop; the emulator soak (network switches, airplane mode, Doze, a killed process,
  a full disk) found WebRTC links that don't recover after a lost offer or a killed process (technical debt below; the
  lost offer fixed in mobile finish Phase A, the killed process in Phase B, 2026-12-14). Finish Phases C–G (2026-12-18)
  completed the small fixes, speaking ring, invite QR + Android QR scanner, self-managed Telecom calls and the
  post-merge cleanup/spaces phone work; `core:connectedAndroidDeviceTest` passed 18/18 and the Compact emulator
  walkthrough was recorded (2026-12-18). Phase H done 2026-12-18: owner set the four release secrets, CI built the
  signed APKs and the app installs fine. What is left is in `docs/modules/mobile/plan.md`: **push notifications + proper process
  management (the redesign is built; its real-phone matrix and the test with two Firebase projects are the owner's)**,
  then the owner-led real-phone session, battery measurement and first tagged release/F-Droid (old
  android-finish/follow-ups docs were consolidated into it).

### Medium Priority (from project analysis; not yet owner-prioritized)

- [x] **Re-enable desktop ProGuard** — done 2026-12-18: the desktop release build runs ProGuard 7.8 with
  `composeApp/proguard-rules.pro` (whyoleg/BouncyCastle, SQLite, java-keyring/dbus, JNA, webrtc-java, JNativeHook,
  composemediaplayer, kmp-tor, Coil/Ktor, jsvg, and the Okio optimizer workaround; signed dependency jars have their
  signatures stripped after shrinking). The jlink runtime is a curated module list instead of every JBR module (no
  JCEF/Chromium, JDK tools or locale data), and foreign OS/arch native resources are trimmed from the app jars; the
  Linux RPM went from ~320 MB to ~86 MB. Android's release build runs R8 since the mobile plan's Phase 9, with the
  BouncyCastle provider rule in `androidApp/proguard-rules.pro`.
- [x] **E2EE key lifecycle** (`docs/modules/e2ee.md`) — signed-prekey rotation and one-time prekeys reserved per peer, merged
  2026-12-02 (replaces the epoch-2 upgrade)
- [ ] **Docs drift fixes** — `docs/modules/e2ee.md` still references old `org.yapyap.backend.*` package paths; README transport
  section is a TODO; README (20–40) vs guide (~10–20) user-count reconciliation (project docs here use 20–40 per owner
  decision)

### Technical Debt

- [ ] **Flaky import-concurrency test** — `prepare_runsAtMostMaxConcurrentImportsAtATime` races two concurrent
  imports of identical contents onto one store path; fix the sources' contents or let `importCopy` treat a lost move
  as another import of the same bytes winning (TODO in the test)
- [x] **`%%` shown literally in GUI strings** — Compose resources' formatter substitutes only `%1$d`/`%1$s`
  placeholders and does not unescape Android-style `%%`, so the banner read "Connecting to Tor… 14%%". Fixed in
  mobile Phase 6: the four values write a single `%`, and `checkComposeStringValues` refuses `%%`
- [x] **`\'` shown literally in GUI strings** — fixed 2026-12-18 (mobile Android finish Phase C): all 50 values
  across `strings.xml`, `strings_copy.xml`, `strings_shell.xml`, `strings_chat.xml` and `strings_spaces.xml` write a
  plain `'`, and `checkComposeStringValues` refuses `\'`
- [x] **Our own speaking ring is lit whenever the microphone sends, on Android** — fixed 2026-12-18 (mobile finish
  Phase D): without a native detector, `CallController` runs `SpeakingDetector` over `levels.self` (the outgoing
  track's level), gated by unmuted-and-transmitting; the device-side judgment stays for Phase I.
- [x] **Half-open WebRTC link after a peer restarts within the grace** — fixed 2026-12-14
  (`docs/modules/mobile/plan.md` Phase B): every signal names its sender's session and the peer session it is
  meant for. An offer for a session the receiver doesn't have, or one it cannot apply, is refused, and the refusal
  fails the offerer's session at once; a first offer from a newer session of the peer's replaces the old session;
  a signal whose session has ended is neither sent nor applied. The restart cases on `yapyap_phone` (app
  reinstalled, process killed, desktop restarted) recover without a restart, in 11 s to 72 s; the slower ones wait
  on Tor, not WebRTC (`docs/modules/webrtc-health.md` §1)
- [x] **A lost WebRTC offer is never answered, and nothing gives up on it** — fixed 2026-12-14
  (`docs/modules/mobile/plan.md` Phase A): a session whose offer has no answer within
  `WebRtcBackendConfig.answerTimeout` (40 s, from measured answer times) fails, so the next open starts afresh. The
  mobile plan's Phase 9 soak cases now recover without a restart: airplane mode in 25 s, a desktop start in 63 s,
  a Wi-Fi → cellular switch once Tor carries signals both ways again (`docs/modules/webrtc-health.md` §1)
- [ ] **A Tor send waiting on a dial ignores the peer's new stream** — a send to a peer with no Tor link dials it
  and waits out `TorBackendConfig.sessionDialBudget` (60 s), even after a stream the peer dialed has been adopted
  as the link meanwhile. WebRTC signals leave one at a time (`WebRtcSignaler`), so the rest queue behind it: after
  the phone's process was killed, the desktop's answer waited 53 s and the direct link took 72 s. A waiting send
  should take a session link that appears while it waits (`docs/modules/mobile/plan.md` Phase B soak).
  Backlogged by the owner 2026-12-14
- [ ] **Our Tor stream to a peer whose process died stays its session link** — Tor does not always close our stream
  to a peer that restarted, and `DefaultTorTransport.sessionLinkLocked` prefers the stream dialed by the lower
  onion over the peer's new one, so sends go into the dead stream until `TorBackendConfig.sessionResponseTimeout`
  (20 s) passes with no answer. After an app reinstall the desktop's WebRTC answer and a message's retry were lost
  there, 66 s to the message (`docs/modules/mobile/plan.md` Phase B soak). Backlogged by the owner 2026-12-14
- [ ] **A stale onion descriptor after a peer re-publishes** — after a peer's network switch our Tor kept its old
  descriptor, and every dial ran out its 60 s budget until it fetched a new one, 5 minutes later
  (`docs/modules/mobile/plan.md` Phase A soak). After a reinstall, the desktop's dials to the phone ran out three
  times in a row (Phase B soak; the phone's own self-dial probe timed out too, so its re-publication may be part of
  it). The router's `refreshOnionLookups` follows only a "not found" (SOCKS code 4), not a dial that runs out its
  budget; one fix is to refresh the lookups for an online peer whose dials run out too. Backlogged by the owner
  2026-12-14
- [ ] **ArchitectureTest `knownDebt` list** — only-shrinks by design; keep shrinking it
- [ ] **Dangling items** — WebRTC health is done (session repair and reachability,
  `docs/modules/webrtc-health.md`); the legacy `spaces` table is gone (spaces are control rooms, `docs/modules/spaces/`)

## Future Considerations

- **AV/media on mobile**: Android has voice (mobile plan Phase 8) and a self-managed Telecom account
  (mobile finish Phase G); video and screen share on Android, and iOS media (CallKit, `AVAudioSession`) are later
  work (`docs/modules/av`, `docs/modules/mobile/plan.md`)
- **Remaining hardening** (early-plan Sprint 7 flavor): watchdog restart (still a TODO in `VaultGraph`), clearnet
  fallback
- **Scalability**: the design assumes a small network (20–40 peers); larger networks are explicitly out of scope

---
**Roadmap provenance**: `docs/history/early-planning/sprints.mmd` (Sprints 0–7) is the early-planning roadmap — historical, and it diverges
from what was actually built (group E2EE is per-device ratchet fan-out, not Megolm-style sender keys; routing is
Tor-default, not WebRTC-first). Treat it as history; the current state of play comes from `docs/guide.md` §8 "Feature
status" plus git history.

*Assessment based on project analysis performed 2026-11-25*
