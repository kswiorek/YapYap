# Files and embeds: the GUI design

This document designs the GUI side of files and link embeds as one piece of work. Both need the
same image pipeline (decode, size, memory cache) and the same "media in a message" layout. The core
API this builds on is [`../file/gui-surface.md`](../file/gui-surface.md); its §5 lists the GUI notes
this design turns into screens. The embed design of record is
[`07-implementation-plan.md`](07-implementation-plan.md) §7b (milestone M5); this document keeps it
and only adds what it did not settle.

**Status: built** (30 November 2026, desktop). The owner's decisions are recorded in §9.

## 1. Scope

| Piece                        | Today                                                    | After                                                                   |
|------------------------------|----------------------------------------------------------|-------------------------------------------------------------------------|
| Attachment on a message      | `FileCard` with name, size, `Soon` chip                  | Inline image or a file card with its state: Download, progress, Open    |
| Attachment lightbox (W22)    | stub                                                     | Real: full-size image, Open, Save a copy                                |
| Sending files (composer `+`) | `/* M3: file picker stub */`                             | Picker, attach tray, preparing row from `outgoingSends`                 |
| Files page                   | none                                                     | Everything this device stores, with origin, storage used and Delete     |
| Link embeds (§7b)            | `Capabilities.embeds = false`, prefs fields exist unused | Image embeds and OG page cards, both suppressions, cache, settings rows |
| Drag-and-drop overlay (W23)  | stub                                                     | Real on desktop: drop files onto the chat, into the same attach tray    |

Desktop is the target. Android and iOS get honest stubs: core has no Android `FileAccess` yet, so a
`ContentUri` source can be neither produced nor read (mobile behaviours are not done, per the roadmap).

## 2. One image pipeline

Coil 3 (`coil-compose`, `coil-network-ktor3` with a Ktor client engine per platform), as §7b already
chose. One `ImageLoader`, built in `YapSession` (process-level, like the prefs controller) and
provided through a composition local:

- **Memory cache:** shared by attachments and embeds. Coil decodes at the displayed size, so a
  20 MB photo in a 400 dp box costs a 400 dp bitmap.
- **Attachments are read from disk, never cached on disk again.** A `FileSource` mapper hands Coil the local path (or
  the Android content URI), which its own
  file fetcher reads. The file's own bytes are the cache. No thumbnail
  files: a thumbnail of a private image would outlive `deleteFile` and need its own invalidation,
  and decoding a local file at display size is cheap enough at this network's scale. (Rejected
  alternative: thumbnails keyed by the content-addressed `fileId`. They never go stale, but deletion
  would have to chase them.)
- **Embeds use Coil's disk cache** at `dataDirectory/gui-cache/images/`, capped at
  `EmbedPrefs.cacheMaxBytes`. Coil's disk cache already hashes the URL with SHA-256, which is §7b's
  `sha256(url)` key. A change to the cap rebuilds the loader.
- **OG metadata lives in its own folder,** `gui-cache/embed-meta/<sha256(url)>.json`, not inside the
  Coil folder. Coil's journal owns its folder and may clear files it does not know. This splits
  §7b's single `gui-cache/embeds/` folder in two; the retention sweep (§6.5) covers both.
- `resetApp()` already deletes every child of the data directory, `gui-cache/` included. The loader
  must be shut down before the reset runs, or Windows keeps the cache files open.
- **Animation:** Coil animates GIFs on Android only. On the desktop the first frame is the floor (§7b): never a fake
  animation. The M5 spike checks whether the Skia path can play them.

## 3. File state in the GUI

### 3.1 `FilesController`

A shell-scoped controller (it lives as long as the runtime, beside `RoomsController`). It keeps one
`StateFlow<Map<FileId, FileState>>` for the files currently on screen:

```kotlin
class FilesController(scope: CoroutineScope, private val files: FileTransferService) {
    val states: StateFlow<Map<FileId, FileState>>
    fun watch(fileId: FileId)    // ref-counted; the first watch reads fileState
    fun unwatch(fileId: FileId)  // the last unwatch drops the entry
    fun download(fileId: FileId) / cancel(fileId: FileId) / delete(fileId: FileId)  // runCatching → toast
}
```

- **Conflation.** It collects `files.fileChanges` from creation, keeps the watched ids that changed in a
  dirty set, and drains the set at most every ~150 ms, re-reading `fileState` for each id. Progress
  fires on every block; the screen does not need every one.
- **No missed change.** The collector starts before any read, and `watch` marks an id as watched
  before its first read. A change during that read is therefore re-read and never lost.
- A composable watches with `DisposableEffect(fileId)` and renders `states[fileId]`. A missing entry
  is the first read in flight and renders as the plain card.

### 3.2 What each state renders

The attachment metadata (`MessageAttachment`) is always known; the state decides the rest:

| `FileState`                | Image (`image/png`, `jpeg`, `webp`, `gif`, `bmp`)                          | Any other file            |
|----------------------------|----------------------------------------------------------------------------|---------------------------|
| `Available`                | inline image (§3.3); click → lightbox                                      | card + Open + Save a copy |
| `Receiving(r, t, stalled)` | card + progress bar `r / t` + Cancel; "Waiting for a source…" when stalled | same                      |
| `Requesting(false)`        | card + "Requesting…" (indeterminate) + Cancel                              | same                      |
| `Requesting(true)`         | card + "No one online has this file yet" + Cancel                          | same                      |
| `NotDownloaded`            | card + Download                                                            | same                      |
| `NoSpace`                  | card + "Not enough space" + Download                                       | same                      |
| `Failed`                   | card + "Download failed" + Download                                        | same                      |

The `when` over `FileState` is exhaustive with no `else`, so a new state breaks the GUI build (`gui-boundary.md`). When
an image cannot be decoded (corrupt, or a format Skia lacks, such as HEIC),
it falls back to the Available file card: never a broken-image glyph.

### 3.3 Inline images

- The image fits inside a 400 × 300 dp box on the desktop and keeps its aspect ratio. It has radius 8 (`YapRadius`).
  Compact width uses the full column width with the same height cap.
- **The size is unknown until the file is here.** The attachment carries no width or height, so an
  image that arrives replaces its card and the row grows. A pinned-to-bottom list stays pinned;
  otherwise the jump is accepted. Discord avoids this with dimensions in the metadata, which would be a
  core and wire change (§9).
- On hover (desktop): the file name, the size, and Open and Save a copy buttons in the corner.
- Several image attachments on one message stack in their order. A grid is deferred.
- `//TODO [File GUI]: reserve the image box from width/height once MessageAttachment carries them (§9.3)`
  goes on `InlineImage`.

### 3.4 Lightbox (W22)

W22 becomes real: a 92 % scrim, the image at fit-to-window, the name and size, Open, Save a copy, and
close on Esc or a scrim click. Only the one image: there is no next or previous.

### 3.5 Platform actions

These are new `expect` functions in `org.yapyap.gui.platform`:

| Function                                              | Desktop (JVM)                                                   | Android / iOS |
|-------------------------------------------------------|-----------------------------------------------------------------|---------------|
| `openFile(source: FileSource)`                        | `Desktop.open` on the path                                      | no-op + toast |
| `saveCopy(source: FileSource, suggestedName: String)` | save dialog, then a copy on `Dispatchers.IO`                    | no-op + toast |
| `pickFiles(): List<PickedFileInfo>`                   | `FileDialog` (multi-select); MIME from `Files.probeContentType` | empty + toast |

`openUrl`'s Android actual is still empty; that stays M4 work. The capabilities flags record that
the mobile actions are stubs.

## 4. Sending files

- **Picking.** The composer's `+` opens `pickFiles`. The picked files show as chips in an **attach tray** above the
  composer, each with a "Keep a copy" toggle and a remove ×. The core takes
  whatever the GUI passes (`PickedFile.keepCopy`).
- **The "Keep a copy" default** is on for files up to a GUI setting, `FilePrefs.keepCopyMaxBytes`,
  and off above it, so big files are referenced by default. It is the GUI's own setting: the GUI
  does not read the core's config for it. Its default is 250 MB, the same as the core's
  `autoDownloadMaxBytes` default.
- **Drag and drop (W23).** On the desktop, dropping files onto the chat shows W23's overlay (72 %
  scrim, "Drop to attach") and adds the dropped files to the same tray, through Compose's
  `dragAndDropTarget`. Mobile has no drop target.
- **Sending.** `sendMessage(roomId, Message(text, pickedFiles))`. `Preparing(sendId)` clears the tray
  at once. A send with files skips the optimistic text row: the preparing row (below) replaces it.
- **The preparing row.** `ChatController` reads `messaging.outgoingSends` for this room and shows each
  send as a pending row: its text, and per file the name and `hashedBytes / totalBytes`.
    - `Sent(messageId)`: once that message is in the window, `acknowledgeSend`. Refused files show as a
      toast naming them (`RefusalText`).
    - `Failed`: the row shows the refusal with Retry, which re-sends the same picked files, and Dismiss,
      which acknowledges.
    - Cancel while preparing: `acknowledgeSend` (it cancels the hash).
- **Budget.** The byte budget check stays the core's (`TooLarge`); the GUI shows the refusal and
  never pre-computes the encoded attachment size.

## 5. The files page

### 5.1 Where it lives

**Recommended:** a new **Files** section in the Settings modal, between Chat and Notifications. The
page exists to manage storage ("clear out the app storage the proper way"), which is a settings job,
and the modal already has sections and a compact single-pane mode. The alternative is a full page
that replaces the chat, like Friends (W24); see §9.

### 5.2 Content

- **Header:** "Files on this device", the storage the copies use (the sum of `totalBytes` over rows
  with `storage == COPY`, plus the received bytes of rows still arriving), and the row count.
- **Filters:** room (from `origin.roomId`; "Not sent yet" for a null origin), kind (Images / Other),
  and "Sent by me" / "Received".
- **Row:** a 40 dp thumbnail (an Available image, through the same loader) or the file icon, then:
    - the name and the size;
    - a storage badge, `Copy` or `Linked` for REFERENCE;
    - the origin as "from Alice in #room · 3 Nov", which opens the room (§5.3);
    - the state as on the card: progress, or "Original missing" when a SOURCE_LOST file reads as
      `NotDownloaded`;
    - actions: Open and Save a copy when Available, Cancel while arriving, and Delete.
- **Delete** always goes through `ConfirmDialog`, with copy that depends on the row:
    - our own sent file (`origin.senderAccountId == local`): "Members who haven't downloaded it yet may
      not be able to get it from anyone else";
    - REFERENCE: "Your original file isn't touched; YapYap stops sharing it";
    - a COPY: "Frees {size}".
- **Refresh:** read `storedFiles()` when the page opens, and re-read it on any `fileChanges`
  (debounced 500 ms) while it is open. The core sends one full list; nothing pages.

### 5.3 Jumping to the message

This pass opens the origin room only. Scrolling to the message is deferred (§9.5): it needs the
window to page back with `loadOlder` until the `messageId` loads or `hasMoreOlder` is false, then a
brief highlight, as a `ChatController.reveal(messageId)` with a page cap. A
`//TODO [File GUI]: jump to the message (docs/gui/11-files-and-embeds.md §5.3)` marks the spot.

## 6. Embeds (§7b, delivered here)

§7b stays the design. This section only adds what it left to implementation.

### 6.1 Extraction

`EmbedExtractor.extract(raw: String): List<EmbedCandidate(url, linkIndex)>` is a pure function over
the same transformed, code-masked text the inline renderer uses:

- Bare `https://…` and masked `[label](url)` links embed.
- `<https://…>` does not. Today the bare-URL regex excludes `<` and `>` but still matches the URL
  inside the brackets, so the tokenizer gets an explicit angle-link token that renders as a link
  with no embed.
- Links inside code spans or blocks never embed.
- The scheme is `http` or `https` only.
- `linkIndex` counts embeddable links in order. The message shows at most
  `EmbedPrefs.maxPerMessage` embeds (a GUI setting, default 5). When there are more, a
  "+N more previews" button under the last one expands the rest for that message. The expansion is
  per view and is not saved, and the hidden ones are not fetched until they are expanded.

§7b's decision table becomes a table-driven test for this function.

### 6.2 Fetch

There is one Ktor `HttpClient` for embeds. It is not Tor and not core, as §7b decided. The fetch rules:

- **Timeouts:** 5 s to connect, 10 s in total.
- **Redirects:** at most 3, and a redirect to a non-http (s) scheme is refused. Ktor's redirect plugin
  has no count limit, so a small interceptor counts.
- **Content types:** `image/*` goes to Coil; `text/html` goes to the OG scan; anything else is
  "no embed".
- **Byte caps:** images up to 10 MB. HTML is read only for its first 512 KB, and the scan stops at
  `</head>`.
- **OG scan:** a strict pass over `<meta property="og:…" content="…">` and `<meta name="…">` tags,
  plus `<title>` as the fallback. There is no DOM and nothing is executed. The entities in values are
  decoded, and each value is capped in length.
- **Failures** are cached for 1 hour in the meta sidecar (`failedAt`), so an offscreen-onscreen
  scroll does not refetch a dead link.
- **Fetch on view:** only a composed embed fetches, and leaving composition cancels its fetch.

### 6.3 Rendering

- **Image URL:** the same inline image as an attachment (§3.3), and a click opens the lightbox.
- **Page:** a card with a 4 dp left bar, the site name (12 muted), the title as a link (14 medium),
  the description (3 lines max), and `og:image` as a thumbnail at the right, or as a large image when
  `og:image:width` is 400 or more.
- **States:** loading is a skeleton of the card's final size with no fake text. Failed or offline
  collapses to the plain link that is already in the text. There is no error card, because the link
  is right there.
- **Dismissal:** a hover-revealed × on desktop and "Hide preview" in the context menu. It writes
  `"${messageId}:${linkIndex}"` through `EmbedPrefs.withDismissed`, which already exists, and the
  extractor's caller filters dismissed keys before any fetch.

### 6.4 Settings rows

These go in the Chat pane, under a new "Text & images" heading:

- "Show embeds and link previews": `previewsEnabled`. Off means plain links and nothing fetched.
- Cache size limit: 64 / 256 / 512 MB / 1 GB chips, writing `cacheMaxBytes`.
- Keep cached previews for: 7 / 30 / 90 days, writing `cacheRetentionDays`.
- "Clear cached previews", with the honest note "Previews are cached unencrypted on this device."
- "Previews per message": 1 / 3 / 5 / 10 chips, writing `maxPerMessage`.
- "Keep a copy of files up to": the same chip style, writing `FilePrefs.keepCopyMaxBytes` (§4).

### 6.5 Sweep

At startup, on `Dispatchers.IO`, the sweep deletes meta sidecars older than `cacheRetentionDays`.
Coil's disk cache has no age limit, so the sweep also removes Coil entries older than the retention
by their file modification time, through `DiskCache.remove(key)` when the meta names the URL, and
otherwise by mtime. Size stays Coil's LRU. This is §7b's "~80 lines of GC".

## 7. Code layout

- `gui/media/`: `ImageLoading` (the loader, `LocalYapImageLoader` and the `FileSource` mapper),
  `Lightbox` (W22, opened through `LocalOpenLightbox`), `MediaKind` (the MIME to kind mapping).
- `gui/files/`: `FilesController` (`LocalFilesController`), `AttachmentView` (inline image and file card,
  which replace `FileCard`), `AttachmentPresentation` (the pure §3.2 table), `FileActions` (open and
  save a copy, with toasts), `AttachTray`, `OutgoingSendRow`, `ByteSizes` (`formatBytes`), and the
  files page: `FilesPane`, `StoredFilesController`, `StorageSummary` (pure; tested).
- `gui/embeds/`: `EmbedExtractor` (pure), `OgParser` (pure), `EmbedHttp` (the client with the rules in
  §6.2), `EmbedPreviews` (one preview per URL, the sidecar JSON, clear and the sweep;
  `LocalEmbedPreviews`), `MessageEmbeds` (`selectEmbeds`, pure; the "+N more previews" button) and
  `EmbedCard`.
- `gui/platform/`: the `expect`/`actual` functions in §3.5, plus `Modifier.fileDropTarget` for W23.
- `Capabilities`: `attachments`, `inlinePreviews` and `embeds` are true.
- `UiPreferences` gains `files: FilePrefs(keepCopyMaxBytes = 250 MB)` and
  `EmbedPrefs.maxPerMessage = 5`. Both have defaults, so old prefs files decode unchanged. Views
  under `MessageBody` reach the prefs through `LocalUiPreferences`.
- **Dependencies** (`libs.versions.toml`): Coil 3.4.0 (`coil-compose`, `coil-network-ktor3`; the
  newest that targets CMP 1.9 and Kotlin 2.3), `ktor-client-core` 3.4.2 and the engines (`ktor-client-java` on the JVM,
  `-okhttp` on Android, `-darwin` on iOS), and `ktor-client-mock`
  for tests.

## 8. Tests

Common unit tests, all pure or run against a hand-written `FakeFileTransferService` (the interface is
public GUI API):

- **`FilesController`:** conflation (100 changes, few reads); no lost change when one arrives during
  the first read; unwatch drops the entry; ref-counting.
- **The §3.2 state × kind table:** table-driven, over a pure `attachmentPresentation(state, mime)`.
- **`StorageSummary`:** the COPY sum, arriving bytes, the room and kind filters, and a null origin.
- **The `ChatController` preparing row:** `Preparing` → `Sent` acknowledges only once the message
  is in the window; `Failed` → Retry re-sends the picked files.
- **`EmbedExtractor`:** every row of §7b's table, plus the 5-embed cap, `linkIndex` stability, and
  dismissed keys.
- **`OgParser`:** golden files with hostile input: malformed HTML, entities, a missing head, a
  `</head>` past the cap, and huge attribute values.
- **The sweep:** the age cutoff over a fake clock and a temp folder (JVM).
- **Not unit-tested:** the redirect, content-type and byte-cap rules sit in `EmbedFetcher`. They get a
  JVM test against Ktor's `MockEngine`.

## 9. Owner's decisions (30 November 2026)

1. **The files page** is a Settings section (§5.1).
2. **"Keep a copy" defaults** to on up to a GUI setting, `keepCopyMaxBytes`, and off above it. The GUI
   does not read the core config for it; its default matches `autoDownloadMaxBytes`'s 250 MB (§4).
3. **Image dimensions in `MessageAttachment`** come later. A TODO on `InlineImage` marks the spot (§3.3); for now an
   arriving image makes its row grow.
4. **Embeds per message** are a GUI setting (default 5), with a "+N more previews" button on the
   message (§6.1).
5. **Jump to message from the files page** is deferred; this pass opens the room (§5.3).
6. **Drag and drop (W23)** is in this pass, on the desktop (§4).
