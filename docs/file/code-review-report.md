# Code Review Report

**Date**: 2026-11-30
**Path**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/file/` (primary), `orchestrator/runtime/file/` (primary), adjacent: `routing/file/`, persistence (`File.sq`, `FileTransfer.sq`, `Message.sq`, `PendingFilePull.sq`), `runtime/message` send path
**Scope**: all (quality, security, performance) — primary emphasis on code quality
**Status**: ⚠️ Issues Found (no critical issues; a handful of warnings, all small and localized)

## Summary

- **Critical**: 0
- **Warnings**: 5
- **Info**: 8

The orchestrator side of the file branch is in good shape. The cleanup recorded in
[`orchestrator-cleanup.md`](orchestrator-cleanup.md) is genuinely landed in the code (see
"Cleanup-doc verification" below), the architecture rules hold (no routing vocabulary leaks, single
writers behind read-only readers, ports used in the sanctioned direction), and the test suite —
including governance — followed the renames. What follows are quality nits and two small
robustness/doc-agreement gaps; none of them block the cleanup.

## Critical Issues

None found. Specifically checked and clean:

- **Path traversal**: `FileId` is a fail-fast typed id (`protocol/FileIds.kt:11-18`, 64 lowercase hex
  chars, `require`-validated), and every on-disk name is derived from it — `ReceivePaths.part`
  (`receive/ReceivePaths.kt:11`), `FileStore.finalPath` (`FileStore.kt:241`), the tmp prefix
  (`FileStore.kt:137`). User-controlled `fileName`/`mimeType` are never used in paths; they are
  display metadata only, capped and trimmed before hashing (`OutgoingAttachments.kt:276-295`).
- **No injection surfaces**: all SQL goes through SQLDelight generated, parameterized queries; no
  string concatenation into queries anywhere in the reviewed stores.
- **No secrets in code**, no `eval`, no unauthenticated surface (this is library-internal code wired
  by the composition root).

## Warnings

### W1. Coverage arithmetic: "walk sorted ranges extending a cursor" exists three times in `Coverage.kt`

**Location**: `orchestrator/file/receive/Coverage.kt:50-61` (`extendsPrefix`'s private `prefix`),
`:64-72` (`drainPlan`), `:79-94` (`heldCoverage`'s advance loop)

The cleanup's own Point 9 rule was *"read, hash and write loops written once"* — and the byte-IO
loops were indeed collapsed to one (`FileIds.hashRange`, `PositionedHandle.readFully`). But the
*coverage* walk — "given sorted ranges and a cursor, how far does the contiguous prefix reach?" —
survives in three shapes in one 109-line file:

- `drainPlan`: single forward pass. Correct and O(n log n).
- `extendsPrefix`: the same walk, written again as a local `prefix()` helper, executed twice.
- `heldCoverage`: an `advanced`-flag `while` loop that rescans the entire sorted list once per
  extension — O(n²) where a single pass (identical to `drainPlan`'s) suffices, because the list is
  already sorted.

The advance phase of `heldCoverage` is literally `drainPlan(p, staged).newP`:

```kotlin
// Coverage.heldCoverage, replacing the while loop:
val cursor = drainPlan(p, staged).newP
```

`extendsPrefix(p, staged, added)` likewise reduces to
`drainPlan(p, staged + added).newP > drainPlan(p, staged).newP`. The quadratic rescan is bounded in
practice (staged rows are capped by `maxStagedBytes` / the 64 KiB chunk floor), so this is a
quality/duplication finding rather than a live performance problem — but the cleanup's own standard
says this shape of duplication should not survive a pass whose explicit goal was dedupe.

**Severity**: Warning · **Category**: quality (with a performance tail) · **Fixable**: true

### W2. `heldCoverage`'s fragmentation fallback reports a different prefix than the normal path

**Location**: `orchestrator/file/receive/Coverage.kt:101`

```kotlin
if (missing.size >= cap) return FileCoverage(p, emptyList())
```

The normal path computes missing ranges *beyond `cursor`* — the prefix advanced over durable staged
rows. The cap fallback returns `FileCoverage(p, …)` — the *committed* P, silently discarding the
staged prefix the loop just walked. Two readings:

- **Intentional conservatism**: staged bytes are durable but not yet block-verified, so the degraded
  path only claims verified bytes. Defensible — but then "degrades to contiguous-only" in the KDoc
  (and in `routing/file/port/FileRequestSource.kt:13`) is ambiguous about *which* contiguous prefix,
  and the code deserves the one-line comment saying "unverified staged bytes are not claimed here".
- **Oversight**: in that case a REQUEST built from the degraded coverage re-fetches `[p, cursor)` —
  bytes this device already holds staged — for the whole remainder of the transfer.

Both readings are *correct* (duplicates are dropped at ingest; a later mismatch rewinds and
re-requests), so this is not a bug in the protocol sense — but the code says one thing and its own
KDoc says another, and the project's documentation standard treats code/doc disagreement as a bug.
Either add the clarifying comment or return `FileCoverage(cursor, emptyList())`.

**Severity**: Warning · **Category**: quality (doc/code agreement) · **Fixable**: true

### W3. Stale KDoc: "Copies are quota-managed" — this cleanup deleted the quota

**Location**: `orchestrator/file/FileDescriptor.kt:7`

```kotlin
/**
 * Where the bytes live (design §10). Copies are quota-managed and removed with their bytes;
 * references are never deleted, only unindexed.
 */
public enum class FileStorage { … }
```

§2.1.4 of the cleanup removed `FileQuota`, `enforceQuota`, `storeQuotaBytes`, `EVICTED` — confirmed
gone from `OrchestratorConfig`, `File.sq` and the engine. This KDoc is the leftover: copies are *not*
quota-managed any more; they live until the user deletes them. Per `.maister`
`standards/global/documentation.md` ("code/doc disagreement is a bug") this line should have been
rewritten with the delete (§2.1.6). One-line fix:

```kotlin
/**
 * Where the bytes live (design §10). Copies are owned by the store and removed with their bytes;
 * references are never deleted, only unindexed.
 */
```

While in that file: the class KDoc above it ("Permanent store index entry … Keys are per transfer
and never stored here") still reads correctly against the current schema.

**Severity**: Warning · **Category**: quality (doc drift) · **Fixable**: true

### W4. `FileStore.importCopy`: crash between the move and the descriptor upsert leaks store bytes forever

**Location**: `orchestrator/file/FileStore.kt:147-159`

```kotlin
files.move(tmp, final)          // bytes now live at the final path, no descriptor row yet
moved = true
files.syncDirectory(final)
…
descriptors.upsert(copy)        // crash before here → final bytes with no row
```

The receive side repairs exactly this class of leftover: `ReceiveEngine.deleteOrphanParts`
(`receive/ReceiveEngine.kt:325-332`) sweeps `incoming/` for `.part` files no active receive owns. The
store directory has no analogue:

- `cleanTmp` only removes `tmp-` prefixed files (`FileStore.kt:243`);
- the startup pass (`OutgoingAttachments.runStartupPass`) deletes descriptors *no message
  references* — it requires a descriptor row to exist (`selectUnreferencedFileDescriptors`,
  `File.sq:38`);
- nothing sweeps final-path bytes whose descriptor row never landed.

So a crash in this small window leaves a permanent orphan in the store directory (one file's worth of
bytes, per crash). Low probability, small impact — but the cleanup's own theme was "the store owns
its directory" (§2.7) and crash repair was systematically closed elsewhere (see the meticulous
ordering comments in `completeRow`/`adoptReceived`). Two cheap closures:

1. a startup orphan sweep of the store directory (files whose name is a valid `FileId` with no
   descriptor row), mirroring `deleteOrphanParts`; or
2. upsert the descriptor (SOURCE_LOST) *before* the move, letting the existing startup pass clean up
   a move that never happened.

**Severity**: Warning · **Category**: quality (crash-repair coverage gap) · **Fixable**: true

### W5. [Adjacent] Redundant index on `file_receive_chunks` doubles index maintenance on the hottest receive write

**Location**: `persistence/File.sq:133`

```sql
CREATE TABLE file_receive_chunks ( … PRIMARY KEY (file_id, start_offset) );
CREATE INDEX file_receive_chunks_file_idx ON file_receive_chunks(file_id);
```

Every query in the file filters by `file_id` alone (lines 116-131). SQLite implements the composite
primary key as a unique index whose leftmost column is `file_id`, so those queries already use it;
the separate single-column index duplicates that prefix and adds a second index write for every
staged chunk — the highest-frequency write the receive engine performs. Drop the extra index (and
its `6.sqm` line).

**Severity**: Warning · **Category**: performance · **Fixable**: true (amend the branch's `6.sqm`
per the no-new-migration-while-unmerged rule)

## Informational

### I1. `withFile` emits events under `NonCancellable` — a stalled collector back-pressures the engine's verbs

**Location**: `orchestrator/file/receive/ReceiveEngine.kt:826-837`

The lock is released *before* the events are emitted (good — no lock is held during the emit), but
`events.emit(event)` runs inside `withContext(NonCancellable)` with `extraBufferCapacity = 64`. If
the coordinator's collector stalls (DB contention), a verb on the ingest path suspends
uncancellably until the buffer drains — coupling chunk-ingest throughput to the coordinator's DB
speed. Event rate is low (drains happen per `fileCheckpointBytes`/interval, not per chunk), so this
is fine in practice, and dropping Progress events would be its own bug — but it is worth a line in
the class KDoc that this backpressure is deliberate, since the concurrency standard otherwise bans
slow work on shared paths.

### I2. Per-chunk handle churn in the fetch path

**Location**: `receive/PartWriter.kt:28-38`, used from `ReceiveEngine.appendBytes:571` and
`commitPrefix:648`

Each fetch append opens, writes, and closes the `.part`, and each checkpoint opens it again to
fsync. With the 64 KiB chunk floor this is measurable but not alarming; if profiling of large-file
pulls ever shows it, a per-receive cached handle (closed on completion/decline under the file lock)
is the shape of the fix. No action needed now — noted so it is on the record.

### I3. Redundant redeclaration of `PendingFilePullStore.find`

**Location**: `orchestrator/file/PendingFilePullStore.kt:35`

`find` is already declared (with the same KDoc contract) on `PendingFilePullReader`, which the store
interface extends. The `override suspend fun find(…)` redeclaration adds nothing; delete it.

### I4. Inconsistent equality treatment for `ByteArray`-carrying types

**Location**: `orchestrator/file/FileReceiveStore.kt:29-32` vs `:48-69`

`StagedRange` hand-writes `equals`/`hashCode` over its `plaintext`; `ReceiveManifest` (same file,
also carries `List<ByteArray>`) is a plain class, so the `data class FileReceiveRow` that embeds it
gets identity equality for the manifest component. Nothing currently compares rows by value in a way
that matters, but the asymmetry invites a future subtle bug. Either give `ReceiveManifest` the same
treatment or document why it may stay identity-compared.

### I5. Test-harness naming: `MessageId` used as a scratch-directory name

**Location**: `runtime/file/FileTransferServiceTest.kt:88`

```kotlin
val work = Path(SystemTemporaryDirectory.toString(), "yapyap-facade-${MessageId(Uuid.random())}")
```

`MessageId` is a domain type; using it to name a temp directory works (it renders as a UUID) but is
an odd reuse. `Uuid.random()` alone says the same thing with one fewer concept.

### I6. `selectDeletedFileDescriptors` re-parameterizes the constant it is named for

**Location**: `persistence/File.sq:34-35`, called from `FileDescriptorStore.kt:101`

The query takes a `status` parameter and every call site passes `FileDescriptorStatus.DELETED`. If
the status is not meant to vary, hardcode `WHERE status = 'DELETED'` in the query; if it may vary,
the name overpromises. Cosmetic.

### I7. [Adjacent] `DeliveryTracker`'s private `guarded(what, block)` is a hand-rolled catch-and-log

**Location**: `orchestrator/runtime/message/DeliveryTracker.kt:104`

The file cleanup replaced its catch-and-log copies with `logging`'s `guarded` and deliberately
deferred the core-wide sweep (TODO on `logging/Guarded.kt:11`, cleanup §6). This is one of the
deferred instances, listed only so the eventual sweep has it on its list — not new debt from this
cleanup.

### I8. [Adjacent] `startPushes` concurrency cap is a tracked TODO

**Location**: `orchestrator/file/OutgoingAttachments.kt:251-268`

Per-(file, member) guarded children with no overall cap; the code TODO and doc §2.6 agree this is
acceptable for now and may deserve a cap for large rooms. Already tracked — no action.

## Architecture & standards conformance (what was checked and passed)

- **Vocabulary separation**: no `sealId`/`transferId`/`BinaryEnvelope` anywhere in
  `orchestrator/file`. The `routing.file.port.*` imports are the sanctioned *lower-layer port*
  direction (routing declares its ports; the orchestrator implements them), and the
  `protocol.envelopes.*` imports are DAG/wire content types owned by protocol, not routing's
  envelope. `fileId` is the only grain the orchestrator names — verified across all 21 primary
  files.
- **Data ownership**: `file_descriptors` written only via `FileStore` (behind
  `FileDescriptorStore`), `file_receives`/`file_receive_chunks` only via the engine (behind
  `FileReceiveStore`), `pending_file_pulls` only via the coordinator (behind `PendingFilePullStore`)
  — each with a purpose-built read-only reader (`FileDescriptorReader`, `FileReceiveReader`,
  `PendingFilePullReader`). This is the cleanest part of the design.
- **Concurrency standards** (`standards/backend/concurrency.md`): `guarded` used consistently (12
  call sites, no hand-rolled copies left in the file packages); no stored scopes (`start(scope)` +
  job lists, structured children); locks guard planning only, I/O outside; per-file locks with
  use-counting that cannot leak remote ids (`acquireLock`/`releaseLock`); one global mutex exactly
  where a global fact is decided (space reservation).
- **Vocabulary standard**: sealed interfaces with exhaustive `when`s and no `else` on closed types
  (`DrainOutcome`, `PullNeed`, `FileReceiveEvent`, `FileEvent` handling in `onFileEvent`).
- **Coding style**: no star imports, no dead code found, `Default*` referenced only by wiring/tests,
  file-per-type for behavior, small vocabularies grouped sensibly.

## Cleanup-doc verification (`orchestrator-cleanup.md` vs the code)

Landed and matching the doc:

| Point | Claim | Verified |
|---|---|---|
| 1 (2.1.2) | Admission by pull row; `FILE_OFFER_UNWANTED`; early OFFER refused | ✅ `ReceiveEngine.offerVerdict:384-394` |
| 1 (2.1.3/2.1.4) | No TTL, no quota, no `origin_message_id`/`last_access_at`, no `EVICTED`/`CANCELLED` | ✅ `OrchestratorConfig`, `File.sq`, `FileReceiveStatus` |
| 2 | `OutgoingAttachments`/`DefaultOutgoingAttachments`, `prepare`/`confirm`/`release`/`startPushes` | ✅ |
| 3 | Per-file `PrepareResult`, `maxConcurrentImports` semaphore, frame-budget check before hashing | ✅ `OutgoingAttachments.kt:122-159`, `DefaultMessagingService.kt:302-318` |
| 4 | `OutgoingSends`, `outgoingSends`, `acknowledgeSend`, reports persist until acknowledged | ✅ `runtime/message/OutgoingSends.kt`, `MessagingService.kt` |
| 5 | One `FileSource`, `path_kind` column, `localFile(): FileSource?` | ✅ `FileSource.kt`, `File.sq:20`, `FileTransferService.kt:37` |
| 6 | Pushes after the fan-out, concurrent per pair | ✅ `DefaultMessagingService.sendText:507` |
| 7 | Store owns directory & layout in one place; `ReceivePaths` shrunk to `incoming/` | ✅ `FileStore.finalPath:241` |
| 8 | One `commitPrefix` tail, one no-space helper | ✅ `ReceiveEngine.kt:639-687` |
| 9 | `readFully` on `PositionedHandle`, one `hashRange`, `appendAt(sync)` | ✅ |
| 10 | One `pullNeed`; `GapMark`; `withLock` | ✅ `FilePullCoordinator.kt:171-186, 316-327` |
| 11 | `guarded` in `logging`, both layers switched, core-wide TODO | ✅ `logging/Guarded.kt:11-12` |
| 12 | `message_attachments.file_name/mime_type/total_bytes`; `selectFileSenders` join | ✅ `Message.sq:12-281` |
| 13/14 | `CANCELLED` gone; non-null `manifest` | ✅ |
| 15 | `downloadFile` on READY/IN_FLIGHT/STALLED is a no-op | ✅ `ReceiveEngine.reopen:218-231` |
| 16 | Pull umbrella renames, `FileUserControl`, `pending_file_pulls` | ✅ incl. `PublicApiSurfaceTest:125`, `FileMigrationJvmTest:30` |
| 2.3.3 | `MAX_ATTACHMENTS` removed; decoder bound from the format | ✅ `DagPayload.kt:130-131` |
| 2.1.6 | Delete order (markDeleted → cancel → drop receive), DELETED repair in `recover()` | ✅ `FilePullCoordinator.deleteFile:219-226`, `ReceiveEngine.recover:284-294` |
| 2.1.7 | `[File GUI]` TODO on `FileTransferService` | ✅ `FileTransferService.kt:20` |

Discrepancies found (both reported above): the stale "quota-managed" KDoc (W3) is drift *from* this
cleanup; and W2's fallback-vs-KDoc ambiguity. Everything else the doc claims about the code holds.

## Metrics

- Files analyzed: 26 primary (21 `orchestrator/file`, 2 `runtime/file`, test façade, plus
  config/wiring/persistence cross-checks) and ~8 adjacent files.
- Max function length: ~70 lines (`ReceiveEngine.ingestChunk`); `appendBytes` ~60. Both are linear
  state-machine narratives with crash-ordering comments — readable, and I would not mechanically
  split them, but they sit at the upper bound of the project's "focused functions" guidance.
- Max nesting depth: 4 (`offerVerdict`, `runFileSend`) — within limits.
- Longest constructor: `DefaultFilePullCoordinator`, 11 parameters — idiomatic for this codebase's
  composition-root injection; noted, not flagged.
- Potential vulnerabilities: 0. N+1 query risks: 0 (all list reads are single statements; per-row
  re-reads under locks are freshness re-checks, deliberate).

## Prioritized Recommendations

1. **W3** — delete the "quota-managed" sentence from `FileDescriptor.kt:7` (one line; doc/code
   agreement is a project bug class).
2. **W1 + W2** — rewrite `Coverage.heldCoverage`'s advance phase as `drainPlan(p, staged).newP`,
   collapse `extendsPrefix` onto it, and decide (with a comment) whether the cap fallback reports
   `p` or `cursor`.
3. **W5** — drop the redundant `file_receive_chunks_file_idx` in `6.sqm`.
4. **W4** — close the import-copy orphan-bytes window (store-dir orphan sweep at startup, or
   descriptor-before-move).
5. **I3, I4, I5, I6** — small hygiene items, one sitting each.

## Go / No-Go

**GO.** The cleanup's goal — clean, nice, readable — is met: ownership boundaries are crisp, the
duplicated mechanics the review targeted are genuinely gone, naming matches the agreed table, and
the crash-ordering comments make the hard parts (two-phase commits, idempotent repair) followable.
No critical or security issues. The warnings are small, localized, and none of them should take more
than an hour each; W1/W2 are the only ones that touch behavior, and only in a degraded
(fragmentation-cap) path.

## Standards-evolution suggestions

For the project's standards-update process (per AGENTS.md), two patterns from this review are
recurring enough to codify:

1. **"Coverage/interval arithmetic is single-sourced."** This cleanup already established "read,
   hash and write loops written once" (Point 9). The cursor-walk duplication in `Coverage.kt` shows
   the same rule should name *pure arithmetic* helpers explicitly — they are exactly the kind of
   small, obvious-looking logic that re-accumulates copies.
2. **"Every directory the app owns gets an orphan sweep."** `incoming/` has one
   (`deleteOrphanParts`); the store directory lacks it (W4). Making the rule a standard prevents the
   next storage layout from growing the same gap.
