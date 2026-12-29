<!-- Maintained by maister — edit the source documents, not this file. -->
# Documentation Index

**IMPORTANT**: Read this file at the beginning of any development task to understand available documentation and
standards.

## Quick Reference

### Project Documentation

Project-level documentation covering vision, goals, architecture, and technology choices.

### Technical Standards

Located in `.maister/docs/standards/`. Each line says when to read the file; open it then, since the rules are only there.
The architecture and protocol files are the most binding.

### Architecture

Structure, dependency, ownership and assembly rules for the core (docs/guide.md §2–§5, §9).

- `architecture/layering.md`: adding or moving code between the GUI, orchestrator, router, transports and protocol.
- `architecture/dependencies.md`: importing across layers, declaring a port, or letting an exception cross a layer (`ArchitectureTest`).
- `architecture/data-ownership.md`: adding a table, or writing to one, or using generated queries.
- `architecture/data-types.md`: adding a key, id, entity, secret, time value or keyring entry.
- `architecture/composition-root.md`: constructing, starting, stopping or wiring a component.
- `architecture/config-and-limits.md`: adding a number, limit, timing or setting.
- `architecture/api-surface.md`: making anything in `:core` public (`PublicApiSurfaceTest`).

### Protocol

The wire and delivery contract (docs/guide.md §6, docs/modules/envelope-redesign.md, docs/modules/e2ee.md).

- `protocol/delivery.md`: touching sending, the outbox, ACK/NACK, dedup, relays, sync or pulling.
- `protocol/envelope.md`: changing anything on the wire: envelopes, payloads, expiry, signatures.
- `protocol/files.md`: touching file transfer, seals or chunks.
- `protocol/e2ee.md`: touching sessions, prekeys, the ratchet or handshakes.

### Global

For all code.

- `global/coding-style.md`: always: names, imports, extension functions, dead code.
- `global/commenting.md`: always: when to comment, what KDoc says.
- `global/minimal-implementation.md`: always: build only what is needed.
- `global/error-handling.md`: throwing, catching or translating an error, or reporting one to a user.
- `global/validation.md`: taking in outside data, or decoding from the wire.
- `global/vocabularies.md`: adding a result, state or refusal type, or a `when` over one.
- `global/reactive-state.md`: exposing state or events as a flow.
- `global/logging.md`: writing to the log.
- `global/conventions.md`: project structure, dependencies, version control.
- `global/commits.md`: before every commit: subjects become the release text.
- `global/documentation.md`: changing behaviour a document describes, or adding a document.
- `global/design-constraints.md`: designing something new: the premises (small trusted network, no dependent servers, optional push).
- `global/release-build.md`: adding a dependency, or a class loaded by name (R8, ProGuard, the `foss` flavor).

### Frontend

For the Compose GUI (`:composeApp`) and `:androidApp`.

- `frontend/gui-boundary.md`: calling the core from the GUI, or deciding which side something belongs to (`GuiApiBoundaryTest`).
- `frontend/components.md`: adding or changing a composable: the Yap design system, back, taps, highlights, menus.
- `frontend/state.md`: adding a controller or session state, or waiting for a system screen.
- `frontend/resources.md`: adding or changing a string.
- `frontend/responsive.md`: laying out a screen, or behaving differently for touch and pointer.
- `frontend/accessibility.md`: adding a control, an icon or an image.
- `frontend/background-work.md`: working on Android while the app is off screen.

### Backend

For the core (`:core`).

- `backend/events.md`: touching the event chains, folds, verdicts, membership or the genesis of a room.
- `backend/identity.md`: touching accounts, devices or keys.
- `backend/persistence.md`: adding a store, or changing the schema.
- `backend/migrations.md`: writing a migration.
- `backend/models.md`: designing a table.
- `backend/queries.md`: writing SQL.
- `backend/transport.md`: touching Tor or WebRTC sessions, transceivers or video sources.
- `backend/concurrency.md`: launching coroutines, holding locks, doing slow work, or closing native objects.
- `backend/structure.md`: adding a class or file: interface and `Default*` pairs, `*Types.kt`.

### Testing

For all tests.

- `testing/test-writing.md`: writing any test: what to test, and where it goes.
- `testing/test-doubles.md`: needing a fake, a harness or a fixture.
- `testing/test-style.md`: writing any test: names, coroutines, waiting.
- `testing/governance-tests.md`: adding a wire type, a verification rule, an E2EE or fold change, or a live or testnet test.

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

Changes are in git history; the log up to 2026-12-24 is in `docs/history/docs-changelog.md`.
**Maintained by**: Documentation Manager skill
