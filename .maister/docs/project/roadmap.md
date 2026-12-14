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
    - Architecture enforcement via governance tests (`ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`)
- **Recent Updates** (Nov 2026): envelope redesign — single signed `BinaryEnvelope` for all 5 packet families
  (`docs/envelope-redesign.md`); file-transfer redesign implemented; both file sides reviewed and cleaned up
  (`docs/file/cleanup.md` for routing, `docs/file/orchestrator-cleanup.md` + `docs/file/code-review-report.md` for the
  orchestrator)

## Planned Enhancements (Next 3-6 Months)

### High Priority (owner-selected)

- [ ] **Finalize the file branch** — reviewed end to end (routing: `docs/file/cleanup.md`; orchestrator:
  `docs/file/orchestrator-cleanup.md` + `docs/file/code-review-report.md`, Nov 2026). Remaining: clean the
  `[File cleanup]` TODOs (send-state timing dependency in `DefaultMessagingService`, async-loop questions in
  `OutgoingAttachments`, push-start concurrency cap); add the missing soak test matrix (`docs/file/design.md`
  describes the seals-and-hops model as built)
- [x] **Wire the GUI file-transfer surface** — built on the desktop (Nov 2026): attachment previews with
  download/progress, the lightbox, sending with a tray and drag-and-drop, the Files settings section, and link
  embeds on one Coil image pipeline (`docs/gui/11-files-and-embeds.md`). Android's file actions followed in the
  mobile plan's Phase 7 (Dec 2026); iOS's stay stubs.
- [ ] **Mobile version** (owner-selected 2026-12-13) — phased in `docs/mobile/plan.md`: Android first (core
  platform, always-on or periodic background mode, compact shell, files, voice calls, signed sideload/F-Droid
  APKs with R8), iOS outlined for later on a Mac; push wake-ups and mobile video stay future work. Phase 1 done
  2026-12-13: the Android app builds and launches, CI (`android.yml`) keeps it building. Phase 2 done 2026-12-13:
  the core runs on Android (Keystore keyring, SQLCipher for Android, network monitor); a desktop and the tablet
  emulator onboard, message both ways over Tor and send a file. Phase 3 done 2026-12-13: the node outlives the
  activity in a foreground service (started again at boot), and messages notify on Android and open their room.
  Phase 4 done 2026-12-13: the background mode is a setting (always on, or periodic sync through WorkManager), and
  phones don't relay for others unless their user opts in; the always-on battery cost is still to be measured on a
  phone (a TODO in the plan). Phase 5 done 2026-12-13: the shell adapts to the window's width class (a phone gets a
  top bar, bottom navigation, a drawer, sheets and system back; a narrow tablet the rail beside one pane). Phase 6
  done 2026-12-13: touch works (a long-press sheet for a message's actions, 48 dp targets, a send button, the emoji
  picker as a sheet) and the app shrinks above the soft keyboard with the chat kept at its newest message. Phase 7
  done 2026-12-14: files on Android (the system's picker, viewers and save dialog, other apps' share sheets into a
  room, touch paths for an attachment's actions and a playing video's controls), and a large file over a direct
  WebRTC link between Android and the desktop; QR scanning deferred until invites show a QR. Phase 8 done
  2026-12-14: voice calls between Android and the desktop (the phone's echo canceller, the output picked in the
  call, a ringing call notification with Answer and Decline, the call going on with the screen off, in either
  background mode), checked on the emulator; the real-phone call (echo, earpiece, Bluetooth) is left for the owner.
  Phase 9 done 2026-12-14: the release build runs R8 (one keep rule of our own, for BouncyCastle's provider), is
  signed with a key from Gradle properties or CI secrets, splits into an APK per ABI plus a universal one with
  `versionCode` derived from `appVersion`, and builds reproducibly; `android-release.yml` attaches the signed APKs to a
  tag's GitHub release. The release APK passed the onboarding, message, file and call checks against the desktop;
  the emulator soak (network switches, airplane mode, Doze, a killed process, a full disk) found WebRTC links that
  don't recover after a lost offer or a killed process (technical debt below); a CI run with the real key, the
  soak on a real phone and the battery measurement are left for the owner. What is left is planned in
  `docs/mobile/android-finish.md` (2026-12-14, phases A–K: the WebRTC gaps, small fixes, QR invites, optional
  Telecom, the real-phone session, the battery, the first release)

### Medium Priority (from project analysis; not yet owner-prioritized)

- [ ] **Re-enable desktop ProGuard** — disabled for the desktop release build (documented reflection issues in
  `composeApp/build.gradle.kts`); Android's release build runs R8 since the mobile plan's Phase 9, with the
  BouncyCastle provider rule in `androidApp/proguard-rules.pro` (the desktop will need it too)
- [x] **E2EE key lifecycle** (`docs/e2ee.md`) — signed-prekey rotation and one-time prekeys reserved per peer, merged
  2026-12-02 (replaces the epoch-2 upgrade)
- [ ] **Docs drift fixes** — `docs/e2ee.md` still references old `org.yapyap.backend.*` package paths; README transport
  section is a TODO; README (20–40) vs guide (~10–20) user-count reconciliation (project docs here use 20–40 per owner
  decision)

### Technical Debt

- [ ] **Flaky import-concurrency test** — `prepare_runsAtMostMaxConcurrentImportsAtATime` races two concurrent
  imports of identical contents onto one store path; fix the sources' contents or let `importCopy` treat a lost move
  as another import of the same bytes winning (TODO in the test)
- [x] **`%%` shown literally in GUI strings** — Compose resources' formatter substitutes only `%1$d`/`%1$s`
  placeholders and does not unescape Android-style `%%`, so the banner read "Connecting to Tor… 14%%". Fixed in
  mobile Phase 6: the four values write a single `%`, and `checkComposeStringValues` refuses `%%`
- [ ] **`\'` shown literally in GUI strings** — like `%%` above, Compose resources show Android's escaped apostrophe
  as is, so 31 values read "Couldn\'t …" and the like (`strings.xml`, `strings_copy.xml`, `strings_shell.xml`,
  `strings_chat.xml`). Write a plain `'` in each and let `checkComposeStringValues` refuse `\'`, as the resources
  standard says. Found in the mobile plan's Phase 8 checks (its new toast showed the backslash); backlogged by the
  owner 2026-12-14
- [ ] **Our own speaking ring is lit whenever the microphone sends, on Android** — `AudioLevels.selfSpeaking` is
  "the microphone is switched on to send", which the voice detector keeps to speech on the desktop; Android has no
  detector (`MediaNative.voiceActivity` is null), so the ring stays lit while unmuted. Light it from the microphone's
  level instead where there is no detector, after judging it on a real phone (mobile plan Phase 8). Backlogged by the
  owner 2026-12-14
- [ ] **Half-open WebRTC link after a peer restarts within the grace** — the restarted peer answers the other
  side's ICE-restart offer as a new session, so the other side keeps writing into a link that is not there (seven
  minutes in the mobile plan's Phase 7 checks; in Phase 8's, a second shape left both sides without a link for the
  nine minutes watched). The fix changes the signal: an offer names the session it
  renegotiates, or an answer from a changed DTLS identity counts as a new peer (`docs/webrtc-health.md` §1, "Open
  gap"). Backlogged by the owner 2026-12-14. The mobile plan's Phase 9 soak hit it again when Android killed the
  app's process
- [ ] **A lost WebRTC offer is never answered, and nothing gives up on it** — a signal goes over Tor once, and a
  session whose offer was lost stays NEGOTIATING: the keeper's later opens do nothing, and in a glare the side
  waiting on it ignores the peer's offers. In the mobile plan's Phase 9 soak a Wi-Fi → cellular switch held a
  message for 22 minutes, airplane mode held a large file for 25, and a desktop start lost its first offer; each
  lasted until a node restarted. Proposed fix: the backend fails a session whose offer has no answer within a
  timeout, so the next open starts afresh (`docs/webrtc-health.md` §1). Backlogged by the owner 2026-12-14
- [ ] **ArchitectureTest `knownDebt` list** — only-shrinks by design; keep shrinking it
- [ ] **Dangling items** — unused `spaces` table; WebRTC health is done (session repair and reachability,
  `docs/webrtc-health.md`) but for the restart and lost-offer gaps above

## Future Considerations

- **AV/media on mobile**: Android has voice (mobile plan Phase 8); video and screen share on Android, Telecom's
  `ConnectionService`, and iOS media (CallKit, `AVAudioSession`) are later work (`docs/av`, `docs/mobile/plan.md`)
- **Remaining hardening** (early-plan Sprint 7 flavor): watchdog restart (still a TODO in `VaultGraph`), clearnet
  fallback
- **Scalability**: the design assumes a small network (20–40 peers); larger networks are explicitly out of scope

---
**Roadmap provenance**: `docs/sprints.mmd` (Sprints 0–7) is the early-planning roadmap — historical, and it diverges
from what was actually built (group E2EE is per-device ratchet fan-out, not Megolm-style sender keys; routing is
Tor-default, not WebRTC-first). Treat it as history; the current state of play comes from `docs/guide.md` §8 "Feature
status" plus git history.

*Assessment based on project analysis performed 2026-11-25*
