# Code Review Report

**Date**: 2026-12-02
**Path**: /run/media/krzys/Dane/KRZYS/prog/kotlin/YapYap (uncommitted changes on `message-storage-redesign`: `git diff HEAD` + untracked files, `.claude/worktrees/` ignored)
**Scope**: all (quality, security, performance, best practices)
**Status**: ❌ Critical Issues

Reviewed against `docs/message-storage.md` (design of record for this change), `docs/guide.md` and `.maister/docs/standards/**`
(protocol/envelope, protocol/e2ee "decode bounds as protocol constants", global/validation, backend/persistence,
backend/concurrency, architecture/data-ownership, frontend/gui-boundary).

## Summary
- **Critical**: 1 issue
- **Warnings**: 4 issues
- **Info**: 9 issues

Overall the redesign is clean and matches its design doc: verbatim received bytes, `signedBytes()` used by both verifiers,
a bounded `DagFrame` body length, one projection function shared by insert and reprojection, FTS input never passed through as
FTS syntax, and a search visibility predicate that matches the room-page predicate. The critical finding is in the decoders
around it. Part of it is older code that this change moved into `DagFrame`.

---

## Critical Issues

### C1. Unbounded list allocation from remote length prefixes (SyncPayload confirmed, DagFrame too)
- **Location**:
  - `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/SyncPayload.kt:76-77` (`missingIds`, `knownIds`)
  - `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/DagPayload.kt:682` (`DagFrame.read`, `prevIds`). This file is touched by this change: the line moved from `readCommonHeader` into the new frame reader without gaining a bound.
- **Verdict on the SyncPayload question**: **Confirmed.** `List(reader.readInt()) { … }` is `MutableList(size, init)`.
  On the JVM/Android that runs `ArrayList<T>(size)`, which allocates `Object[size]` **before** the first element is read. The count is
  a raw signed 32-bit value from the peer, and nothing checks it against `reader.remaining`:
  - `0x7FFFFFF0` → `OutOfMemoryError: Requested array size exceeds VM limit`, which a payload of a few dozen bytes can trigger.
  - Values like `0x10000000` → the JVM really tries a 1–2 GB allocation, which puts the whole process (and every other coroutine) under memory pressure before
    `readMessageId()` fails with "Unexpected end of envelope".
  - Values ≥ 2^31 read as negative → `IllegalArgumentException` (harmless).
- **Why it matters beyond the allocation**: `OutOfMemoryError` is an `Error`, not an `Exception`. `RatchetSealer.decode`
  (`protection/envelope/RatchetSealer.kt:58-70`) catches only `Exception`, so the error escapes the "transactional ratchet decrypt"
  path and the receive pipeline instead of becoming `ProtectionException.InvalidEnvelope`/`DECODE_FAILED`. `DefaultDagEngine.structuralCheck`
  (`DefaultDagEngine.kt:373`) catches only `RuntimeException`. Any peer with an E2EE session (or a compromised device) can crash
  or stall a node with one SYNC request or one DAG node. It breaks protocol/e2ee "decode bounds as protocol constants" and
  global/validation "validate early". The design doc says "`bodyLength` is checked against the remaining bytes before anything
  is allocated", but in the same frame the header's `prevIds` count is not checked.
- **Recommendation**: add one bounded reader and use it everywhere a count prefixes fixed-size items. Use the same pattern that
  `readBodyV1` already uses for attachments and that `WireExtensions.read` uses:
  ```kotlin
  // ByteReader
  fun readMessageIdList(max: Int): List<MessageId> {
      val count = readInt()
      require(count >= 0) { "id count $count is negative" }
      require(count <= max) { "id count $count exceeds max $max" }
      require(count <= remaining / Uuid.SIZE_BYTES) { "id count $count exceeds the remaining frame" }
      return List(count) { readMessageId() }
  }
  ```
  Give `max` a protocol constant (for example `MAX_PREV_IDS`, `MAX_SYNC_IDS`) per the "four kinds of number" rule. Add negative codec
  tests (`decode_prevIdCountPastTheFrame_failsWithoutAllocating`, same for both SyncPayload lists), to match the existing
  `decode_bodyLengthPastTheFrame_failsWithoutAllocating`.
- **Same pattern elsewhere (not touched by this diff, same fix)**:
  - `protocol/envelopes/BootstrapHeader.kt:205` (`Intro.dagHeadTipIds`, behind the intro AEAD key).
  - `protocol/envelopes/SystemPayload.kt:186-190` (`Ping` room frontiers, outer count **and** nested tips). The router decodes these with
    `runCatching`, which swallows the OOM but still makes the allocation attempt.
  - `protocol/envelopes/RoomEventPayload.kt:68` (`RoomCreated.members`, reached from `structuralCheck`, so an `Error` gets past
    `catch (_: RuntimeException)`).
- **Fixable**: true (mechanical)

---

## Warnings

### W1. Migration 8 keeps pre-format DAG rows, but the new decoder cannot read them; its comment says they decode
- **Location**: `core/src/commonMain/sqldelight/org/yapyap/persistence/8.sqm:1-3`; `MessageRepository.kt:584-598` (`toRow`);
  `docs/message-storage.md` §1 intro and §2 last bullet
- **Description**: The node layout changed from `family | type | header | …` to `family | formatVersion | type | header | bodyVersion | bodyLength | …`.
  8.sqm only adds columns. Its comment says "Existing rows were all decoded; projection_version 0 makes the reprojector rewrite
  them", but no existing row decodes under the new codec. An old TEXT row even passes the format check, because its type byte is `1`,
  and then fails later. The design doc says older databases "were reset", but nothing resets them: there is no wipe in
  `DatabaseFactory`, and transient outbox/dedup rows that hold old-layout DAG envelopes are not cleared either, although §3 allows it. On a
  database that was not cleared by hand:
  - every room page, `findById` and search hit throws from `toRow`, which logs and rethrows;
  - `MessageReprojector` logs `MESSAGE_REPROJECTION_SKIPPED` for every row on **every** start;
  - queued outbox entries send old-layout bytes that peers reject.
  `MessageDecodeStateMigrationJvmTest` uses a payload of `X'00'`, so it never checks this.
- **Recommendation**: pick one and make code, comment and doc agree.
  (a) Make 8.sqm clear the DAG history and its dependents (`messages`, `message_parents`, `causal_hold`, `message_attachments`, `message_deliveries`,
  outbox/dedup rows, frontier/sync state), with the usual FKs-off plus `foreign_key_check`.
  (b) Or keep the "test databases are cleared by hand" policy: correct the 8.sqm comment and add a fail-fast check at startup, so an
  uncleared store errors clearly instead of failing row by row.
- **Fixable**: false (a policy choice)

### W2. Search `limit` (and the public `MessagingService.search` `limit`) is not validated
- **Location**: `MessageRepository.kt:496`, `DefaultMessagingService.kt:553`, `Message.sq:236`
- **Description**: In SQLite, a negative `LIMIT` means "no limit", so `search(q, limit = -1)` returns every matching row and decodes
  every payload. `limit = 0` silently returns nothing. This is a public GUI-API entry point.
- **Recommendation**: add `require(limit in 1..MAX_SEARCH_LIMIT)` in `DefaultMessagingService.search` (fail fast, global/validation).
- **Fixable**: true

### W3. The search visibility CTE computes every removed member's era across all rooms, on every query
- **Location**: `Message.sq:212-236` (`searchRenderable`, `removed`/`era` with `:roomId IS NULL`)
- **Description**: With no room filter, the recursive `era` CTE walks the full ancestor closure of every REMOVED member's removal
  node in every room, before the `MATCH` narrows anything. That is O(removed members × room history) per keystroke if the GUI searches as
  the user types. It is correct and in sync with `selectRenderablePageDesc`. The room-page version is scoped to one room, so it costs less.
- **Recommendation**: acceptable at the project's 20–40-user scale. Still, debounce in the GUI, or run the era test as a correlated
  `EXISTS` over only the matched rows, or materialize the era (for example a `member_era` table maintained by the room fold).
  At minimum, note the cost in the query comment.
- **Fixable**: false

### W4. Decoded `Text`/`GlobalEvent`/`RoomEvent` keep their wire truth in a hidden mutable field of a data class
- **Location**: `DagPayload.kt:128, 456, 512` (`private var received: ReceivedBytes?` set via `.also { … }` in `decode`)
- **Description**: `equals`/`hashCode` ignore `received`, so a decoded node and a locally built node with the same fields compare equal but
  `encode()`/`signedBytes()` return different bytes. That holds whenever an older decoder dropped something, which is exactly the case
  this design exists for. Any code that dedups, caches or compares `DagPayload`s by equality, and then encodes "the one it kept", can
  re-encode. The comment explains that `copy` drops it on purpose. Meanwhile `Opaque` uses byte equality, so the two node kinds
  follow different equality rules. The field is also a `var` on a shared value type.
- **Recommendation**: make the received bytes part of identity. Either move them into the constructor as a non-`copy`able
  wrapper (for example a sealed `Origin.Local | Origin.Received(bytes, signedLength)` that `withSignature` resets), or document
  in the `DagPayload` KDoc that equality is field equality and never wire equality. Add a test that a decoded node and its field-identical
  local twin are handled distinctly wherever payloads are deduplicated.
- **Fixable**: false (design trade-off)

---

## Informational

### I1. Every reprojector start re-logs undecodable rows and rescans them
- **Location**: `MessageReprojector.kt:43-70`
- A row that never decodes stays below the projection version, so every start finds it again and logs `MESSAGE_REPROJECTION_SKIPPED` again.
  This is fine for rare corrupt rows (store-don't-drop). Combined with W1 it floods the log. Consider one summary log with a count instead of one per row,
  or a `decode_state = 'CORRUPT'` marker. When every row in a page fails, the batch also opens a transaction and runs
  `DELETE … IN ()` for nothing. Skip `rewriteProjections` when `decoded` is empty.

### I2. Reprojector catch-and-log is hand-rolled
- **Location**: `MessageReprojector.kt:24-37`
- It is the right shape (cancellation rethrown, `Exception` caught). backend/concurrency asks for one shared catch-and-log shape.
  If a shared guard helper exists in core, use it. A batch failure also aborts the whole scan until the next start, which is acceptable
  and documented in the log message.

### I3. `MessageSearchQuery.fold` allocates a string per character
- **Location**: `MessageSearchQuery.kt:17-18`
- `text.lowercase().map { … }.joinToString("")` builds a `List<Char>` and then a new string. It runs for every inserted and reprojected
  message (body, thread name, file names). A `buildString(text.length) { for (c in lower) append(map[c] ?: c) }` does the
  same work without the boxed list.

### I4. Query splitting vs FTS5 `unicode61` token classes
- **Location**: `MessageSearchQuery.kt:43-44`
- The query splits at non-(letter | digit | Mn | Mc). By default, unicode61 treats `L* N* Co` as token characters, so private-use (`Co`) characters
  are inside tokens in the index but separators in the query, and `Me`/`Mc` handling can differ. This is unlikely to matter in practice.
  Consider matching the tokenizer's categories exactly, or setting `categories` explicitly in the FTS definition. Separately, the number of
  terms is unbounded: a very long paste becomes a large AND query. Capping terms (for example at 16) is cheap.

### I5. FTS5 availability on every target's SQLCipher build
- **Location**: `Message.sq` `message_fts`, `8.sqm`
- The JVM tests show FTS5 works on desktop. Mobile is not done yet, but the Android SQLCipher artifact must also be built with `SQLITE_ENABLE_FTS5`,
  or the schema and migration fail at open. It is worth one smoke test once Android persistence is wired.

### I6. `Opaque.withSignature` throws `UnsupportedOperationException`
- **Location**: `DagPayload.kt` (`Opaque.withSignature`)
- This is correct, since an opaque node is never re-signed, but it is a runtime trap on a sealed-interface method. Only the append path calls
  `withSignature`, and it only builds `Text`/events, so this is fine. A KDoc note on `DagPayload.withSignature` ("locally built nodes only") would
  make the contract explicit.

### I7. Opaque thread messages land in the main chat until reprojected
- **Location**: `MessageProjection.kt:59-66` (`threadRoot = null` for `Opaque`)
- A newer-version message posted inside a thread shows as an "Unreadable" row in the main chat, because its `thread_root` is unknown.
  After an upgrade it moves into the thread. This follows from the design (only the frozen header is readable) and could be
  mentioned in `docs/message-storage.md` §2.

### I8. GUI: import ordering and duplicated row header
- **Locations**: `MessageText.kt:39` (`FontStyle` import moved out of order), `RoomList.kt:55`, `MessageNotifier.kt:20` (out-of-order
  generated-resource imports); `UnreadableRow.kt:33-50` repeats `MessageRow`'s avatar/name/timestamp header (`MessageRow.kt:156-161, 248`).
- Run the formatter. Consider extracting a shared `MessageHeader(accountId, timestamp, showHeader, context)` composable
  (frontend/components: reusability, DRY).

### I9. `ReceivedBytes` copies on construct, on `encode()` and on `signedBytes()`
- **Location**: `DagPayload.kt` (`ReceivedBytes`, `encode()`)
- Defensive copying is correct for a `ByteArray` that callers could mutate. Each verification and each store or serve allocates the node again,
  which is negligible at frame sizes (≤ transport limit). Noted only for awareness.

---

## Checked and found correct
- `DagFrame.read`: `bodyLength in 0..remaining` is checked before `readBytes`, the body must be consumed exactly, there may be no trailing bytes after the signature,
  format version 1 is enforced, body version 0 is rejected, and event nodes with an unknown body version fail while TEXT nodes become `Opaque`, as the design specifies.
- `readEventBody`/`readByteArray`/`readNullableByteArray`/`readString`/`WireExtensions.read`/attachment count: every length is
  bounded by `readBytes`' remaining check or an explicit pre-check, so there is no unbounded allocation.
- Signature verification uses `signedBytes()` in both `DefaultDagEngine` and `DefaultGlobalEventProjector`. `encode()` returns the received bytes verbatim,
  so storage, sync and relaying never re-encode.
- FTS injection: user input reaches `MATCH` only as `"term"*` with terms limited to letters, digits and marks, so no quotes, operators or column filters survive.
  The query is parameterized.
- The search visibility predicate matches `selectRenderablePageDesc`: REJECTED excluded, ACTIVE authors shown, REMOVED authors shown only in their era. Rooms of type UNKNOWN are excluded
  as documented. Only readable TEXT rows are indexed.
- Data ownership: the projected columns, `message_attachments` and `message_fts` are written only in `DefaultMessageRepository`, only from
  `MessageProjection.of`, and inside the row's transaction. `guide.md`'s ownership table is updated in the same change.
- API surface: `MessageSearchHit` and `DecodeState` are on the `PublicApiSurfaceTest` whitelist. The new `MessageDisplayItem.Unreadable`
  breaks the GUI's exhaustive `when`s as frontend/gui-boundary intends, and all three are handled.
- Migration: columns are added `NOT NULL DEFAULT`, and the test checks the migrated shape against a fresh schema.

## Metrics
- Files analyzed: 44 (31 modified, 13 untracked)
- Max function length (new code): ~45 lines (`searchRenderable` SQL); Kotlin functions ≤ 30 lines
- Max nesting depth: 3
- Potential vulnerabilities: 1 critical class (unbounded length-prefixed allocation; 2 sites in touched decoders, 4 more outside the diff)
- N+1 query risks: 0 (search decodes rows returned by one statement; reprojection runs one transaction per 200-row batch)

## Prioritized Recommendations
1. **C1**: bound every count-prefixed list before allocating (`DagFrame` `prevIds`, both `SyncPayload` lists, then Bootstrap
   `Intro`, `Ping` frontiers, `RoomCreated.members`) with protocol-constant maxima and negative codec tests. Consider also catching
   `Throwable` minus `CancellationException` around remote decode, so an `Error` can never take down the receive pipeline.
2. **W1**: make 8.sqm and the design doc agree about pre-format rows: clear them in the migration, or fail fast at startup and fix the comment.
3. **W2**: validate `limit` in `MessagingService.search`.
4. **W4**: decide whether decoded nodes compare by wire bytes or by fields, and make `Text`/events consistent with `Opaque`.
5. **W3, I1–I9**: the performance and polish items above, at your discretion.

---

## Resolution

Fixed on the uncommitted `message-storage-redesign` tree. `./gradlew :core:jvmTest :composeApp:jvmTest`: BUILD SUCCESSFUL (full suites).

- **C1 fixed.** `ByteReader.readMessageIdList(max)` and `readCount(max, minItemBytes)` check count >= 0, count <= max and count <= remaining / item size before allocating. Applied to `SyncPayload.Request` (both lists), `DagFrame` `prevIds`, `Intro.dagHeadTipIds`, `Ping` (room count and nested tips) and `RoomCreated.members`. No other `List(reader.read...)` site exists in `core/src/commonMain`. Bounds are protocol constants in `ByteReaderWriter.kt`: `MAX_WIRE_ID_LIST` = 256, `MAX_PING_ROOMS` = 1024, `MAX_ROOM_CREATED_MEMBERS` = 1024. Senders are capped at the same bounds: `DefaultDagEngine.append` (`prevIds`; surplus tips merge in later), `DefaultFrontierSnapshotProvider` (rooms and tips), `PendingSyncRepository.buildSyncRequest` (`knownIds`), both `Intro` producers, and `RoomCreated` rejects more than 1024 initial members at construction. New `DecodeBoundsTest` covers huge, negative, over-max and past-the-frame counts at the reader and at every site. Not done: the suggested `Throwable` catch around remote decode.
- **W1 documented.** The `8.sqm` comment now says pre-release databases written before node format 1 must be reset by hand, because their DAG rows do not decode. `docs/message-storage.md` says the same and states that nothing resets them. No startup fail-fast check was added.
- **W2 fixed.** `limit` must be in 1..200 (`MessageSearchQuery.MAX_LIMIT`), checked in `DefaultMessagingService.search` and `DefaultMessageRepository.searchRenderable`. Tests: service test with the fake, JVM test with the real repository.
- **Info 4 fixed.** `MessageSearchQuery.MAX_TERMS` = 16; `terms` stops there. Tests added.
- **W3 fixed.** The `removed` CTE in `searchRenderable` is restricted to rooms that hold an FTS match, so the era walk is not run for every removed member in every room. Visibility is unchanged: a hit's room is always in that set. `MessageSearchJvmTest` passes unchanged, apart from the added limit test.
- **W4 documented.** KDoc on `DagPayload` says equality is field equality, not wire equality (received bytes are excluded), and why `Opaque` compares bytes. The design trade-off itself is unchanged.
- **Info 6 documented.** `withSignature` KDoc: for locally built nodes only; `Opaque` is never re-signed. `Opaque` KDoc updated.
- **Info 1 fixed.** The reprojector logs one `MESSAGE_REPROJECTION_SKIPPED` summary per run (count plus first 5 ids), and skips `rewriteProjections` when a batch has nothing to rewrite.
- **Info 3 fixed.** `MessageSearchQuery.fold` uses `buildString`.
- **Info 7 and Info 5 documented** in `docs/message-storage.md` (§2 and §5).
- **Info 8 fixed.** Import order corrected in `MessageText.kt`, `RoomList.kt` and `MessageNotifier.kt`. `UnreadableRow` now uses the shared `MessageHeader(accountId, timestamp, name, context, callbacks)` from `MessageRow.kt`. The author name in an unreadable row is now clickable like a normal row's.
- **Info 2 and Info 9 skipped.** Info 2 is acceptable as is, and Info 9 is noted for awareness only.
