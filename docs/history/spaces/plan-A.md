# Plan A — account metadata on GLOBAL

Design: [`spaces.md`](../../modules/spaces/spaces.md) Module A, plus decisions I1–I5. Conventions: [`plan.md`](plan.md).
Prerequisite: F (forward compatibility) — `UpdateAccountMetadata` is a new global kind, which devices one version
behind must hold as `UNSUPPORTED` rather than reject; its body ends in a `WireExtensions` block (R18).

**End state:**

- An account edits its own display name, its free-text fields and its avatar and background.
- Every node converges on the latest `UpdateAccountMetadata` in canonical order.
- Hot media (`avatar`, `bg`) reach every device: pushed at publish, pulled on fold commit.
- Media files are served under the owner-scoped gate leg.
- New recovery codes are `YYR2`.

---

## A1 — Protocol: metadata entries and `UpdateAccountMetadata`

**New file `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/MetadataEntries.kt`.**
This is the shared vocabulary for A and C.

- **`internal data class MetadataEntry(val key: String, val value: String?)`.**
  - Wire: key as a u16 string, then a nullable string.
  - A null value is valid only in diffs (C). For accounts it makes the event ill-formed at the fold.
- **`internal data class MediaRef(val fileId: FileId, val mimeType: String, val totalBytes: Long, val pixelSize: DagPayload.PixelSize?, val unknownExtensions: List<WireExtension>)`.**
  - It is `DagPayload.Attachment` minus the file name.
  - Mirror `Attachment.encode` / `decode` exactly, including the `TAG_PIXEL_SIZE` extension block.
  - Extract nothing from `Attachment` itself. The two may look alike, but they are different wire types.
- **`internal data class MediaEntry(val key: String, val ref: MediaRef?)`.** A null ref deletes the key, and is used in C diffs only.
- **`internal object MetadataBounds`**, the protocol constants:

  | Constant | Value |
  |---|---|
  | `MAX_KEY_BYTES` | 64 |
  | `MAX_NAME_CHARS` | 64 |
  | `MAX_NAME_BYTES` | 256 |
  | `NAME_KEY` | `"name"` |
  | `HOT_MEDIA_KEYS` | `setOf("avatar", "bg")` |

  It also holds `KEY_PATTERN`: 1–64 bytes, each a `[a-z0-9._-]` character.
- **Codec helpers:** `writeEntries(writer, list)`, `readEntries(reader)`, `writeMedia(...)` and `readMedia(...)`.
  - Decode enforces only framing: each count (u16) against the bytes left divided by the minimal encoded entry size, exactly as `WireExtensions.read` does, and the key length against `MAX_KEY_BYTES`. There are **no count constants** (I1): how much metadata a node commits is the network budget (A4), and the hard ceiling is the message frame. A breach throws, which means DECODE_FAILED / REJECTED.
  - Semantic shape is not a decode concern: charset, duplicates, a blank name, the name bounds, null values in a whole-replace. It belongs to a pure `fun List<MetadataEntry>.shapeProblems(allowNullValues: Boolean): Boolean` (or similar), which the folds call. This keeps malformed-but-signed content `VERIFIED` and ignored (authenticity-only doctrine).

**`GlobalEventPayload.UpdateAccountMetadata(val entries: List<MetadataEntry>, val media: List<MediaEntry>)`.**

- Kind `UPDATE_ACCOUNT_METADATA(8)`.
- Encode the kind byte, then entries, then media.
- Add it to `GlobalEventPayload.decode`'s exhaustive `when`.
- `equals` / `hashCode` are the data-class defaults, but `MediaRef`'s `unknownExtensions` must compare by content, so follow `Attachment`'s explicit equals pattern if it has one.

**Tests (commonTest):**

- `GlobalEventPayloadCodecTest`:
  - a round trip with name, fields and both media keys;
  - a round trip of an unknown media key with unknown extensions, re-encoded byte-identical.
- `DecodeBoundsTest`:
  - an entry or media count larger than the remaining bytes allow fails before allocating;
  - a 65-byte key fails.
- A new `MetadataEntriesTest`:
  - `shapeProblems` for a duplicate key, a bad charset, a blank or too-long name, and a null value in a whole-replace.

**Verify:** `./gradlew :core:jvmTest --tests '*GlobalEventPayloadCodecTest' --tests '*DecodeBoundsTest' --tests '*MetadataEntriesTest'`

---

## A2 — Global fold: last valid metadata event wins (lead review)

**File:** `orchestrator/fold/global/GlobalFold.kt`.

- `FoldAccount` gains `metadataNodeId: MessageId?`: the last applied `UpdateAccountMetadata` in canonical order. It follows the `FoldDevice.signedPreKeyNodeId` pattern. The node id is the commit material source; the fold carries no strings.
- In `replayFold`, handle `UpdateAccountMetadata` like the other own-account events.
  - **Verdict:** authorship is decided exactly as for any non-genesis global event. The author device is a known ACTIVE device of `senderAccountId` at position, and its signature verifies.
  - **Effect:** applied iff the author account is ACTIVE at position, the event is not killed positionally (ban/tombstone of the account), and `entries.shapeProblems(allowNullValues = false)` and the media shape check pass.
  - **When applied:** `accounts[sender] = acc.copy(metadataNodeId = id)`.
  - **When not applied:** the node stays VERIFIED and has no effect.
- No seals, no revocation state. A banned account's backdated event is harmless (design A, fold rule).

**Tests:**

- `GlobalFold` unit tests, in the existing global fold test style:
  - the latest of two wins;
  - a concurrent pair resolves by canonical order;
  - an ill-formed event is VERIFIED but not applied;
  - an event from a banned account after the ban is not applied;
  - an event authored by another account's device is not applied.
- Extend `AbstractFoldDynamicsFuzzTest`'s event generator with `UpdateAccountMetadata` (valid and ill-formed). Its oracle must agree on `metadataNodeId` across permutations.

**Verify:** `./gradlew :core:jvmTest --tests '*GlobalFold*' --tests '*FoldDynamicsFuzz*'`

---

## A3 — Persistence: `metadata_entries`, `media_refs`, migration `2.sqm`

**New `core/src/commonMain/sqldelight/org/yapyap/persistence/Metadata.sq`:**

```sql
CREATE TABLE metadata_entries (
    subject_kind TEXT AS MetadataSubjectKind NOT NULL,   -- ACCOUNT | SPACE | ROOM
    subject_id TEXT NOT NULL,                            -- AccountId.id / SpaceId uuid / RoomId uuid
    scope_room_id TEXT AS RoomId NOT NULL,               -- GLOBAL for accounts; the control room otherwise
    entry_key TEXT NOT NULL,
    entry_value TEXT NOT NULL,
    PRIMARY KEY (subject_kind, subject_id, entry_key)
);
CREATE TABLE media_refs (
    subject_kind TEXT AS MetadataSubjectKind NOT NULL,
    subject_id TEXT NOT NULL,
    scope_room_id TEXT AS RoomId NOT NULL,
    media_key TEXT NOT NULL,
    file_id TEXT AS FileId NOT NULL,
    mime_type TEXT NOT NULL,
    total_bytes INTEGER NOT NULL,
    pixel_width INTEGER,
    pixel_height INTEGER,
    PRIMARY KEY (subject_kind, subject_id, media_key)
);
CREATE INDEX media_refs_file_idx ON media_refs(file_id);
```

- **Queries:**
  - `deleteEntriesOf` / `insertEntry`;
  - `deleteMediaOf` / `insertMedia`;
  - `selectEntriesOf(kind, id)`;
  - `selectMediaOf(kind, id)`;
  - `selectMediaByFile(fileId)` (subjects and scope rooms);
  - `selectHotMedia(keys)` (all rows whose key is in the hot set).
- **`2.sqm`:** the same `CREATE` statements. `1.sqm` is the placeholder; the new file is `2.sqm`. Keep the existing FK-check convention.
- **New `orchestrator/metadata/MetadataTypes.kt`:**
  - `MetadataSubjectKind` enum;
  - `internal sealed interface MetadataSubject` (`Account(AccountId)`, `Space(SpaceId)` and `Room(RoomId)`), with `kind` / `idString`.
  - `Space` lands in C1. Until then, declare only `Account` and `Room`, and keep the `when`s exhaustive.
  - Register the column adapters in `DatabaseFactory`, following the existing adapters.
- **New `orchestrator/store/MetadataRepository.kt`:** interface plus `DefaultMetadataRepository`, following `RoomRepository`'s style and its db dispatcher.
  - `suspend fun replace(subject, scopeRoom: RoomId, entries: List<MetadataEntry>, media: List<StoredMediaRef>)` runs in one transaction. It serves A's whole-replace; C's diffs merge in the caller and then call `replace`.
  - `suspend fun entriesOf(subject)`, `mediaOf(subject)`, `mediaByFile(fileId): List<StoredMediaRef>` and `hotMedia(): List<StoredMediaRef>`.
  - `StoredMediaRef` (subject, scope, key, ref) goes in the same file or in `MetadataTypes.kt`. Generated classes do not leave the repository.

**Tests:** jvmTest `persistence/MetadataRepositoryJvmTest` (follow `RoomFoldQueriesJvmTest` for the in-memory driver):

- `replace` swaps rows atomically;
- `mediaByFile` finds every subject;
- `hotMedia` filters on the key.

**Verify:** `./gradlew :core:jvmTest --tests '*MetadataRepository*'`

---

## A4 — Projector commit, budget, config, publish

- **Config (I3):**
  - `OrchestratorConfig.metadataBudgetBytes: Int = 2048`, with a `require(> 0)`;
  - a `NumberField` in `wiring/Settings.kt` with id `metadataBudgetBytes`, group "Network", source `FieldSource.NETWORK`, unit bytes and min 256;
  - the `ConfigInvariants` tests if the file lists every field.
- **Pure budget function** (`orchestrator/metadata/MetadataBudget.kt`): `fun admitWithinBudget(entries: List<MetadataEntry>, budgetBytes: Int): List<MetadataEntry>`.
  - Order: `"name"` first, then the rest in wire order.
  - An entry is admitted when cumulative `key.utf8 + value.utf8` stays ≤ budget. Otherwise it is skipped *whole* and iteration continues (smaller later entries may still fit).
  - `"name"` is never dropped, since it is bounded by `MAX_NAME_BYTES`.
  - Unit-tested.
- **`DefaultGlobalEventProjector.commit`.** For each committed account, resolve the material:
  - when `metadataNodeId != null`: decode that node's `UpdateAccountMetadata`;
  - `display_name` = its `"name"` entry when present, else `AddAccount.displayName`;
  - entries = `admitWithinBudget(entries without "name")` (the name lives in `display_name` only);
  - media = all media entries.
  - Write them with `MetadataRepository.replace(MetadataSubject.Account(id), RoomId.GLOBAL, ...)`.
  - Write `display_name` through the existing account merge. Local-only columns stay preserved.
  - When `metadataNodeId` is null, the entries and media are empty and the name comes from `AddAccount`.
- **`IdentityStateChange.AccountMetadataChanged(accountId)`**, emitted when the committed `metadataNodeId` differs from the last commit. The baseline commit stays silent, matching the existing baseline behaviour.
- **Re-fold on config change.** A raised budget re-admits trimmed entries on the next re-fold. Hook the projector's existing config listening if it has any; otherwise the next fold trigger suffices. Do not add a new trigger for this.
- **Publish:**
  - `GlobalEventProjector.publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>)`, through the existing private `publish(events)`;
  - after the commit, `MediaPush.pushHot(RoomId.GLOBAL, media)` (A5).

**Tests:** `DefaultGlobalEventProjectorTest`:

- commit writes the name, entries and media;
- the budget trims whole entries;
- `AccountMetadataChanged` fires only on a change;
- a missing metadata node falls back to the `AddAccount` name;
- publish appends, commits and calls the push helper.

**Verify:** `./gradlew :core:jvmTest --tests '*GlobalEventProjector*' --tests '*MetadataBudget*'`

---

## A5 — Media transfers: push helper, pull leg, serve gate

The design is I4. Read `docs/modules/file/` first (the serve gate, auto-download, and the push / OFFER admission in `FileInboundHandler`).

- **`orchestrator/file/MediaPush.kt`:** `internal class MediaPush(fileCarrier: FileCarrier, rooms: RoomRepository, localIdentity: LocalIdentity)`.
  - `suspend fun pushHot(scopeRoom: RoomId, media: List<MediaEntry>)`: for each entry whose key is in `HOT_MEDIA_KEYS` and whose ref is non-null, call `fileCarrier.pushFile(ref.fileId, member)` for every ACTIVE member of `scopeRoom` except the local account.
  - Wrap each push in the `fileGuarded` catch-and-log shape (concurrency standard). It is constructed in `NodeGraph`.
- **Pull leg in `DefaultFilePullCoordinator`:**
  - New constructor inputs: `media: MediaRefReader` (the read half of `MetadataRepository`: `hotMedia()`), `mediaChanges: Flow<Unit>` and `mediaMaxBytes: Long`.
  - `mediaMaxBytes` is the small-file limit. Take it from the value the wiring already passes to the file layer (`FileLimits` / `router.smallFileMaxBytes`); never a new number.
  - At `start` and on each `mediaChanges` emission, call `pullHotMedia()`: for every hot ref with `totalBytes <= mediaMaxBytes` and `mimeType.startsWith("image/")`, call the existing private `maybePull(fileId)`.
  - No new pull bookkeeping. The existing `Ready` handler drops the pending row (checked).
  - `NodeGraph` builds `mediaChanges` from
    `globalEventProjector.stateChanges.filterIsInstance<AccountMetadataChanged>().map {}` (C1 merges the room
    projector's control-room metadata changes in). That is a flow operator, not a collector in wiring.
- **Serve gate, `DefaultFileRequestSource`:**
  - `canServe`: after the message leg, `media.mediaByFile(fileId).any { rooms.memberRowOf(it.scopeRoom, requester)?.status == ACTIVE }`. GLOBAL has `room_members` rows, so verify that GLOBAL membership rows are ACTIVE for members and the `memberRowOf` lookup works for GLOBAL. If it doesn't, use the identity reader's ACTIVE-account check for the GLOBAL scope only, and note it in the step report.
  - `requestCandidates` (I2): for each `mediaByFile` row, the subject account first when the subject is an account, then every ACTIVE member of the scope room (deduped, own last, keeping the existing convention).
  - `requestTotalBytes`: fall back to `mediaByFile(fileId).firstOrNull()?.ref?.totalBytes`.
- **Auto-admission check (read only):** confirm in `FileInboundHandler` (around line 92) that a pushed small file with no pending pull is admitted. Write a test if none covers it; change nothing.

**Tests:**

- `FilePullCoordinator` tests: a hot ref within limits pulls; an oversize or non-image ref doesn't; a non-hot key doesn't.
- `DefaultFileRequestSource` tests: the media leg serves an ACTIVE scope member and refuses a non-member.
- `MediaPush` test: only hot keys are pushed, never to self.

**Verify:** `./gradlew :core:jvmTest --tests '*FilePull*' --tests '*FileRequestSource*' --tests '*MediaPush*'`

**Docs:** in `docs/modules/file/`, the serve-gate section (the owner-scoped leg) and the auto-pull section (the media leg).

---

## A6 — Runtime API: profile read and update

- **`AccountService`:** `public suspend fun updateProfile(update: ProfileUpdate): ProfileUpdateResult`.
  - `public data class ProfileUpdate(val displayName: String, val fields: Map<String, String>, val avatar: ProfileImageChange, val background: ProfileImageChange)`.
  - `public sealed interface ProfileImageChange { Keep; Remove; data class Replace(val path: String /* use the same file handle type sendMessage attachments use */) }`.
  - **Implementation steps:**
    1. Validate against `MetadataBounds` (honest-client refusals).
    2. Import replaced images through the same import path message attachments use (`OutgoingAttachments` / the file import service), refusing above the small-file limit with `ProfileUpdateRefusal.ImageTooLarge` (the GUI resizes first).
    3. Build the whole-replace from the current committed state plus the changes.
    4. Call `publishUpdateAccountMetadata`.
  - `GlobalEventOutcome`-style result: add `ProfileUpdateResult` / `ProfileUpdateRefusal` (`InvalidName`, `InvalidFieldKey`, `FieldsOverBudget` (over the network budget, so fields would be dropped), `ImageTooLarge`, `ImageUnreadable`, `NotReady` for `FrontierUnavailable`) in the service's types file.
- **Reading:** `IdentityService` (or wherever accounts are exposed to the GUI today; check `IdentityServiceTypes`) gains `suspend fun profile(accountId): AccountProfile?` and a `profileChanges: Flow<AccountId>` from `AccountMetadataChanged`.
  - `public data class AccountProfile(val accountId, val displayName, val fields: Map<String,String>, val avatar: ProfileImage?, val background: ProfileImage?)`.
  - `public data class ProfileImage(val fileId: FileId, val mimeType: String, val pixelSize: PixelSize?)`, using the existing public pixel-size type if there is one; otherwise width and height ints.
- Add the new types to `PublicApiSurfaceTest`.

**Tests:** `DefaultAccountServiceTest`: bounds refusals, image-too-large, and a whole-replace built from the current state.

**Verify:** `./gradlew :core:jvmTest --tests '*AccountService*' --tests '*PublicApiSurfaceTest'`

---

## A7 — Recovery codes `YYR2`

**`crypto/identity/AccountRecoveryKeyCodec.kt`:**

- `encode(privateSigningKey)` writes `YYR2.<b64 key>`.
- `decode` accepts `YYR2.<key>`, with `displayName = null`, and `YYR1.<name>.<key>`.
- `AccountRecoveryMaterial.displayName` becomes nullable.

Callers:

- **Export** drops the name argument.
- **Recovery / onboarding seeding:** where a recovered account's `accounts` row is seeded, use `material.displayName ?: accountId.shortForm()`.
  - Use the existing short-id helper if one exists (grep for how the GUI or logs shorten account ids); otherwise add `AccountId.shortForm()` next to `AccountId`.
  - The first GLOBAL fold commit overwrites it.

**Tests:** codec round trip for YYR2; YYR1 still decodes with its name; garbage rejected; the onboarding seeding test uses the placeholder.

**Docs:** the recovery-code section in the doc that describes it (grep `YYR1` under `docs/`).

**Verify:** `./gradlew :core:jvmTest --tests '*RecoveryKey*' --tests '*Onboarding*'`

---

## A8 — GUI: profile editor and avatars

Read `docs/modules/gui/README.md`, `04-screens.md`, `09-component-states.md` and `11-files-and-embeds.md`, plus `.maister` frontend/state.md and frontend/components.md.

- **Profile editor screen** (settings → profile):
  - fields: name, the free-text fields, avatar and background;
  - images are cropped/resized client-side below the small-file limit before calling `updateProfile`;
  - edits are coalesced (one publish on save, never per keystroke).
- **Avatar component** (`Yap`-prefixed), used in member lists and the message author line:
  - shows the image once its file is held, initials otherwise;
  - the GUI bounds image decode dimensions itself (A6), and `pixelSize` is only the layout placeholder.
- Refresh on `profileChanges`.
- Strings are single-line resources.

**Verify:** `./gradlew :composeApp:jvmTest`, then a manual two-node check (owner checkpoint 1).

---

## A9 — Docs and close-out

- `docs/modules/global events.md`: the new kind and its fold rule.
- `docs/guide.md` §4: rows for `metadata_entries` / `media_refs` (writers: the global projector now, the room projector
  for control rooms in C1) and the `display_name` source. §8: remove the profile items it lists.
- `docs/modules/gui-api.md`: `updateProfile`, `profile` and `profileChanges`.
- Full suite: `./gradlew :core:jvmTest :composeApp:jvmTest`.
