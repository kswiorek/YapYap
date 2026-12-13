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
  embeds on one Coil image pipeline (`docs/gui/11-files-and-embeds.md`). Mobile file actions stay stubs.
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
  picker as a sheet) and the app shrinks above the soft keyboard with the chat kept at its newest message

### Medium Priority (from project analysis; not yet owner-prioritized)

- [ ] **Re-enable desktop ProGuard** — disabled for the desktop release build (documented reflection issues in
  `composeApp/build.gradle.kts`); Android R8 is part of the mobile plan's Phase 9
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
- [ ] **ArchitectureTest `knownDebt` list** — only-shrinks by design; keep shrinking it
- [ ] **Dangling items** — unused `spaces` table; WebRTC health is done (session repair and reachability,
  `docs/webrtc-health.md`)

## Future Considerations

- **AV/media**: the WebRTC backend carries data channels only (the old AV call stub is deleted); AV is designed in
  `docs/av`, media tracks do not exist yet
- **Remaining hardening** (early-plan Sprint 7 flavor): watchdog restart (still a TODO in `VaultGraph`), clearnet
  fallback
- **Scalability**: the design assumes a small network (20–40 peers); larger networks are explicitly out of scope

---
**Roadmap provenance**: `docs/sprints.mmd` (Sprints 0–7) is the early-planning roadmap — historical, and it diverges
from what was actually built (group E2EE is per-device ratchet fan-out, not Megolm-style sender keys; routing is
Tor-default, not WebRTC-first). Treat it as history; the current state of play comes from `docs/guide.md` §8 "Feature
status" plus git history.

*Assessment based on project analysis performed 2026-11-25*
