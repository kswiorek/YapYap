# The GUI file surface: core API

This document records what the core hands the GUI for files: attachments on messages, a page listing what this
device stores, and the per-file state both of them render. It closes the `[File GUI]` TODO on
`FileTransferService` on the core side; the screens themselves are GUI work, and the GUI-side notes in §5 are
kept here so they are not lost. [`design.md`](design.md) stays the steady-state design; this file is the
change plan.

**Status: landed** (30 November 2026, agreed with the owner). The GUI screens are built on the desktop:
[`../gui/11-files-and-embeds.md`](../gui/11-files-and-embeds.md) turns §5 into the design.

## 1. What the GUI needs

- **Attachments on a message.** A message shows each attachment like a chat client would: a preview when the
  file is on this device, otherwise its name, size and a Download button (above `autoDownloadMaxBytes`, or
  after a cancel or delete), and progress while it arrives.
- **A files page.** Everything this device stores — received files, our own sent files (copies and
  references), and downloads in progress — with previews, where each came from, and Delete. Deleting here is
  the proper way to clear app storage: it leaves a DELETED marker, so the file is not re-downloaded, which
  removing bytes by hand would not do.
- **Reading the bytes.** Previews and "open" read the file from its `FileSource`.

Already done and unchanged: `downloadFile`, `cancelDownload`, `deleteFile`, the send path and its
`outgoingSends` reports.

## 2. What is missing today

- `DagPayload.Text.attachments` never reaches the GUI: the payload-to-display mapping (`MessageDisplayItem.of`) maps
  only the text. `MessageDisplayItem.File` is never built (and carries `fileId` as a `String`).
- The per-file state is spread over two calls (`receiveState`, `localFile`) and misses the pull row (requesting / no
  holder online) entirely.
- Nothing tells the GUI that a file's state changed: the receive engine's events are internal.
- No read lists what this device stores.
- A file whose bytes were removed by hand while its descriptor is HELD cannot be re-downloaded:
  `downloadFile` returns at once on HELD (FilePullCoordinator.kt:203).
- DECLINED means two things: the user cancelled (`decline`, ReceiveEngine.kt:192) or there was no space (`reserve`,
  ReceiveEngine.kt:417, and `declineIfNoSpace`, :673). The GUI cannot say "not enough space".

## 3. The agreed API

### 3.1 Attachments are part of the message

`MessageDisplayItem.File` is deleted. Files are not a separate DAG item; they belong to their message:

```kotlin
public data class Text(
    override val messageId: MessageId,
    override val accountId: AccountId,
    override val timestamp: Instant,
    val text: String,
    val attachments: List<MessageAttachment>,
) : MessageDisplayItem

/** One file attached to a message: what the message itself says about it, never local state. */
public data class MessageAttachment(
    val fileId: FileId,
    val fileName: String,
    val mimeType: String?,
    val totalBytes: Long,
)
```

The display item stays immutable DAG content. Local state is keyed by `fileId` and read separately (3.2), so a
download's progress never rebuilds the room window. `RoomPreview` and `IncomingMessageEvent` carry the
attachments through the same item.

### 3.2 One state per file

`receiveState` and `localFile` (and `FileReceiveSnapshot`) are replaced by one read:

```kotlin
public suspend fun fileState(fileId: FileId): FileState

public sealed interface FileState {
    /** On this device: [source] can be read for a preview or opened. */
    public data class Available(val source: FileSource) : FileState

    /** Arriving: the verified prefix is [receivedBytes] of [totalBytes]. */
    public data class Receiving(val receivedBytes: Long, val totalBytes: Long, val stalled: Boolean) : FileState

    /** Asked for, no bytes yet; [unavailable] when no holder is online. */
    public data class Requesting(val unavailable: Boolean) : FileState

    /** Not here: never downloaded, cancelled, deleted, or lost. `downloadFile` gets it. */
    public data object NotDownloaded : FileState

    /** Refused for lack of space (3.6); never retried by itself. `downloadFile` tries again. */
    public data object NoSpace : FileState

    /** Its blocks kept failing verification (`fileHashRetryLimit`). `downloadFile` tries again. */
    public data object Failed : FileState
}
```

How the rows map (checked in this order):

| Rows                                                                 | State                                      |
|----------------------------------------------------------------------|--------------------------------------------|
| descriptor DELETED                                                   | `NotDownloaded` (a normal Download button) |
| descriptor HELD and its source readable                              | `Available`                                |
| receive IN_FLIGHT / STALLED                                          | `Receiving`                                |
| pull row PENDING / UNAVAILABLE                                       | `Requesting`                               |
| receive NO_SPACE                                                     | `NoSpace`                                  |
| receive FAILED                                                       | `Failed`                                   |
| anything else (no rows, DECLINED, SOURCE_LOST, HELD with bytes gone) | `NotDownloaded`                            |

A deleted file shows a plain Download button, the same as one never downloaded (owner's decision). The three
"not here" states all offer Download; they differ only in what the GUI says next to it.

### 3.3 Change notifications

```kotlin
/** A file's [FileState] may have changed; re-read it with [fileState]. */
public val fileChanges: Flow<FileId>
```

It carries only the id, the `incomingMessageEvents` → `roomPreview` precedent. It fires on every write that
moves a state: the receive engine's progress, ready and failure; the pull coordinator's pull-row writes; and
the file store's descriptor writes (import, delete, deleted marker, source lost). The core does not throttle
it; the GUI conflates per visible file.

### 3.4 What this device stores

```kotlin
public suspend fun storedFiles(): List<StoredFile>

public data class StoredFile(
    val fileId: FileId,
    val fileName: String,
    val mimeType: String?,
    val totalBytes: Long,
    /** COPY uses app storage, REFERENCE is the user's original; null while still arriving. */
    val storage: FileStorage?,
    val createdAt: Instant,
    /** The first message that attached it; null only while its send is still preparing. */
    val origin: FileOrigin?,
    val state: FileState,
)

public data class FileOrigin(
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val sentAt: Instant,
)
```

- Lists every descriptor that is not DELETED (HELD and SOURCE_LOST, received and sent alike) and every receive
  in progress without one, newest first. One full list: the network is small and nothing pages yet;
  `fileChanges` says when to re-read.
- `storage` lets the page show what deleting frees: a COPY's bytes, while a REFERENCE only stops this device
  holding and serving the user's original.
- `origin` comes from `message_attachments` joined to `messages` (a new query beside `selectFileSenders`).

### 3.5 The lost-bytes fix

`downloadFile` on a HELD descriptor whose source is no longer readable marks it SOURCE_LOST and pulls, instead
of returning. Without it, `fileState` would show `NotDownloaded` with a button that does nothing.

### 3.6 No space is its own receive status

`FileReceiveStatus` gains `NO_SPACE`, and DECLINED narrows to "the user cancelled". The reason lives in the
status, not in a nullable reason column beside it: a column that means something only for one status is the
shape [`orchestrator-cleanup.md`](../../history/file/orchestrator-cleanup.md) §2.14 removed from the receive row.

- **Writers.** `reserve` (an OFFER that does not fit) and `declineIfNoSpace` (a receive that stopped fitting)
  write NO_SPACE; `decline` (from `cancelDownload`) keeps writing DECLINED. `declineRow` takes the status it
  writes, and its `Failed` event carries `FileCancelReason.NO_SPACE` for the no-space case.
- **Behaves like DECLINED everywhere else.** It is terminal (`TERMINAL` in the engine); admission refuses it,
  so a late relay copy is refused; `pullNeed` reads it as `Ended`, so the pull row drops and nothing re-asks by
  itself; `downloadFile` clears it through `reopen` like DECLINED and FAILED. Freeing space does not resume it:
  the user clicks Download.
- **No schema change.** `file_receives.status` is text through the enum adapter; `6.sqm` is untouched.
- [`design.md`](design.md) §8 (no-space admission), §14 (the receive state machine) and §16 (invariants naming
  DECLINED) follow; [`orchestrator-cleanup.md`](../../history/file/orchestrator-cleanup.md) §2.1.2's "DECLINED narrows to … or there
  was no space" is superseded here.

## 4. Governance and docs with the change

- Data types into `runtime/file/FileTransferTypes.kt` (`FileState`, `StoredFile`, `FileOrigin`);
  `MessageAttachment` into `MessagingTypes.kt`.
- `PublicApiSurfaceTest`: add `FileState`, `StoredFile`, `FileOrigin`, `MessageAttachment`, `FileStorage`;
  remove `FileReceiveSnapshot` and `MessageDisplayItem.File`. `FileReceiveStatus` (already public) gains
  `NO_SPACE`.
- [`../gui-api.md`](../gui-api.md) `files` row rewritten; [`../guide.md`](../../guide.md) §8 not-done line keeps
  only the screens; the `[File GUI]` TODO moves from the core to the GUI; [`design.md`](design.md) §10 names the
  GUI reads.
- The GUI's `FileCard` and the room list's "sent a file" label move to `Text.attachments` in the same change (the GUI
  must compile), without new screens.

## 5. GUI-side notes (not core work)

Kept for the GUI pass (the `[File GUI]` TODO on the GUI's `FileCard`); display concerns such as the preview cache belong
to the GUI docs (`docs/modules/gui/`):

- **Previews are decoded by the GUI.** The desktop reads `FileSource.LocalPath`; Android opens
  `FileSource.ContentUri` through its ContentResolver. Pick the preview by `mimeType` (images inline, others as a
  file card). The core keeps no thumbnails; caching them is the GUI's.
- **Open and "save a copy"** go through the platform from the same `FileSource`.
- **Conflate `fileChanges`** per visible file before re-reading `fileState`; progress can fire often.
- **The files page** shows `origin` as "from Alice in #room" with a jump to the message, can filter by room,
  and sums `totalBytes` of COPY rows to show what app storage the files use.
- **Deleting a file this device may be the only holder of** (our own sent file) makes it unavailable to members
  who have not downloaded it yet; the delete confirmation should say so.
- **`autoDownloadMaxBytes`** is already in the settings registry; the settings screen only needs to show it.

## 6. Open

Nothing. The no-space question is settled by 3.6.
