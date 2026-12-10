# Spaces, account metadata & reactions — implementation plan

Design of record: [`spaces.md`](spaces.md). The decisions it lists as **A1–A7**, **B1–B4**, **S1–S11** and **I1–I30**
are settled. Do not re-open them while implementing. If the code
contradicts one, stop and ask the owner.

The plan has one file per module, landed in this order:

| File                     | Module                                                                                                  | Depends on                                                                                              |
|--------------------------|---------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| [`plan-A.md`](plan-A.md) | A: account metadata, profile media, `YYR2`                                                              | none                                                                                                    |
| [`plan-B.md`](plan-B.md) | B: reactions and pins                                                                                   | none (independent of A)                                                                                 |
| [`plan-C.md`](plan-C.md) | C1: the substrate, control fold, evaluator, offers and joins. C2: custom roles. C3: the rest of the GUI | A (shared metadata and media vocabulary and tables), B (the `authorization` column, `REACTION` / `PIN`) |

Each module splits into **steps**. A step is sized for one implementation worker:

- a handful of files;
- one coherent change;
- its own tests;
- a green test command at the end.

Steps marked **(lead)** carry subtle reasoning (seal algebra, era closure, ancestry rules). The
lead engineer writes or closely reviews those. Hand the other steps to workers with the step text
as the brief.

---

## Conventions every step follows

Read before any step:

- `.maister/docs/INDEX.md` and the standards it names for the touched area. The binding ones
  here:
    - architecture/*
    - protocol/envelope.md
    - protocol/delivery.md
    - backend/events.md
    - backend/persistence.md
    - backend/structure.md
    - global/vocabularies.md
    - global/coding-style.md
    - testing/*
- Typed values only:
    - ids are value classes (`RoomId`, `MessageId`, `SpaceId`, `FileId`, `AccountId`);
    - time is `Instant` / `Duration`;
    - bare numbers appear only at the wire and in storage columns.
- New wire types:
    - hand-written codec next to its siblings;
    - decode bounds as protocol constants;
    - a codec round-trip test, plus a decode-bounds test in `DecodeBoundsTest`;
    - a canonical-bytes test when the type is signed.
- Sealed vocabularies:
    - every `when` over a closed type stays exhaustive, with no `else` branch;
    - adding an enum value must break the compile wherever it matters, the GUI included.
- Folds are pure functions over the filtered order. Projectors adapt storage, commit and
  publish. Only the engine writes verdicts.
- Stores:
    - generated SQLDelight classes never leave their store;
    - every query lives in the owner's `.sq`.
- Every schema change ships with:
    - the module's migration (`2.sqm` for A, `3.sqm` for B, `4.sqm` for C1);
    - the matching `.sq` `CREATE` statements;
    - foreign keys off plus `foreign_key_check`, per backend/persistence.md.
- Test doubles are hand-written (`Fake*` / `Recording*` / `Noop*`). Test names follow
  `method_state_expectation`.
- **Never adapt production code to fit a fake or to save test churn. Fix the tests.**
- Linting:
    - check edits with the IDEA MCP `lint_files` when it is available;
    - Gradle is for test runs: `./gradlew :core:jvmTest --tests '<pattern>'`;
    - the whole suite runs at the end of each module: `./gradlew :core:jvmTest :composeApp:jvmTest`.
- Public API:
    - new public types are added to `PublicApiSurfaceTest`'s whitelist in the same step;
    - GUI-facing types are also added to `GuiApiBoundaryTest` when the GUI uses them.
- Same-change doc rule. Every step that changes behaviour updates the doc it lands in:
    - `docs/guide.md` §4 ownership rows and §8 not-done list;
    - `docs/message-storage.md` §2;
    - `docs/room events.md`;
    - `docs/file/*`;
    - `docs/gui-api.md`.

  The step lists which.
- Commits: only when the owner asks, each step its own commit.

## Shared vocabulary introduced across modules

Defined once, in the step that first needs it:

| Type                                                                                                                      | Where                                                     | First step        |
|---------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------|-------------------|
| `MetadataEntry(key, value: String?)`, `MediaRef(...)`, `MediaEntry(key, ref: MediaRef?)`, `MetadataBounds` constants      | `protocol/envelopes/MetadataEntries.kt`                   | A1                |
| `MetadataSubject` (`Account` / `Space` / `Room`)                                                                          | `orchestrator/metadata/MetadataTypes.kt`                  | A3                |
| `metadata_entries`, `media_refs` tables + `MetadataRepository`                                                            | `Metadata.sq`, `orchestrator/store/MetadataRepository.kt` | A3                |
| `DagPayloadType.REACTION(5)`, `PIN(6)`, `messages.authorization`                                                          | protocol / `Message.sq`                                   | B1, B3            |
| `SpaceId`, `SpaceClaim`, `RoomType.SPACE_CONTROL`, `DagPayloadType.SPACE_EVENT(7)`, `MessagePayloadFamily.SPACE_OFFER(3)` | protocol                                                  | C1.1, C1.6, C1.14 |
| `orchestrator/fold/seal/` (driver + kernel), `orchestrator/fold/membership/`                                              | orchestrator                                              | C1.4, C1.5        |

## Owner review checkpoints

1. After A: a profile edit round-trips between two desktop nodes and the avatar arrives.
2. After B: reactions and standalone pins converge under concurrent toggles.
3. After C1.5: the kernel extraction leaves the room and global fuzzers green and unchanged.
4. After C1: the two-DAG evaluator fuzzer is green, and a closed space can be created,
   joined, read and kicked from between three nodes.
5. After C2 and C3: GUI walkthrough.
