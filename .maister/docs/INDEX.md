<!-- Maintained by maister — edit the source documents, not this file. -->
# Documentation Index

**IMPORTANT**: Read this file at the beginning of any development task to understand available documentation and
standards.

## Quick Reference

### Project Documentation

Project-level documentation covering vision, goals, architecture, and technology choices.

### Technical Standards

Coding standards, conventions, and best practices organized by domain.

---

## Project Documentation

Located in `.maister/docs/project/`

Generated from project analysis on 2026-11-25 (maister-init Phase 6), updated 2026-11-30. These four documents
describe YapYap as it actually is; read the ones relevant to your task. The file-transfer implementation is reviewed
end to end: the routing side in `docs/file/cleanup.md` and the orchestrator side (`orchestrator/file/`) in
`docs/file/orchestrator-cleanup.md` with its follow-up review in `docs/file/code-review-report.md` (November 2026).
The GUI file-transfer surface and link embeds are built on the desktop (`docs/gui/11-files-and-embeds.md`).
WebRTC health (session repair, reachability probe, flap backoff) is described in `docs/webrtc-health.md`.
The mobile version (Android first, iOS outlined) is maintained in the single document `docs/mobile/plan.md`: current
state, decisions, ground rules, completed outcomes, the emulator verification log and what is left. Priority 1 is push
notifications and proper process management: built, reviewed, redesigned 2026-12-21 and rebuilt; the design,
its phases and the owner's tests left are in `docs/mobile/push-notifications.md`; then owner-led real-phone
session, battery measurement and the first tagged release/F-Droid. Phase H (release key, GitHub secrets, signed CI
build/install) is done (2026-12-18) and master's tag-driven release versioning is merged. The former
`android-finish.md`, `follow-ups.md` and `pragmatic-review.md` were merged into it and removed on 2026-12-18.

### Vision (`project/vision.md`)

YapYap's mission and design premises: a decentralized, serverless messenger for small trusted networks (20–40 people) —
every device runs the same Kotlin core, all traffic is E2EE (X3DH + Double Ratchet) over Tor with store-and-forward
relays, and WebRTC (signaled over Tor) is the low-latency / large-file path. Covers current state (pre-release v0.0.6;
desktop works end-to-end; the core runs on Android with a push, periodic or always-on background mode, notifications and
a shell that fits a phone and works by touch, files through the system's picker, viewers and share sheet, voice
calls with the desktop, and signed R8-minified APKs from a version tag; no video on mobile yet, iOS only compiles),
owner-selected goals (finalize the file branch — remaining `[File cleanup]` TODOs and the soak matrix; wire the GUI
file-transfer surface), and project evolution.

### Roadmap (`project/roadmap.md`)

Where the project stands and what's next: working features (Tor/WebRTC transports, router with outbox/relays/ACK/sync,
1:1 and group E2EE, DAG-based history, sponsor-QR onboarding, SQLCipher persistence, Compose GUI); owner-selected high
priorities (file-transfer review done on both sides — see the roadmap; wire the GUI file-transfer surface; the mobile
version, maintained in `docs/mobile/plan.md`: Phases 1–9 and finish A–G done; Phase H release secrets/CI signed
build/install done; push/process redesign built, then owner real-phone/battery/tagged-release
checks); medium priorities (E2EE backlog, docs drift fixes; desktop release ProGuard done 2026-12-18);
technical debt (the WebRTC lost-offer and restart gaps fixed in finish Phases A and B; three Tor gaps after a peer
restarts or re-publishes, found in their soaks); future considerations (AV/media, hardening).

### Tech Stack (`project/tech-stack.md`)

Full technology choices with versions and rationale: Kotlin 2.3.20 (KMP) + Compose Multiplatform 1.10.3 GUI; kmp-tor
2.6.0 (embedded Tor), ktor-client-webrtc 3.6.2 (webrtc-java 1.0.2 on the JVM), cryptography 0.6.0 (X3DH + Double
Ratchet); SQLDelight 2.3.2 over SQLCipher
with a keyring-held master key; Gradle 9.9.4 (daemon on the JetBrains Runtime 25) with a single version catalog;
AGP 9.1.0 (held back for IntelliJ's sync) with the Android app in its own `androidApp` module (R8, signing from Gradle
properties, ABI splits;
`android-release.yml` on a tag); governance tests as build gates; deliberately framework-light core.

### Architecture (`project/architecture.md`)

System architecture: layered like a small network stack (GUI → Orchestrator → Router → Transports → Protocol) with
strict vocabulary separation enforced by governance tests (`ArchitectureTest`, `PublicApiSurfaceTest`,
`GuiApiBoundaryTest`); per-layer component map (orchestrator services/DAG engine, router carriers, two-phase wiring);
send/receive data flow with pull-based effectively-once delivery; external integrations (Tor, WebRTC, OS keyring,
SQLCipher).

---

## Technical Standards

The project-specific standards below derive from YapYap's own documentation (docs/guide.md is the rules-of-the-code),
its code patterns, and its build configuration. Each file carries per-standard provenance (`Sources:` and `Evidence:`
lines) citing the authoritative in-repo documents.

### Architecture Standards

Located in `.maister/docs/standards/architecture/`

Structure, dependency, ownership and assembly rules for the core — the largest and most binding rule set, from
docs/guide.md §2–§5 and the §9 checklist. Every module (including the GUI-facing boundary) must obey them.

#### Layering (`standards/architecture/layering.md`)

Layer vocabulary separation (orchestrator speaks accounts/rooms/payloads, router speaks devices/envelopes/retries,
transports move bytes), orchestrator never addresses devices, router treats payloads as opaque, transport types stop at
the router, router as lifecycle plus one service per concern, per-room/per-account fan-out split, protocol as the bottom
of the graph with hand-written codecs (kotlinx.serialization for config only).

#### Dependencies (`standards/architecture/dependencies.md`)

The layer dependency table (import rules), config/persistence never import a layer back, lower layers declare their own
ports (never import upper-layer types), exceptions cross a layer boundary only as the receiving layer's vocabulary,
ArchitectureTest enforcement with a debt list that only shrinks.

#### Data Ownership (`standards/architecture/data-ownership.md`)

Every table has exactly one owning layer, folds are the only writers of chain-derived state (services publish events),
router reachability data never enters the identity model, the full IdentityStore is held only by the composition root,
generated SQLDelight queries stay in their owner's package; the ownership excerpt lists the crypto tables
(crypto_session_generations, peer_one_time_prekeys) and the orchestrator's message_fts.

#### Data Types (`standards/architecture/data-types.md`)

Keys, ids and entities are typed with fail-fast `require()` validation (never raw bytes/strings), secrets and
capabilities (private and seal keys, push tokens, WebPush endpoints) are never printed (`toString`, log fields,
exception messages), time values are `Instant`/`Duration` (bare millisecond/second numbers only at the wire and storage
columns), keyring entries are KeySlots with stable names, one entity per table named for what it is, generated
SQLDelight classes never leave their store.

#### Composition Root (`standards/architecture/composition-root.md`)

Two-phase Vault/Node composition built fresh every start, orchestrator never constructs (wiring implements its lifecycle
ports), components subscribe to their own inputs (wiring has no launch/collect), constructor injection only (no service
locators, no lateinit), routing is its own composition root below wiring.

#### Config and Limits (`standards/architecture/config-and-limits.md`)

Each layer defines its own config type next to its code, size limits are chained by the composition root from the
transport limits, content-lifetime config invariants (content lifetime < supersededSessionRetention) are checked at
wiring, four kinds of number (protocol constants change only with the format; derived sizes chained from transport
limits, never configured or checked after the fact; network values as FieldSource.NETWORK fields (the network's policy overrides the user, otherwise the user's settings file; read-only in the app;
docs/updates.md), receiver-enforced; local mechanics as plain RouterConfig fields outside the settings FIELDS — never invent a value; an invented value is
a config field, not a constant), per-device-type defaults picked only in wiring/runtimeDefaultsFor (no layer branches on the platform for a config value).

#### API Surface (`standards/architecture/api-surface.md`)

Explicit API mode for :core — explicitApi () plus the PublicApiSurfaceTest two-tier whitelist (GUI API and
shared-internal vocabulary); internal by default, unlisted public types fail the build.

### Protocol Standards

Located in `.maister/docs/standards/protocol/`

The wire-and-delivery contract from docs/guide.md §6, docs/envelope-redesign.md (design of record, 2026-11-24) and
docs/e2ee.md. The orchestrator and routing layers must honor these rules together.

#### Delivery (`standards/protocol/delivery.md`)

Effectively-once delivery rests on the pull path, sync split (orchestrator owns what, router owns asking), outbox
outcomes reported once by tag, only push-path ACKs reported per account, relay backup is a message mechanism only,
two-valued protection verdicts (PERMANENT/DEFER), silent DEFER (never NACK a DEFER), ACK means processed, hop signature
before dedup, no inbound hold queue, NACK semantics as a pure function of reason, outbox sends never open connections
(fire-and-forget SYSTEM packets — ping, log-off — may let Tor dial; typing, call presence and own-device state go only
over an open link),
hop-level dedup keyed by (source, packetId).

#### Envelope (`standards/protocol/envelope.md`)

One BinaryEnvelope v2 for every packet family, every hop signs (content copied verbatim, never re-signed), contentId =
SHA-256 (content) derived off-wire, expiry is the content's and never extended, relay admission only from the origin
(one hop, ever), ratchet Replay ACKed as a duplicate, honest observability profiles, a value on the wire has a
reader that acts on it (detail nothing reacts to stays local), plain pre-fleet schema/wire changes.

#### Files (`standards/protocol/files.md`)

File grains (fileId orchestrator, sealId/transferId routing), one seal per (file, target device) with fresh seals on
serve, seal key never leaves routing and protection, chunk AEAD binds the byte range, relays forward only whole
transfers, HANDED_OFF/DELIVERED completion, incoming seal row written at open, seal registry owns seals, fileId stays
off the wire — per envelope-redesign.md (both file sides reviewed: docs/file/cleanup.md for routing,
docs/file/orchestrator-cleanup.md + docs/file/code-review-report.md for the orchestrator).

#### E2EE (`standards/protocol/e2ee.md`)

One session lane per peer (3-DH first contact, 4-DH once the peer's reserved one-time prekey is held; no epochs or
in-band upgrade), YapYap-specific HKDF labels, Signal-aligned ratchet bootstrap, ratchet header authenticated via AEAD
AAD, canonical session invariant with sessionGeneration and the crypto_session_generations initiator high-water mark,
handshake re-attach until reply, wire metadata cross-validation (UnknownSignedPreKey/UnknownOneTimePreKey are PERMANENT),
signed-prekey rotation via SetSignedPreKey (PENDING/ACTIVE/RETIRED, one ACTIVE per device), one-time prekeys reserved
per peer device (one_time_prekeys.reserved_for, peer_one_time_prekeys offers), banned peers' sessions forgotten by crypto
maintenance, device-id tie-break for simultaneous init, transactional ratchet decrypt, decode bounds as protocol
constants, immutable device identity, cleartext outerHandshake as a conscious choice.

### Global Standards

Located in `.maister/docs/standards/global/`

These standards apply across the entire codebase, regardless of frontend/backend context.

#### Error Handling (`standards/global/error-handling.md`)

Clear user-facing messages, fail fast, typed exceptions, centralized handling, graceful degradation, retry with backoff,
resource cleanup. Project application: two-valued typed verdicts (PERMANENT/DEFER) at boundaries, lower-layer exceptions
translated into the receiving layer's vocabulary.

#### Validation (`standards/global/validation.md`)

Server-side validation always, client-side validation for feedback, validate early, specific error messages, allowlists
over blocklists, type and format checks, input sanitization, business rules, consistent enforcement. Project
application: fail-fast typed ids with require (), wire decode bounds as protocol constants.

#### Conventions (`standards/global/conventions.md`)

Predictable project structure, up-to-date documentation, clean version control, environment variables, minimal
dependencies, consistent reviews, testing standards, feature flags, changelog updates, build only what's needed.

#### Commit Messages (`standards/global/commits.md`)

Read before committing. A release's text lists commit subjects, so a subject is one line, `<area>: <what is different
now>`, written for a user of the app; `docs:`, `test:`, `tests:`, `testnet:`, `ci:` and `pages:` (and merge commits) are
left out of it and are only for work no user notices.

#### Coding Style (`standards/global/coding-style.md`)

Naming consistency, automatic formatting, descriptive names, focused functions, uniform indentation, no dead code, no
backward compatibility unless required, DRY, no star imports in Kotlin (explicit per-key imports; enforced via
.editorconfig), no extension functions/properties on types we control (members or plain functions instead;
extensions only on stdlib/Compose/third-party types), stores named for their type / live components for their concern
(same port, same field name; names
state their axis — Large/Small, Push/Pull, no "fetch").

#### Commenting (`standards/global/commenting.md`)

Let code speak for itself, comment sparingly and only for non-obvious logic, no change-history comments, KDoc on types
and contracts explaining semantics and failure modes.

#### Minimal Implementation (`standards/global/minimal-implementation.md`)

Build what you need, clear purpose, delete exploration artifacts, no future stubs, no speculative abstractions, review
before commit, unused code is debt.

#### Documentation (`standards/global/documentation.md`)

guide.md is the rules-of-the-code (code/doc disagreement is a bug), same-change rule for doc updates,
envelope-redesign.md as design of record for envelope + file topics (docs/file/ provisional), check the §8 not-done list
before assuming a surface exists, AI assistants ground in .maister docs and run maister workflows via the skill tool.

#### Design Constraints (`standards/global/design-constraints.md`)

Correctness, resilience and maintainability win over scale (small trusted network), no dependent servers (the same core
runs on every device, headless relays included), push gateways optional and run by members (a wake carries no
content and nothing depends on it; FCM through a member's gateway vs UnifiedPush, the trade-off), relay retention and
selection premises, two-tiered account/device identity.

#### Reactive State (`standards/global/reactive-state.md`)

StateFlow/Flow as the observable surface: backing MutableStateFlow/MutableSharedFlow fields exposed via asStateFlow ()
/asSharedFlow (), used by core components, ConfigStore distribution, and GUI controllers alike.

#### Logging (`standards/global/logging.md`)

AppLog facade with typed LogComponent/LogEvent closed enums, platform AppLogger delegate, no println or logging
framework in common code; the GUI surfaces failures as toasts/state instead of logging.

#### Vocabularies (`standards/global/vocabularies.md`)

Sealed interfaces with data class/object variants for result and state vocabularies; exhaustive when-statements are
deliberate (no strings/booleans as vocabulary, no else branch on closed types).

#### Release Builds (`standards/global/release-build.md`)

Code shrinking in the release builds (R8 on Android's `androidApp`, ProGuard on the desktop): a class a library loads
by name gets a keep rule saying what loads it and what fails without it; a dependency reached by name is checked on a
release build, not only a debug build; the `foss` flavor carries no Google services (Play-services dependencies are
`playImplementation` in `:androidApp` only; `:androidApp:checkFossDependencies` in `check` and both Android workflows).

### Frontend Standards

Located in `.maister/docs/standards/frontend/`

These standards apply to the Compose Multiplatform GUI (:composeApp) — component design, state, resources, and the
boundary against :core.

#### GUI Boundary (`standards/frontend/gui-boundary.md`)

The GUI reaches the core through exactly three types (OrchestratorFactory, Orchestrator, OrchestratorRuntime — ask,
don't bypass; GuiApiBoundaryTest enforces the allow-list), an interface `:androidApp` implements takes plain values
(it sees no core type), suspend service calls with sealed-value refusals, hot flows
collected in the GUI's own scope, reuse core types (a new enum value should break the GUI's when), display strings are a
GUI concern, the core exposes the state it has and the GUI decides how to show it (a setting is core config only if it
changes what the core does), GLOBAL never listed / UNKNOWN filtered / invites opaque, visible LOCAL marker for loopback,
resetApp state
gates, GUI module uses default visibility.

#### Components (`standards/frontend/components.md`)

Single responsibility, reusability, composability, clear interface, encapsulation, consistent naming, local state,
minimal props, documentation, Yap-prefixed design system with variant enums (YapButton/YapTheme/yapColors; variants as
small enums, not boolean flags), back through BackPressHandler (Android's back and the desktop's unconsumed Esc; the
last composed, enabled handler wins; ScrimOverlay registers one), covering layers swallow taps (the empty-clickable
idiom), action menus built once as ContextMenuItem lists: a YapContextMenu popup for a pointer, a YapActionList sheet
through the shell's LocalOpenSheet for touch.

#### State (`standards/frontend/state.md`)

Controller pattern: screen-scoped controllers with constructor scope + services, private MutableStateFlow backing
exposed as StateFlow, process-level YapSession owning the app scope and Orchestrator, runCatching error surfacing as
toasts/state — never thrown into composition; system-screen results (pickers, save dialogs) awaited through a
process-level bridge on a cancellable continuation, never a CompletableDeferred; an unclaimed result is passed on or
cleaned up, never dropped.

#### Background Work (`standards/frontend/background-work.md`)

The Android shell's work with the app off screen: a WorkManager request started from the background that needs the
network (a sync run, a push wake's run, expedited ones too) declares `NetworkType.CONNECTED`, since Doze
blocks the app's network for a job without one.

#### Resources (`standards/frontend/resources.md`)

Single-line Compose string resource values (CMP renders newlines as blank lines), a literal percent written as `%`
and an apostrophe as a plain `'` (CMP shows `%%` and `\'` as is); the checkComposeStringValues Gradle task, wired into
check, refuses newlines, `%%`, `\'` and `\"` (and checks plural items); .editorconfig keeps formatters from re-wrapping.

#### Accessibility (`standards/frontend/accessibility.md`)

Semantic HTML, keyboard navigation, color contrast, alt text and labels, screen reader testing, ARIA when needed,
heading structure, focus management.

#### Responsive Design (`standards/frontend/responsive.md`)

Mobile-first, standard breakpoints, fluid layouts, relative units, cross-device testing, touch-friendly targets, mobile
performance, readable typography, content priority. Project application: layout follows `LocalWidthClass`
(Compact/Medium/Expanded/Wide, the only width breakpoints) and dialogs are built on YapModal (full screen on Compact);
behaviour that depends on the input (long-press, send button, selection, hover, keyboard-only settings) asks
`touchInput()`, sizes ask the width class, and touch targets are at least 48 dp.

### Backend Standards

Located in `.maister/docs/standards/backend/`

These standards apply to the Kotlin core (:core) — identity, persistence, the event chains, transports, and code
structure. Generic database guidance (models, queries, migrations) is retained from the baseline.

#### Identity (`standards/backend/identity.md`)

Account signing key exists only on the first device, private keys via LocalKeys / peers' public keys via PeerKeys (throw
on missing), keys live in the OS keyring never in the data directory (a hosted service's secrets, in `services.toml`, are the
one exception).

#### Persistence (`standards/backend/persistence.md`)

Schema changes ship with a migration (FKs off + foreign_key_check), persistence is infrastructure not a layer (stores
live with their owner), the log is the source of truth (no FKs from messages to identity tables), stores hand out
composed views of their child tables (named candidateLedger views, no consumer-side docks, one LEFT JOIN statement not
one query per row; intra-layer).

#### Events (`standards/backend/events.md`)

The event-chain rules from docs/global events.md and docs/room events.md: GLOBAL room as the source of truth for
identity/RBAC, canonical-order folds, authenticity-only verdicts, verificationPolicy tiers, engine as sole verdict
writer, revocation seals the frontier, validity-paradox doctrine, self-certifying ids, removal as status flip,
store-don't-drop, no positional checks, merge commits, render-time membership visibility in SQL, read direction, sync
candidate rules, sibling folds with paired fuzzers, dedicated genesis method, out-of-band INVITE; the commit merge
preserves local signed_prekeys rows only (one_time_prekeys is crypto-owned, not fold state).

#### Transport (`standards/backend/transport.md`)

One SessionTransport contract (sends only on open sessions), links never closed by a keeper, backend as single writer of
session state (observers in start ()), never dial an unpublished onion (publish localTorEndpoint once), on Android a
connection's transceivers read only through `withTransceivers` (the library's getters dispose held senders).

#### Structure (`standards/backend/structure.md`)

Interface + Default* implementation pairs (Default* referenced only by wiring/tests), behaviour keeps PascalCase
file-per-type while data-only types (sealed vocabularies, enums, rows, results) group into one [Concern]Types.kt per
concern (single-consumer data classes suspected as wrappers; codec + vocabulary wire-concept files stay).

#### Concurrency (`standards/backend/concurrency.md`)

Long-lived per-item work runs as an actor session over a mux (own mailbox and coroutine; engine is registry + recovery +
mux; fixed-cadence CONFLATED tick, never a mailbox idle timeout), nothing slow on a shared path (crypto/file IO/sends in
guarded coroutines, enqueue inline; plan under the lock, execute outside; no per-call timeouts on local work),
structured children not stored scopes, one catch-and-log shape (fileGuarded: rethrow cancellation, catch Exception);
native WebRTC objects closed only after joining every coroutine that calls into them, and the media queue drained before
the native stack is disposed.

#### Models (`standards/backend/models.md`)

Clear naming, timestamps, database constraints, appropriate types, index foreign keys, multi-layer validation, clear
relationships, practical normalization.

#### Queries (`standards/backend/queries.md`)

Parameterized queries, avoid N+1, select only needed columns, index strategic columns, transactions, query timeouts,
cache expensive queries.

#### Migrations (`standards/backend/migrations.md`)

Reversible migrations, small and focused, zero-downtime awareness, separate schema and data changes, careful indexing,
descriptive names, version control.

### Testing Standards

Located in `.maister/docs/standards/testing/`

These standards apply to all testing code (unit, integration, governance).

#### Test Writing (`standards/testing/test-writing.md`)

Test behavior not implementation, clear names, mock external dependencies, fast execution, risk-based testing, balance
coverage and velocity, critical path focus, appropriate depth.

#### Test Doubles (`standards/testing/test-doubles.md`)

Hand-written Fake*/Noop*/Recording* doubles named by behavior (no mockito/mockk anywhere); shared doubles in
org.yapyap.testfixtures, area fixtures colocated with their tests.

#### Test Style (`standards/testing/test-style.md`)

kotlin.test with method_state_expectation names (no backticks, file name matches class), coroutine tests as
expression-body runTest/runBlocking functions with deterministic doubles controlling time.

#### Governance Tests (`standards/testing/governance-tests.md`)

Codec round-trip tests for every new wire type, negative-test discipline for verification and visibility (per-path
tests), the E2EE required-test matrix (one-lane session manager, generations, maintenance, store, AEAD; key-lifecycle
tests extend it), paired fold fuzzers re-run on any seal fix, live integration tests opt-in via
-PintegrationTests (WebRTC natives can be flaky). Several-device scenarios
run in the podman sandbox (`:testnet`, docs/testnet.md; opt-in via -Ptestnet). Layer and GUI-boundary governance live in architecture/dependencies.md
and frontend/gui-boundary.md.

---

## How to Use This Documentation

1. **Start Here**: Always read this INDEX.md first to understand what documentation exists
2. **Project Context**: Read relevant project documentation before starting work
    - Vision and roadmap for understanding project goals
    - Tech stack for understanding technology constraints
    - Architecture for understanding system design
3. **Standards**: This index only points to the standards — open and follow the specific standard files relevant to your
   task; don't rely on the index alone
    - Architecture/protocol standards are project-specific and binding
    - Global standards apply to all code
    - Domain-specific standards (frontend/backend/testing) apply to relevant code
4. **Customize**: Adapt all documentation to your project's actual needs
    - Project documentation should reflect your actual project
    - Standards should reflect your team's conventions

---

## Documentation Priority

When making development decisions, follow this priority order:

1. **Project documentation** in `.maister/docs/` (highest priority)
    - Represents team decisions and project-specific requirements
2. **Code patterns** visible in the codebase
    - Shows how the team actually implements things
3. **User's direct instructions**
    - Specific guidance for the current task
4. **General best practices** (lowest priority)
    - Default to industry standards when no specific guidance exists

**The documentation in `.maister/docs/` represents team decisions and should be followed unless the user explicitly
overrides them.**

---

**Last Generated**: 2026-11-25 — standards-discover Phase 8 (153 standards applied from discovery findings in
config/code/docs/external analysis; three new categories added — architecture/, protocol/, build/; web-only baseline
files backend/api.md and frontend/css.md pruned; INDEX regenerated)
**Last Updated**: 2026-12-25 — commit messages standard (`global/commits.md`): releases list commit subjects
(`tools/release/notes.sh`).
2026-12-24 — a stop hands messages over in one step: the router's `handOverUnconfirmedMessages`
within `closingHandOverBudget` also waits for the wakes phones are owed (`stopSendWait` is gone).
2026-12-24 — push simplified after a pragmatic review: one `Router.push` (`wakePhones`,
`unwakeableAccounts`, `gatewayStats`) instead of `pushGateway` and detours through `ownDevices` and `presence`; guide §2/§6,
gui-api, updates §3, push-notifications.
2026-12-23 — hosted services: a device's TURN server and push gateway moved out of the settings and the
keyring into `services.toml` (`orchestrator/hosting`, `runtime.hosting`, Settings → Services); guide §2/§7, gui-api, updates §3,
`docs/headless/plan.md` §9.2, push-notifications §2.4, identity and design-constraints standards, architecture.
2026-12-23 — push phases 4–6: read state shared between a user's devices, away detection and the
handover to their phones (`orchestrator/push/PhoneHandover`, `routing/own`), and `Presence.unwakeableAccounts` with its
line in a DM. Guide, GUI API, delivery and design-constraints standards, architecture and roadmap updated.
2026-12-23 — push phase 3: a wake runs an expedited job, off-screen runs end when the node is idle
(`runtime.activity`, `IdleTimer`), minSdk 31 (architecture, tech-stack, background-work, guide §8, `docs/mobile/`).
2026-12-23 — push redesign phase 2, sending wakes (`docs/mobile/push-notifications.md`): `PushWakes`
on the candidate loop, `outbox.push_wake`, targets that name a Firebase project instead of a gateway, late gateway
answers with the `UNAVAILABLE` NACK, WebPush to public addresses only (OkHttp on the desktop), VAPID and the import file
gone; guide §2/§6/§7, gui-api, global events, updates §3, design-constraints, delivery, architecture, tech-stack.
2026-12-23 — `master` (headless relays, updates, network policy) merged into `mobile`, phase 0 of the
push redesign: one `SetDeviceServices` (kind 11, as released in v0.4.0) with `IceServer` (1) and `PushGateway` (2),
`device_push_targets` in migration 9, `DeviceServicesPublisher` the list's only publisher
(`docs/mobile/push-notifications.md`, `docs/global events.md`, `docs/headless/plan.md` §9.3).
2026-12-21 — push redesigned (`docs/mobile/push-notifications.md` rewritten; design only, no code):
wakes retried across providers on the shared candidate loop, providers interchangeable per Firebase project, VAPID and
the import file removed, expedited jobs without a notification, read state shared between own devices, away detection
and handover, and the rule that an invented value is not a constant. The standards change with the code. `plan.md` and
the roadmap point to it. It holds a decision log with the owner's own words (Owner or Agreed), walkthroughs
as acceptance cases, and phases 0–6 with their files, traps and tests. Two standards from it (owner decision): the core
exposes the state it has and the GUI decides how to show it (`gui-boundary.md`), and a value on the wire has a reader
that acts on it (`envelope.md`).
2026-12-21 — push P9's docs done (`docs/mobile/push-notifications.md`, Phase P9 Status): the
docs now match the push code. `docs/guide.md` §6 (a push wake is latency only and never a delivery path), §7 (the
gateway's keyring slots; tokens and endpoints never printed) and §8; `docs/global events.md` (the wire shape of
`SetDeviceServices` kind 9 with entry kind 2 reserved for `IceServer`, `SetPushTarget` kind 10, `PushWake`);
architecture (push services as external integrations), vision, roadmap and `docs/mobile/plan.md` (Phase J shares
its nights with P9's battery comparison; the stale "No Google Play Services" note fixed). New section in the
`design-constraints.md` standard, as P9's plan asked: push gateways are optional and run by members, with the
FCM/UnifiedPush trade-off; `documentation.md`'s not-done list updated. The P9 Status holds the owner's runbook (log
lines to time each hop, no new code), the result tables, the values the numbers decide and the Stage 2 inputs. The
real-phone matrix and the Stage 2 decision are the owner's.
2026-12-21 — pragmatic review cleanup (whole worktree): `ChatController`/`ThreadsController` share
`MessageWindowSession` and `MessageWindowScrollEffects`; `FcmClientConfig` is the one public Firebase config
(`FcmGatewayPublicConfig` deleted, `FcmBridgeConfig` only at the `:androidApp` seam); `PublishResult`/`JoinResult`/
`MarkResult` folded into `Outcome`; `PushWakeUrgency`/`PushWakeMarker` one core definition; push gateway lookup,
gate and publish guard unified (`PushGatewayGate`); one push send-result/HTTP-status mapper; GUI controllers share
`BusyGuard` and outcome actions; Android status derived properties, typed bootstrap import outcome, connector
`FailedReason`, one `Base64Url` helper, shared invite actions, core `RoomDetails.rings`, `PushTarget.gatewayDeviceId`
and a single persisted registration DTO conversion. Docs updated to match.
2026-12-20 — push P8 done (`docs/mobile/push-notifications.md`, Phase P8 Status): the
desktop's Settings → Network → Push gateway (`PushGatewayPane`/`PushGatewayController`: status, Firebase setup form
with the four identifiers from `google-services.json` and the service-account key pasted or picked, checked before
it is sent and kept in the keyring, VAPID-only, Remove Firebase and Turn off after a confirmation), and the Android
push rows under Notifications → Push (`PushWakeRows`, an `expect` composable: status, method in the play build,
gateway and UnifiedPush app pickers, the battery exemption; `PushWakeSettings.of` decides what shows), gated on
`Capabilities.pushGateway`/`pushNotifications`. A picked distributor forgets its decline, and coming back to the
screen rechecks the distributors (`AndroidPushManager`). Architecture, roadmap, `docs/guide.md`,
`docs/mobile/plan.md`, `docs/gui/05-settings.md`, `docs/gui/08-feature-readiness.md`. Seeing the screens is left to
the owner.
2026-12-20 — push P7 done (`docs/mobile/push-notifications.md`, Phase P7 Status):
`BackgroundMode.PUSH` is a new install's default (a saved mode is kept) and the only mode that registers for push
(`UiPreferences.activePush()`); a push wake opens a 3-minute window, held by `NodeService` or, when Android refuses
it a background start, an expedited `PushWakeWorker` with a network; holds wait for a ringing call; `NodeService` is
sticky only in always-on; an idle process ends itself when the push gateway's Firebase project changed.
`BackgroundRunner` is host-tested through `BackgroundNode`/`BackgroundPlatform` ports (architecture, tech-stack,
vision, roadmap, `docs/guide.md`, `docs/mobile/plan.md`). The device walkthrough, the fallback cadence and the wake
window length are left to the owner.
2026-12-20 — push P6 done (`docs/mobile/push-notifications.md`, Phase P6 Status): `:androidApp`
has `play` (firebase-messaging 26.0.3, no Google Services plugin, `FirebaseInitProvider` removed) and `foss`
flavors, both with the UnifiedPush connector 3.3.6; `:androidApp:checkFossDependencies` (in `check`, both Android
workflows) fails if foss carries Google services; release APKs are `YapYap-<ver>-<flavor>-<abi>.apk`.
`YapYapApplication` is abstract (each flavor's `FlavorApplication` supplies the FCM bridge); `AndroidPushManager`
keeps the push target in step with the gateways and `UiPreferences.push`; wakes reach a logging hook
(`BackgroundRunner.onPushWake`) until P7. Tech-stack, architecture, `docs/mobile/plan.md` build notes. Wake delivery
on a phone and FCM installation IDs (registration tokens are deprecated) are open for the owner. Two standards from
P6 (owner decision): the foss flavor carries no Google services (`release-build.md`), and an interface `:androidApp`
implements takes plain values (`gui-boundary.md`).
2026-12-19 — push P5 done (`docs/mobile/push-notifications.md`, Phase P5 Status, with the
headless gateway setup flow): `OrchestratorRuntime.push` (`PushService`: `gateways`, `localTarget`,
`localGatewayStatus`; idempotent target registration refused as `TargetNotFound`/`TargetNotEligible` for a device
offering no gateway of that kind; FCM/VAPID-only gateway setup and disable), `orchestrator/push` (the gateway setup
writing the keyring and publishing only the push-gateway entry of the device's services, and `PushGatewayBootstrap`
applying `push-gateway-import.toml` at start in every node mode, then reconciling with the keyring),
`Router.pushGateway` (stats and credential reload) and the public `PushGatewayFailure` (GUI API and boundary
whitelists; `docs/gui-api.md`, `docs/guide.md` §2, architecture). No headless launcher exists yet.
2026-12-19 — push P4 done (`docs/mobile/push-notifications.md`, Phase P4 Status): `routing/push`
holds the sender's `PushWakeDispatcher` (skips a device with an open link, coalesces per device and urgency, sends a
`PushWake` to the target's gateway or posts a gateway-less UnifiedPush endpoint) and the gateway's `PushGatewayService`
(forwards only for active devices whose target names it, coalesces, caps sends in flight, suppresses refused targets);
the orchestrator asks for a wake with `wakeOnOffline` on `sendMessage`/`sendPresence` (text messages to other accounts,
a ringing call start); wiring builds the HTTP client and implements the keyring port (`docs/guide.md` §2 Router,
architecture). The delivery standard now says its "sends never open connections" rule covers outbox entries:
fire-and-forget SYSTEM packets (ping, log-off, push wake) take an open link or let Tor dial on demand, and typing and
call presence go only over an open link (owner decision; `docs/guide.md` §6).
2026-12-19 — push P3 done (`docs/mobile/push-notifications.md`, Phase P3 Status): `transport/push`
holds the FCM HTTP v1 sender (RS256 assertion, cached access token, one retry on 401) and the WebPush sender (RFC 8291
`aes128gcm`, VAPID ES256), with a closed `PushSendResult` that carries no token or endpoint; core gains ktor-client
and kotlinx-serialization-json (tech-stack, architecture, `docs/guide.md` §2). The layering standard now allows
kotlinx.serialization for Google's JSON in `transport/push`, never on YapYap's wire.
2026-12-19 — push P2 done (`docs/mobile/push-notifications.md`, Phase P2 Status): the global fold
folds `SetDeviceServices`/`SetPushTarget` (author device is the subject, latest valid wins, a ban clears both), the
commit writes `device_services`/`device_push_targets` and emits `DeviceServicesChanged`/`PushTargetChanged`, and
`DeviceDirectory`/`IdentityReader` read them (`docs/global events.md` §7); the events standard no longer lists a
local-only `push_token`.
2026-12-19 — push P1 done (`docs/mobile/push-notifications.md`, Phase P1 Status): global events
`SetDeviceServices` (9) and `SetPushTarget` (10), SYSTEM `PushWake` (9), the push gateway's two `KeySlot`s and the
`device_services`/`device_push_targets` tables (migration 8; `docs/guide.md` §4 ownership, `docs/global events.md`
event table); on-phone JVM tests need sqlite-jdbc's glibc native (`docs/mobile/plan.md` ground rules). New
architecture standard in `data-types.md` (owner decision): secrets and capabilities are never printed.
2026-12-19 — the Android debug build is `org.yapyap.debug` ("YapYap Debug") and installs
beside the release `org.yapyap`; building and debugging on the phone itself (Termux + proot, aarch64 aapt2
override, Wireless debugging to `127.0.0.1`) recorded in `docs/mobile/plan.md` ground rules (tech-stack updated).
2026-12-18 — push P0 Android spike done (`docs/mobile/push-notifications.md`, Spike Findings);
new frontend standard `background-work.md` (background-started WorkManager work that needs the network declares
`NetworkType.CONNECTED`); the push plan's gateway event generalized to `SetDeviceServices` (push gateways now, ICE
servers later).
2026-12-18 — desktop release build: ProGuard re-enabled (`composeApp/proguard-rules.pro`), curated
jlink runtime and native-resource trimming (Linux RPM ~320 MB → ~86 MB); docs and release-build standard updated.
2026-12-18 — friends and DMs implemented (`docs/friends/friends.md`, plan phases F1–F7): vision
and roadmap summaries; `docs/room events.md` §13 holds the `DIRECT` exceptions.
2026-12-18 — mobile Phase H done: owner set the four GitHub release secrets, CI built the signed APKs and the app
installs fine; master merged into mobile with tag-driven release versioning (`v<major>.<minor>.<patch>` passed as
`-PappVersion` by both release workflows; `appVersion` local fallback) and icon/test fixes.
2026-12-18 — mobile Android finish Phases C–G and the post-merge cleanup implemented: string escapes and
notification bursts, speaking ring without a detector, invite QR and CameraX/ZXing scanning, self-managed Telecom
account; review cleanups M1–M3/L1–L8, spaces touch/reorder, touch targets and call-audio ownership
(`docs/av/design.md` §8.3, tech-stack). A whole-work re-review then confined Telecom state/calls to the main looper
with ordered hold handling, queued permission requests, locked call-audio routing and disabled move items while busy.
`core:connectedAndroidDeviceTest` passed 18/18 on `tablet_test` API 31 and the Compact emulator walkthrough was
recorded in `docs/mobile/plan.md`. **All mobile docs were consolidated into `docs/mobile/plan.md`; old
`android-finish.md`, `follow-ups.md` and `pragmatic-review.md` were removed.**
2026-12-16 — the mobile follow-ups after the merge (now in `docs/mobile/plan.md`); `SignalHeader` ends in an optional
`WireExtensions` block.
2026-12-16 — master (spaces) merged into the mobile branch: the spaces GUI on the phone layout
(dialogs on `YapModal`, `NavPanel` and the account picker sized by the width class, spaces in the Compact drawer).
2026-12-14 — the Tor gaps found in mobile finish Phases A and B backlogged (roadmap technical
debt: a send waiting on a dial, a dead stream kept as the session link, a stale onion descriptor).
2026-12-14 — mobile finish Phase B: WebRTC signals name their session, so a peer's restart no
longer leaves a half-open link (roadmap debt item closed; webrtc-health §1, transport, envelope-redesign).
2026-12-14 — mobile finish Phase A: an unanswered WebRTC offer fails its session (roadmap debt
item closed).
2026-12-14 — standard from mobile plan phase 9: release builds (keep rules for classes loaded by
name, checked on a release build).
2026-12-14 — mobile plan phase 9: the Android release build (tech-stack, roadmap, vision).
2026-12-14 — standards from mobile plan phase 8: apostrophes in Compose strings (resources),
Android transceivers read through `withTransceivers` (transport).
2026-12-14 — mobile plan phase 8: voice calls on Android (vision, roadmap, architecture).
2026-12-14 — the state standard: system-screen results through a process-level bridge.
2026-12-14 — mobile plan phase 7: files on Android (vision, roadmap). 2026-12-13 — mobile phases
1–6 spec review: the vision and roadmap summaries caught up; the
responsive standard names the dialogs that stay cards (add members became a `YapModal`). Mobile plan phase 6: touch
and the soft keyboard (roadmap, vision; the `%%` strings debt closed); frontend standards for input-dependent behaviour (responsive), action menus as popup or sheet
(components) and the single `%` (resources). Phase 5: navigationevent-compose for back (tech-stack); frontend standards
for back handling and tap-swallowing layers (components) and width classes with YapModal (responsive). Phase 4: the
background mode (always on or periodic, WorkManager in tech-stack, the workers in architecture); phones opt out of
relaying (vision, roadmap); per-device-type defaults in `wiring/runtimeDefaultsFor` (config and limits). Phase 3:
`YapYapApplication` owns the session and builds the factory, so `:androidApp` depends on `:composeApp` only (GUI
boundary, tech-stack); the node service and Android resources in `composeApp` (architecture). Phase 2: the core runs on
Android (SQLCipher for Android, `jvmCommonMain`, device tests); `FileAppLogger` (logging); platform naming and the
per-platform factory constructor (composition root)
2026-12-11 — coding-style standard gains "No extension functions on types we control" (owner
decision after spaces Module B)
**Maintained by**: Documentation Manager skill
