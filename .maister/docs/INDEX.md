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

These four documents describe YapYap as it is; read the ones relevant to your task. How each module works is in
`docs/` (start at `docs/README.md`); what is left to build is in the GitHub issues.

- **Module docs** (`docs/guide.md` and `docs/modules/`): the design, how it was built, known issues.
- **GitHub issues** (`gh issue list -R kswiorek/YapYap`): everything left to build. `greenfield` needs an approved design
  in `docs/greenfield/` before any code: don't implement one that has none. `brownfield` and `bug` can be started from
  the issue. `check` needs a real device or a test run. `parked` ideas are closed with the reason.
- **`docs/history/`**: finished plans, reviews and early planning. Never a description of the current code.

### Vision (`project/vision.md`)

YapYap's mission and design premises: a decentralized, serverless messenger for small trusted networks (20–40 people),
the state of each platform, the goals and how the project evolved.

### Roadmap (`project/roadmap.md`)

A pointer: what is next lives in the GitHub issues and their board, not in a list of its own.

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
docs/modules/updates.md), receiver-enforced; local mechanics as plain RouterConfig fields outside the settings FIELDS — never invent a value; an invented value is
a config field, not a constant), per-device-type defaults picked only in wiring/runtimeDefaultsFor (no layer branches on the platform for a config value).

#### API Surface (`standards/architecture/api-surface.md`)

Explicit API mode for :core — explicitApi () plus the PublicApiSurfaceTest two-tier whitelist (GUI API and
shared-internal vocabulary); internal by default, unlisted public types fail the build.

### Protocol Standards

Located in `.maister/docs/standards/protocol/`

The wire-and-delivery contract from docs/guide.md §6, docs/modules/envelope-redesign.md (design of record, 2026-11-24) and
docs/modules/e2ee.md. The orchestrator and routing layers must honor these rules together.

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
off the wire — per envelope-redesign.md (both file sides reviewed: docs/history/file/cleanup.md for routing,
docs/history/file/orchestrator-cleanup.md + docs/history/file/code-review-report.md for the orchestrator).

#### E2EE (`standards/protocol/e2ee.md`)

One session lane per peer (3-DH first contact, 4-DH once the peer's reserved one-time prekey is held; no epochs or
in-band upgrade), YapYap-specific HKDF labels, Signal-aligned ratchet bootstrap, ratchet header authenticated via AEAD
AAD, canonical session invariant with sessionGeneration and the crypto_session_generations initiator high-water mark,
handshake re-attach until reply, wire metadata cross-validation (UnknownSignedPreKey/UnknownOneTimePreKey are PERMANENT),
signed-prekey rotation via SetSignedPreKey (PENDING/ACTIVE/RETIRED, one ACTIVE per device), one-time prekeys reserved
per peer device (one_time_prekeys.reserved_for, peer_one_time_prekeys offers), banned peers' sessions forgotten by crypto
maintenance, device-id tie-break for simultaneous init (higher generation first), a broken
session recovers by itself (the receiver starts a new one and tells the peer), transactional ratchet decrypt, decode bounds as protocol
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
envelope-redesign.md and file/design.md as designs of record for envelope and files, where docs live (module docs,
greenfield designs, history; unfinished work in GitHub issues), check the §8 not-done list before assuming a surface exists, AI assistants ground in .maister docs and run maister workflows via the skill tool.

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
idiom), hover, pressed and selected highlights through `yapClickable` (never square corners), action menus built once as ContextMenuItem lists: a YapContextMenu popup for a pointer, a YapActionList sheet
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
blocks the app's network for a job without one; a push wake's run has the node service beside its job, against phone
makers' battery managers.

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

The event-chain rules from docs/modules/global events.md and docs/modules/room events.md: GLOBAL room as the source of truth for
identity/RBAC, canonical-order folds, authenticity-only verdicts, verificationPolicy tiers, engine as sole verdict
writer, revocation seals the frontier, validity-paradox doctrine, self-certifying ids, removal as status flip,
store-don't-drop, no positional checks, merge commits, render-time membership visibility in SQL, read direction, sync
candidate rules, sibling folds with paired fuzzers, dedicated genesis method, out-of-band INVITE; the commit merge
preserves local signed_prekeys rows only (one_time_prekeys is crypto-owned, not fold state).

#### Transport (`standards/backend/transport.md`)

One SessionTransport contract (sends only on open sessions), links never closed by a keeper, backend as single writer of
session state (observers in start ()), never dial an unpublished onion (publish localTorEndpoint once), on Android a
connection's transceivers read only through `withTransceivers` (the library's getters dispose held senders), viewers with
different video limits get a source each (libwebrtc turns a shared one down to the most limited viewer).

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

Test behavior not implementation, clear names, common first (a platform's test only for what exists on that platform),
fake what is outside but use the real stores where database rules matter (`TestStores`), fast execution, risk-based
testing, balance coverage and velocity, critical path focus, appropriate depth.

#### Test Doubles (`standards/testing/test-doubles.md`)

Hand-written Fake*/Noop*/Recording* doubles named by behavior (no mockito/mockk anywhere); shared doubles in
org.yapyap.testfixtures, area fixtures colocated with their tests; one shared double per port and one harness per area,
extended or wrapped, never copied.

#### Test Style (`standards/testing/test-style.md`)

kotlin.test with method_state_expectation names (no backticks, file name matches class), coroutine tests as
expression-body runTest/runBlocking functions with deterministic doubles controlling time; wait for a signal or virtual
time, never a fixed sleep.

#### Governance Tests (`standards/testing/governance-tests.md`)

Codec round-trip tests for every new wire type, negative-test discipline for verification and visibility (per-path
tests), the E2EE required-test matrix (one-lane session manager, generations, maintenance, store, AEAD; key-lifecycle
tests extend it), paired fold fuzzers re-run on any seal fix, live integration tests opt-in via
-PintegrationTests (WebRTC natives can be flaky). Several-device scenarios
run in the podman sandbox (`:testnet`, docs/modules/testnet.md; opt-in via -Ptestnet). Layer and GUI-boundary governance live in architecture/dependencies.md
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
Changes are in git history; the log up to 2026-12-24 is in `docs/history/docs-changelog.md`.
**Maintained by**: Documentation Manager skill
