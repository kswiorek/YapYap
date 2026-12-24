# Code Review Report

**Date**: 2026-12-11 **Path**: uncommitted changes on branch `servers` (plan A: docs/history/spaces/plan-A.md, account metadata
on GLOBAL)
**Scope**: all **Status**: ⚠️ Issues Found

## Summary

- **Critical**: 0 issues
- **Warnings**: 4 issues
- **Info**: 15 issues

Files analyzed: the changed and new production files in core (protocol, fold, projector, file, store, runtime, wiring,
persistence, crypto/identity) and composeApp (state, media, components, shell), plus the plan's test files, which were
spot-checked.

Overall, the change follows the plan and the standards closely. Decode bounds use the `WireExtensions.read` framing
pattern. The fold uses authenticity-only verdicts: ill-formed content stays VERIFIED and has no effect. Generated
queries stay in the store, and the ArchitectureTest and PublicApiSurfaceTest entries were added. Pushes use the
cancellation-rethrowing `guarded`, the migration is transactional, and `MetadataSubjectKind` is in the shared-internal
tier. No security-critical defects were found. The warnings below are one correctness mismatch, one GUI bug, one
serve-gate scoping question, and one performance and consistency point in the commit path.

---

## Critical Issues

None.

---

## Warnings

### W1. The honest-client budget check counts the name, but the commit does not (correctness)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/account/DefaultAccountService.kt:183-191`
  (`validateText`) vs `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/global/GlobalEventProjector.kt:666`
  (`accountMetadataOf`)
- **Description**: `validateText` calls `admitWithinBudget(entries, budget)` on a list that includes the `"name"`
  entry. `admitWithinBudget` always admits the name but adds its bytes to `used`, so the fields get `budget - name`
  bytes. The projector commits `admitWithinBudget(entries without "name", budget)`, so the fields get the full budget.
  `OrchestratorConfig.metadataBudgetBytes` says explicitly that the name is excluded.
- **Why it matters**: `updateProfile` refuses with `FieldsOverBudget` profiles that every node would commit in full. The
  gap is up to 260 bytes (`"name"` plus a 256-byte name). The refusal is meant to mirror the commit exactly ("mirroring
  what the fold would otherwise drop silently"), and it does not.
- **Recommendation**: Validate the fields alone, e.g.
  `admitWithinBudget(entries.drop(1), budget).size < entries.size - 1`.
  Better, extract one shared helper (for example `committedFields(entries, budget)`) that both the projector and the
  service call, so the two cannot drift again. Once no production caller passes the name, the name-first branch inside
  `admitWithinBudget` is dead code: drop it or document why it stays. Add a boundary test: fields exactly at the
  budget, plus a long name, must be Published.
- **Fixable**: true

### W2. The "Profile saved" toast is launched on a scope that is being disposed (GUI bug)

- **Location**: `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/shell/ProfileEditorModal.kt:173-177`
- **Description**:
  `controller.save { scope.launch { session.showToast(getString(...)) }; onDismiss() }`.
  `scope` is the modal's `rememberCoroutineScope()`. `onDismiss()` removes the modal from composition, which cancels
  that scope, and the launched coroutine suspends in `getString` (a resource read) first. The toast is therefore
  likely to be cancelled before it shows. `YapSession.showToast` is not a suspend function, and other call sites
  (`SponsorDialog`, `ChatPane`) resolve the string first.
- **Recommendation**: Resolve the string in composition, `val saved = stringResource(Res.string.profile_saved)`, then
  call `session.showToast(saved, ToastKind.Success)` directly in the callback before `onDismiss()`.
- **Fixable**: true

### W3. The media serve-gate leg can re-scope a file that is already shared under a narrower gate (security/privacy, design)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/file/DefaultFileRequestSource.kt:55-57`, together
  with `FilePullCoordinator.pullHotMedia`
- **Description**: `canServe` serves any HELD file that some `media_refs` row names to every ACTIVE member of that
  row's scope room, which is GLOBAL for accounts. A member of a private room R can publish `UpdateAccountMetadata`
  with `avatar` = the `fileId` of an image attachment in R (an image within the small-file limit). Every node that
  holds the file, including other members of R, then serves it to the whole network. Every node also auto-pulls it as
  hot media.
- **Why it matters**: The publisher already has the bytes, so this is close to re-posting them. The difference is that
  the bytes are served by other members' devices, under the publisher's authority, without any re-upload. The design
  (spaces.md I2, "serve a file in media_refs with scope R to an ACTIVE member of R") does not discuss attachments that
  already have a narrower scope.
- **Recommendation**: Have the owner decide whether this is accepted. If it is, add one sentence to the serve-gate
  section of `docs/modules/file/design.md`. If not, options are:
    - honour the media leg only when the descriptor was imported or received as profile media (a provenance flag);
    - or require that no `message_attachments` row with a narrower visibility names the same `fileId`.
- **Fixable**: false (design decision)

### W4. Every commit rewrites every account's metadata, outside the identity write (performance and consistency)

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/global/GlobalEventProjector.kt:685-704`
- **Description**: For each ACTIVE account, every commit calls `identityWriter.upsertChainAccount` and then
  `metadata.replace(...)`, which is a separate transaction with 2 deletes and N inserts. This happens on every GLOBAL
  ingest trigger, including those that changed nothing, such as `SetSignedPreKey` rotations. The two writes are not
  atomic. A crash between them leaves `display_name` from the new metadata node while the entries and media come from
  the old one, until the next commit repairs it.
- **Why it matters**: At 20–40 accounts this costs about 40 extra transactions per commit on the db dispatcher. The
  cost is acceptable but avoidable. The non-atomic window is self-healing, but the GUI can observe it.
- **Recommendation**: Skip `replace` when `acc.metadataNodeId` equals the last commit's value and the budget is
  unchanged since the last commit. A budget change still has to force a rewrite (see I5). Alternatively, batch all the
  replaces of one commit in one transaction. Document the crash window, or accept it explicitly in a comment.
- **Fixable**: true

---

## Informational

- **I1. The push leg duplicates `startPushes`**: `core/.../orchestrator/file/MediaPush.kt:31-44` is a line-for-line copy
  of `DefaultOutgoingAttachments.startPushes` (`OutgoingAttachments.kt:244-260`), apart from the log text. Consider a
  shared per- (file, member) push helper (DRY, coding-style.md). The `TODO [Finishing touches]` about a push-concurrency
  cap applies to both copies.
- **I2. `publishUpdateAccountMetadata` waits for every push to start**: `GlobalEventProjector.kt:383-386`.
  `pushHot` runs under `coroutineScope`, so `updateProfile` (and the GUI's busy state) waits for 2 × members
  `pushFile` starts. According to the new `docs/modules/file/design.md` paragraph, a receiver that has not yet folded the event
  refuses the OFFER, so the push mostly loses the race and the pull leg delivers. This is acceptable, but the push
  leg's value is low. Consider measuring it in the two-node check before keeping the extra latency.
- **I3. `MediaRef` construction invariants act as decode failures**: `MetadataEntries.kt:46-54`. A blank MIME type,
  negative `totalBytes`, or a non-positive `PixelSize` from the wire throws in `init`. That makes the node REJECTED
  (poisoning its descendants) rather than VERIFIED-and-ignored. This mirrors `DagPayload.Attachment`, so it is
  consistent. Note that it is stricter than the plan's "semantic shape is not a decode concern".
- **I4. MIME check is a prefix, not an allowlist**: `FilePullCoordinator.kt:185-189` auto-pulls any `image/*` ref,
  `image/svg+xml` included. validation.md prefers allowlists. Consider `{image/png, image/jpeg, image/webp, image/gif}`
  for auto-pulled, auto-decoded hot media.
- **I5. A budget change does not refresh the GUI**: a raised `metadataBudgetBytes` re-admits entries at the next fold
  trigger, as the plan accepts. `metadataNodeId` does not change, so no `AccountMetadataChanged` fires, and
  `profileChanges` subscribers (`ProfileImageCache`) keep the trimmed view until the next real metadata change.
- **I6. Dead filters in `profile()`**: `DefaultIdentityService.kt:96-110`. `filter { it.key != NAME_KEY }` and
  `mapNotNull { value }` can never drop anything: the projector never stores `name`, and the store refuses null values.
  `identityReader.getAllAccounts().firstOrNull { ... }` scans every account for one lookup, which matters because
  `ProfileImageCache` calls it per account and per file change. Use a single-account read if `IdentityReader` has one.
- **I7. `ProfileImageCache` reloads on every file change of a profile image**: `ProfileImageCache.kt:56-61`. Every
  `fileChanges` emission for an avatar or background `fileId` (descriptor, receive, or pending-pull row updates)
  re-runs `identity.profile()` and `fileState()`. Consider reloading only when `fileState` becomes `Available`, or
  updating the cached `FileSource` in place. The name is also slightly off: it caches profiles, not images
  (`ProfileCache` / `ProfileViews`).
- **I8. Out-parameters in `importImages`**: `DefaultAccountService.kt:203-222` fills two caller-owned mutable lists and
  returns a refusal. A small result type (`Imported(prepared, replaced)` / `Refused(reason, prepared)`) would read more
  clearly. `validateText` also takes an unused `update` parameter (`DefaultAccountService.kt:183`).
- **I9. `AccountService` keeps growing**: `DefaultAccountService` gained 5 constructor inputs (metadata, attachments,
  file access, small-file limit, config) for one method. The plan placed it there; if C adds space and room profile
  writes, a dedicated profile service may be the cleaner concern split.
- **I10. Rows of banned accounts stay**: tombstoned accounts' `metadata_entries` and `media_refs` are never cleared.
  Their avatars therefore stay servable and are auto-pulled (`hotMedia()` has no status filter), and
  `requestCandidates` lists the banned subject first. spaces.md says "A banned account's avatar stays readable as
  history", so this is by design. The auto-pull for banned subjects is the only part that looks unintended. Consider
  filtering `pullHotMedia` to ACTIVE subjects.
- **I11. Migration rollback can mask the error**: `DatabaseInitializer.kt:65-77`. If `ROLLBACK` itself throws inside
  `catch (e: Throwable)`, that exception replaces the migration failure. Use `runCatching { execute("ROLLBACK") }`
  plus `addSuppressed`. Raw `BEGIN IMMEDIATE` / `COMMIT` through the driver relies on one connection per thread, which
  holds for the current drivers.
- **I12. Skia objects are not closed, and temporary files remain until exit**:
  `ProfileImagePreparation.jvm.kt:86-119`. `Image`, `Surface` and the snapshot are left to GC (native memory), and each
  pick leaves a `yapyap-profile-*` temp file until JVM exit (`deleteOnExit`). Use `.use {}` for the Skia objects, and
  delete the temp file after `updateProfile` imports it or when the draft is replaced.
- **I13. Platform parity**: Android and iOS `prepareProfileImage` pass the file through unchanged, so any picture
  larger than the small-file limit is refused (`ImageTooLarge`) on those platforms. Desktop is the target today, and
  the shape is one common interface on all platforms, as the platform-uniformity rule requires. Track this in the §8
  not-done list.
- **I14. Received images have no decode bound in the GUI**: `YapAvatar.kt` relies on Coil's layout-size request, and
  the JVM image loader registers no extra decoder (`PlatformDecoders.jvm.kt`). The KDoc's "decoded no larger than the
  avatar" therefore depends on Coil's behaviour, with no pixel cap like `MAX_SOURCE_PIXELS` in the preparation path.
  This is the same posture as auto-downloaded attachments (not new), but hot media is pulled from every account
  without user action.
- **I15. Small deviations from the plan and the standards**:
    - The setting group is `"Sync"`, not the plan's `"Network"` (no `"Network"` group exists, so this is likely fine).
    - The `DefaultFileRequestSource` tests live in `FilePullCoordinatorTest.kt`. test-style.md wants the file name to
      match the class under test.
    - `requestCandidates` puts message senders before the media subject, while I2 says "subject account first". This is
      harmless for hot media, which have no message senders.
    - `AccountId.shortForm()` places a display placeholder in the protocol type. It is acceptable as `internal`, but
      `crypto/identity` is its only caller.

---

## Metrics

- Max function length (new code): ~45 lines (`DefaultAccountService.updateProfile` together with its helpers;
  `DatabaseInitializer.initialize` ~40)
- Max nesting depth: 4 (`MediaPush.pushHot`: scope → for → for → launch)
- Potential vulnerabilities: 1 design-level (W3); decode bounds verified (counts checked against the bytes left, key ≤
  64 bytes, MIME ≤ 128 bytes, fileId ≤ 64 chars, presence marker validated, `requireFullyRead`)
- N+1 query risks: 2 minor (`requestCandidates` and `canServe` query per media row; `profile()` reads all accounts per
  call)

## Prioritized Recommendations

1. W1: make `updateProfile`'s budget refusal use the same rule as the commit (name excluded), ideally through one
   shared helper, and add a boundary test.
2. W2: resolve the toast string in composition and call `showToast` synchronously before `onDismiss()`.
3. W3: have the owner decide whether a profile ref may widen the gate of a room-scoped attachment, then document it or
   gate on provenance.
4. W4: skip unchanged `metadata.replace` calls, or batch them in one transaction per commit.
5. I1/I2: extract the shared push loop. Reconsider waiting on pushes inside `publishUpdateAccountMetadata`.
6. I4/I10: restrict auto-pull to raster image types and to ACTIVE subjects.
7. I6/I7: cheaper single-account profile reads; reload the cache only when a file becomes available.
