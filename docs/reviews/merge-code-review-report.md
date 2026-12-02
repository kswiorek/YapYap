# Code Review Report: e2ee-redesign + message-storage-redesign merge, migrations dropped

**Date**: 2026-12-02
**Path**: /run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap (`git diff ac70b5c5..HEAD`; HEAD = merge `0f10300a`)
**Scope**: all (quality, security, performance, best practices)
**Status**: ❌ Critical Issues

Reviewed against `docs/guide.md` (§2, §4), `.maister/docs/INDEX.md` and the standards it points to (backend/persistence,
architecture/data-ownership, protocol/e2ee, global/documentation, global/error-handling, testing/governance-tests).
Most attention went to the merge itself (`git show --remerge-diff 0f10300a`: `DatabaseInitializer`, the deleted `.sqm`
files and `*MigrationJvmTest`, `LoggingTypes`, the `docs/guide.md` conflict, `docs/message-storage.md`, `docs/e2ee.md`) and
to where the two branches meet: `.sq` files, `DatabaseFactory` adapters, `NodeGraph`/`VaultGraph` wiring,
`PublicApiSurfaceTest`, `ArchitectureTest`, and the guide's §4 ownership table. Findings that the two earlier reviews
already resolved are not repeated.

## Summary
- **Critical**: 1 issue
- **Warnings**: 5 issues
- **Info**: 7 issues

The code side of the merge is clean. `DatabaseFactory` has adapters for every new column of both branches
(`crypto_session_generations`, `one_time_prekeys.reserved_for`, `peer_one_time_prekeys`, `signed_prekeys.status/*_at`,
`messages.decode_state`). `NodeGraph` builds the e2ee maintenance after the global projector and starts the reprojector
before the router. `PublicApiSurfaceTest` lists `SignedPreKeyStatus`, `OpkStatus`, `DecodeState` and `MessageSearchHit`.
`ArchitectureTest`'s `queryOwners` needs no change (no new `.sq` file). The `LogEvent.DATABASE_MIGRATED` removal leaves no
dangling reference. The guide §4 conflict was resolved correctly: both branches' rows are kept.

The critical finding concerns the mechanism that replaced migrations. Without `.sqm` files, SQLDelight's
`Schema.version` is fixed at **1**, so the "refuse any other schema version" check cannot detect any future `.sq` edit.

---

## Critical Issues

### C1. The schema-version check cannot see `.sq` changes: `Schema.version` is permanently 1
- **Location**: `core/src/commonMain/kotlin/org/yapyap/persistence/DatabaseInitializer.kt:22-39`;
  generated `YapYapDatabaseImpl.Schema.version` (`get() = 1`, `migrate` is a no-op); `docs/guide.md:209-212`;
  `docs/message-storage.md:44-45`
- **Description**: SQLDelight sets the schema version to (highest `.sqm` number + 1). With every `.sqm` deleted, the value
  is 1 and editing a `.sq` file never changes it. The guide now says "schema changes edit the `.sq` files directly, and the
  database initializer refuses a store written by any other schema version". The second half is only true for stores written
  before this merge (`user_version` 7, 8, 9 or 10). From now on, a store created by build N and opened by build N+1 with a
  changed `.sq` has `user_version = 1 == schema.version`, so it is accepted without any check.
- **Risk**: The failure is silent, not a clean refusal. Generated `SELECT *` mappers read columns by **position** (the
  e2ee review relied on this when it checked rebuilt column order). If a column is inserted or reordered, an existing store
  is read with shifted columns. Two adjacent `TEXT` columns, or `INTEGER`s such as the `*_epoch_seconds` columns, can swap
  without any exception, and the result is written back by folds and stores. A dropped or added column fails later at query
  time ("no such column") on an arbitrary code path rather than at open. Testers carry stores across builds, and the guide
  now tells contributors this path is safe. That is why this is critical even before release.
- **Second, later hazard**: when migrations return, numbering starts again from `1.sqm`, and `schema.version` will pass
  through 7, 8, 9, 10 again. A pre-merge store at one of those `user_version`s (still on a tester's disk) would then be
  accepted as current, or "migrated" by files written for the merged shape.
- **Recommendation**: Stop deriving store identity from SQLDelight's migration count while there are no migrations. Either:
  1. **Schema fingerprint (preferred, no manual step)**: at open, compare the store's
     `SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY name` with the same query
     on an in-memory database where `Schema.create` was just run, or with a SHA-256 of that text stored in a one-row
     `schema_meta` table or `PRAGMA application_id`. Refuse on any difference. This catches every `.sq` edit and needs no
     discipline.
  2. **Manual revision with a guard**: keep a `SCHEMA_REVISION` constant in `DatabaseInitializer`, write
     `user_version = SCHEMA_BASE + SCHEMA_REVISION` with `SCHEMA_BASE` above 10 (e.g. 100), and add a jvmTest that
     snapshots the generated create SQL (hash) next to the revision. The test fails when the schema changes without a bump.

  Both options also fix the "numbering restarts at 1" hazard. Then make guide §4 and `message-storage.md` §2 describe what
  the check really compares.
- **Fixable**: false (design choice between the two options; each is small)

---

## Warnings

### W1. A refused store surfaces as a generic `Failed`, leaks the open driver, and its prekey keyring slots survive the reset
- **Location**: `DatabaseFactory.kt:46-48` (driver created, `initialize` throws, driver never closed);
  `DatabaseInitializer.kt:36-39` (`check` → `IllegalStateException`); `VaultGraph.kt:117`;
  `DefaultOrchestrator.kt:93, 117-124, 215`; `DefaultNodeAssembler.storeReset` (vault == null →
  `collectKeySlots = { emptyList }`)
- **Description**: With this merge, refusal is the designed path that every existing dev device takes once. Three things
  go wrong on it:
  1. The `SqlDriver` opened in `createConnection` is never closed when `initialize` throws. Each "Retry" on
     `FailureScreen` opens another one. On Linux the wipe still deletes the file, but on Windows an open SQLite/SQLCipher
     handle makes `LocalStoreReset.wipe` fail with "Could not delete … (still open by another program?)".
  2. `openVault` throws, so `session` stays null and `storeReset(null)` cannot enumerate the dynamic `spk-*`/`opk-*`
     keyring slots (`VaultGraph.prekeySlots`). Only well-known slots are deleted. After the e2ee redesign each device holds a
     pool of OPKs plus rotated SPKs, so all of those private-key entries stay in the OS keyring as orphans.
  3. The state is `Failed(IllegalStateException)`, not a typed reset reason. The GUI shows the core's English string
     ("clear the app's data"), although display strings are a GUI concern (frontend/gui-boundary) and global/error-handling
     asks for typed failures at boundaries. `BootDiagnosis.ResetRequired` exists for this case.
- **Recommendation**: In `createConnection`, close the driver when `initialize` throws (`try { … } catch (e: Throwable) {
  driver.close(); throw e }`). Make the refusal typed (e.g. a `SchemaMismatch` exception, or a result that `VaultGraph`
  turns into `ResetRequired(ResetReason.INCOMPATIBLE_STORE, …)`). Before the wipe, read `spk_id`/`opk_id` from the
  refused store with raw SQL, since those columns exist in every past schema, so its keyring slots are deleted too.
  Alternatively, record those ids somewhere the reset can read without the schema.
- **Fixable**: true

### W2. The refusal path has no test
- **Location**: deleted `DatabaseInitializerMigrationJvmTest` (it covered create, up-to-date and migrate with a
  `FakeSchema`); remaining coverage is `PersistenceContractsJvmTest:57` and
  `JvmEncryptedDriverFactoryIntegrationTest:45` (only `user_version > 0` after create)
- **Description**: The new behaviour of `DatabaseInitializer` is the only thing between a stale store and silent misreads
  (C1), and no test pins it: new store → created and `true`; same version → `false` with nothing created; any other
  version → refused, with the store left untouched (`user_version` and tables unchanged). The deleted test's `FakeSchema`
  pattern fits all three cases directly.
- **Recommendation**: Add `DatabaseInitializerJvmTest` with those three cases, plus the fingerprint or revision case that
  the C1 fix introduces (testing/governance-tests: negative-test discipline).
- **Fixable**: true

### W3. Binding standards still require a migration for every schema change
- **Location**: `.maister/docs/standards/backend/persistence.md:7-31` ("Every schema change ships with a migration";
  persistence holds "migrations (`.sqm`)"); `.maister/docs/INDEX.md:281`; `.maister/docs/project/tech-stack.md:64-65` and
  `.maister/docs/project/architecture.md:122-123` ("6 numbered migrations"); `docs/file/design.md:1233-1234`
  ("arrives on existing stores through `6.sqm`. Every schema change ships with a migration (guide §4)")
- **Description**: The merge updated guide §2 and §4 but not the documents derived from them. The persistence standard
  quotes the old guide rule verbatim as its evidence. global/documentation says a code/doc disagreement is a bug and doc
  updates belong in the same change. CLAUDE.md tells assistants to ground themselves in these standards, so the next
  assisted schema change will try to write a `.sqm`.
- **Recommendation**: Rewrite the persistence standard's first rule to match guide §4 (no migrations for now; `.sq` is the
  whole schema; the store is refused and cleared on mismatch, per C1's fixed wording). Update the INDEX entry, the
  tech-stack/architecture counts and `file/design.md` §9 in the same change (`/maister:standards-update`).
- **Fixable**: true

### W4. The E2EE standard and its test matrix still describe the removed epoch / OPK-offer model
- **Location**: `.maister/docs/standards/protocol/e2ee.md:8-21, 60-90, 103-133` (epoch 1/2, `createEpoch2AsInitiator`,
  canonical row per `(peer, sessionEpoch)`, epoch-2 SPK pin, OPK `ALLOCATED → OFFERED → CONSUMED` with offer binding);
  `.maister/docs/standards/testing/governance-tests.md:45-49` ("epoch-2 upgrade/binding/re-offer",
  `epoch2_bootstrap_rejectsMismatchedSignedPreKeyId`); `.maister/docs/INDEX.md` E2EE entry ("optional in-band 4-DH upgrade",
  "OPK lifecycle"); `.maister/docs/standards/backend/events.md:226, 237` (`one_time_prekeys` listed as a local-only table
  the fold preserves, while `docs/global events.md` §7 now names only `signed_prekeys`);
  `.maister/docs/standards/architecture/data-ownership.md:22` (excerpt has no `peer_one_time_prekeys`,
  `crypto_session_generations` or `message_fts`)
- **Description**: The e2ee-redesign branch deleted `Epoch2Upgrade.kt`, `OpkOfferBinding.kt`, `OpkRepository` and the
  epoch columns, and it rewrote `docs/e2ee.md`. Its review did not cover the `.maister` standards, and they still state the
  old model as binding rules and required tests. This is the same drift as W3, on the security-critical layer.
- **Recommendation**: Regenerate `protocol/e2ee.md` and the E2EE test-matrix section from the current `docs/e2ee.md` (one
  lane per peer, `sessionGeneration` high-water mark, SPK rotation through `SET_SIGNED_PRE_KEY`, OPKs reserved per peer).
  Fix the events and data-ownership excerpts.
- **Fixable**: true

### W5. `crypto_session_generations` has no row in guide §4's ownership table
- **Location**: `docs/guide.md:179` (crypto row lists `crypto_sessions`, `crypto_session_skipped_keys`, `one_time_prekeys`,
  `peer_one_time_prekeys`); table defined at `Crypto.sq:121`
- **Description**: guide §4 says "Adding a table means adding a row here and an owner there in the same change." The table
  came from the e2ee branch's W5 fix (initiator generation high-water mark). It survived the merge-conflict resolution in
  the same row without being added. `ArchitectureTest` cannot catch this, because it checks `*Queries` owners, not table
  names.
- **Recommendation**: Add `crypto_session_generations` to the crypto row (writer: the session manager).
- **Fixable**: true

---

## Informational

### I1. Schema creation is not atomic
- **Location**: `DatabaseInitializer.kt:25-27`
- `schema.create` and `setUserVersion` run in autocommit. A crash, or a failure part-way (for example a driver without
  FTS5, per `message-storage.md` §5), leaves tables in place with `user_version = 0`. The next open runs `create` again and
  fails on "table already exists". This predates the merge, but it is now the only initialization path, and the e2ee
  review's W4 transaction went away with `migrate`. Wrap both in one `TransacterImpl(driver).transaction { }`. SQLite DDL,
  including `CREATE VIRTUAL TABLE … fts5`, is transactional.

### I2. `setForeignKeys(enabled)` is now only called with `true`
- **Location**: `DatabaseInitializer.kt:20, 65-72`
- The `enabled = false` caller left with the migration branch. Inline it as `PRAGMA foreign_keys = ON`
  (global/minimal-implementation, no dead code).

### I3. `DEFAULT 'DECODED'` / `DEFAULT 0` on `messages` only serve migrations that no longer exist
- **Location**: `Message.sq:46, 49`
- `insertMessage` always binds `decode_state` and `projection_version`, so on a freshly created schema the defaults are
  never used. They are harmless, and they match `message-storage.md` §4's rule for future migrations ("new columns are
  added nullable / defaulted"). The risk is that a future insert that forgets the column gets `projection_version = 0`
  and is silently reprojected instead of failing. Consider dropping the defaults until migrations return, so the
  `NOT NULL` constraint catches an omission.

### I4. The reprojector does a full scan of `messages` on every start, including a store created moments earlier
- **Location**: `MessageReprojector.run`; `Message.sq:296-301` (`selectStaleProjections`); `NodeGraph.start`
- On a fresh schema every row is written at `CURRENT_PROJECTION_VERSION`, so the scan always finds nothing. Because there
  is no index on `projection_version`, each start still walks the whole `message_id` primary-key index once. This is
  cheap at the project's scale (20–40 people, design-constraints) and runs in the background, so it is noted only for
  awareness. If it ever shows up in a profile, an index on `(projection_version, message_id)` lets the scan stop
  immediately when nothing is stale.

### I5. A new global event kind is added inside body version 1; `message-storage.md` does not say how event kinds evolve
- **Location**: `GlobalEventPayload.kt` (`SET_SIGNED_PRE_KEY(7)`); `docs/message-storage.md` §2 ("a version bump is only
  for a layout change"; unreadable event bodies → `DECODE_FAILED`)
- The merged tree contains the first case of the rule: a node that predates the e2ee redesign rejects every
  `SET_SIGNED_PRE_KEY` node with `DECODE_FAILED`, and the rotation publisher emits these periodically on the GLOBAL chain.
  This is harmless pre-fleet, since every device upgrades together. Add one sentence to §2 saying that a new event *kind* is
  not a body-version bump and that older devices reject it by design, so the next event author does not have to work it
  out again.

### I6. `NodeGraph` imports out of order
- **Location**: `NodeGraph.kt:7-15` (`crypto.identity.DefaultSignedPreKeyRotation` and
  `crypto.store.DefaultOneTimePreKeyStore`/`DefaultPeerOneTimePreKeyStore` inserted before `crypto.e2ee.manager`;
  `runtime.identity.SignedPreKeyPublisher` before `onboarding`). Run the formatter (global/coding-style).

### I7. Historical docs still name deleted migration files and tests
- **Location**: `docs/file/orchestrator-cleanup.md:315-546`, `docs/file/cleanup.md:194-196, 542, 606`,
  `docs/file/code-review-report.md:171-174, 297, 325`, `docs/envelope-redesign.md:17` and
  `.maister/docs/standards/protocol/envelope.md:124, 135` ("`6.sq` remains the whole migration"),
  `docs/e2ee-key-lifecycle-plan.md:13-14, 58-63, 138-144, 213`.
- These are review or plan records, so leaving them is reasonable. The two places that read as current rules are
  `envelope-redesign.md:17` (the design of record) and its mirror in the envelope standard. Reword those two as history.

---

## Earlier review findings: status after the merge
- **message-storage W1** (pre-format DAG rows kept by 8.sqm; "no startup fail-fast check was added"): **resolved for
  pre-merge stores**. Every such store has `user_version` 7–10 and is now refused at open. Within C1's limits, this is the
  fail-fast check the review asked for.
- **message-storage I5** (FTS5 on every platform): still open, as documented. The doc wording was correctly updated to
  "the schema fails at open".
- **e2ee W4** (non-atomic table-rebuild migrations) and **e2ee I7** (8.sqm active-row assumption): **moot**, since the
  migrations are gone. The create path has the analogous gap (I1).
- No other finding from either report is present again in the merged tree.

## Checked and found correct
- `DatabaseFactory`: every adapter-bearing column of the merged `Crypto.sq`, `Identity.sq` and `Message.sq` has an adapter.
  The removed `devices.current_signed_prekey_id` adapter is gone. The project compiles, and SQLDelight would fail on a
  missing or extra adapter.
- `VaultGraph.prekeySlots` uses `DefaultOneTimePreKeyStore.ids()`; the `OpkRepository` removal is complete (no references).
- `NodeGraph`: the maintenance scheduler is built after `globalEventProjector` (needed by `SignedPreKeyPublisher`).
  `CryptoPeerLocks` is shared between the session manager and `CryptoMaintenance`. `MessageReprojector` starts before the
  router, and every ingest after that writes current projections, so there is no ordering dependency between the two
  branches' start-up work.
- `PublicApiSurfaceTest`: the shared-internal vocabulary has both branches' column enums (`SignedPreKeyStatus`,
  `OpkStatus` moved, `DecodeState`), and the GUI tier has `MessageSearchHit`. No duplicate entry after the merge.
- `ArchitectureTest.queryOwners`: unchanged and still complete (17 `.sq` files, no new one).
- `SetSignedPreKey.decode` uses bounded `readByteArray(MAX_KEY_BYTES)` and `requireFullyRead`, consistent with
  message-storage's decode-bounds work (C1 of that review). The fold verifies the SPK binding separately from the node
  signature, and the node signature uses `signedBytes()`.
- `docs/guide.md` §4 conflict resolution keeps the e2ee writers (rotation, one-time prekey stores, maintenance forgetting
  banned peers) and the message-storage writers (`message_fts`, reprojector). Only W5's missing table is absent.
- `docs/e2ee.md` test table: the `CryptoSessionLaneMigrationJvmTest` row was removed with the test. No other doc names a
  deleted `*MigrationJvmTest` as current.
- No leftover `.sqm`, `migrate`, `foreign_key_check` or `DATABASE_MIGRATED` in production code. No orphaned test fixtures:
  `SingleConnectionJdbcDriver` is production code, and every `JvmSqlitePersistenceFixtures` helper is still used.

## Metrics
- Files analyzed: ~45 in depth (merge resolution, persistence, wiring, `.sq` files, API-surface and architecture tests,
  docs/standards); 157 files in the range scanned by stat
- Max function length (changed production code): ~30 lines (`DatabaseInitializer.initialize`); `DatabaseFactory.createConnection` is a long adapter list (pre-existing shape)
- Max nesting depth: 2 (changed code)
- Potential vulnerabilities: 0 security (C1 is a data-integrity issue)
- N+1 query risks: 0

## Prioritized Recommendations
1. **C1**: replace the SQLDelight-version check with a schema fingerprint (or a guarded manual revision above 10), and make
   guide §4 / `message-storage.md` §2 describe it accurately.
2. **W2**: add `DatabaseInitializerJvmTest` (create / same / refuse / fingerprint changed).
3. **W1**: close the driver on refusal, make the refusal a typed `ResetRequired`, and clear the refused store's prekey slots.
4. **W3 + W4**: bring `.maister/docs/standards` (persistence, protocol/e2ee, testing matrix, events, data-ownership) and
   INDEX/project docs in line with the merged code.
5. **W5**: add `crypto_session_generations` to guide §4.
6. **I1–I7** at your discretion. I1, the atomic create, is two lines.
