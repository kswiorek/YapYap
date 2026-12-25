# Project Vision

## Overview

YapYap is a decentralized, serverless messaging app for small trusted networks of 20–40 people: every device runs the
same Kotlin core, text and small files travel over Tor with store-and-forward relays, WebRTC adds low-latency chat and
large file transfers, and all communication — including group chats — is end-to-end encrypted.

## Current State

- **Status**: active development since 2026-04-21; releases are the `v*` tags
- **Users**: none yet — pre-release; designed for a personal/small trusted network, with optional headless relay nodes
  (e.g. Raspberry Pis) anchoring availability
- **Tech Stack**: Kotlin 2.3.20 (KMP) core + Compose Multiplatform 1.10.3 GUI; SQLDelight/SQLCipher persistence;
  embedded Tor + WebRTC transports; X3DH + Double Ratchet E2EE
- **Platform reality**: desktop JVM works end-to-end; the core runs on Android (onboarding, messages and files
  with a desktop over Tor), in the background woken by push (FCM through a network's own gateway, or UnifiedPush;
  built, not yet measured on a real phone), syncing periodically, or always on (a foreground service), as the user picks, with message notifications, the shell fits a phone and works by touch, and files go through the
  system's picker, viewers, save dialog and share sheet, and voice calls work with the desktop (no video on mobile
  yet); a version tag builds signed, R8-minified APKs for sideloading (GitHub releases); iOS
  has messages and files, being tried on a phone (`docs/greenfield/ios.md`); friends, DMs and silent blocks with room placement (`docs/modules/friends/friends.md`)

## Purpose

Serverless, metadata-conscious communication for a small trusted network. The design premise (see `README.md`):

- No servers: every peer runs the same core; a few headless relay peers (chosen by uptime score) store-and-forward
  messages so offline peers still receive them; relayed messages prune after ~2 days or a user-set size limit.
- Two-tier identity: accounts own devices, all identities are known to every peer via a global event room; sponsors
  onboard newcomers by scanning a QR code — no server accounts, no phone numbers.
- All traffic is end-to-end encrypted (X3DH + Double Ratchet, per-device fan-out for groups), hop-signed, and travels
  over Tor by default; WebRTC (signaled over Tor) is the low-latency / large-file path.
- Message history is a per-room DAG; delivery is effectively-once via a pull path (frontier-advertising pings + sync
  requests) with the push outbox as a latency optimization.

The rules of the code — layering, data ownership, delivery contract, writing-new-code checklist — live in
`docs/guide.md`, and are enforced by governance tests, not just prose.

## Goals

Kept in the GitHub issues, labelled `greenfield` (features to design) and `brownfield` (work that fits what exists).

## Evolution

- `docs/history/early-planning/sprints.mmd` is the **early-planning roadmap** (kanban, Sprints 0–7: storage/crypto primitives → router MVP + 1:
  1 E2EE → sync + DAG → boot recovery → RBAC/ban → large files + group keys → WebRTC resilience/AV → hardening/release).
  It reflects intent at planning time, not current state: Megolm-style group sender keys were never built (a per-device
  double-ratchet fan-out was), and routing became Tor-default rather than WebRTC-first.
- The wire protocol was consolidated in Nov 2026 into a single signed `BinaryEnvelope` covering all 5 packet families
  (MESSAGE/SIGNAL/FILE/SYSTEM/BOOTSTRAP) — see `docs/modules/envelope-redesign.md`.
- **Code-review standing**: the whole core was strictly reviewed and is the exemplar to follow, both file branches
  included (November 2026). The reviews are in `docs/history/`.
