# Files and embeds: the GUI design

This document designs the GUI side of files and link embeds as one piece of work. Both need the
same image pipeline (decode, size, memory cache) and the same "media in a message" layout. The core
API this builds on is [`../file/gui-surface.md`](../file/gui-surface.md); its §5 lists the GUI notes
this design turns into screens. The embed design of record is
[`07-implementation-plan.md`](../../history/gui/07-implementation-plan.md) §7b (milestone M5); this document keeps it
and only adds what it did not settle.

**Status: built** (30 November 2026, desktop; Android's file actions and sharing in, 14 December 2026, mobile plan
Phase 7). The owner's decisions are recorded in §9.

## 1. Scope

| Piece                        | Today                                                    | After                                                                   |
|------------------------------|----------------------------------------------------------|-------------------------------------------------------------------------|
| Attachment on a message      | `FileCard` with name, size, `Soon` chip                  | Inline image or a file card with its state: Download, progress, Open    |
| Attachment lightbox (W22)    | stub                                                     | Real: full-size image, Open, Save a copy                                |
| Sending files (composer `+`) | `/* M3: file picker stub */`                             | Picker, attach tray, preparing row from `outgoingSends`                 |
| Files page                   | none                                                     | Everything this device stores, with origin, storage used and Delete     |
| Link embeds (§7b)            | `Capabilities.embeds = false`, prefs fields exist unused | Image embeds and OG page cards, both suppressions, cache, settings rows |
| Drag-and-drop overlay (W23)  | stub                                                     | Real on desktop: drop files onto the chat, into the same attach tray    |

The desktop was the target. Android has the file actions since mobile Phase 7: the system's picker, save dialog
and viewers (§3.6), touch paths to what hover shows (§3.3, §3.4) and files shared in from other apps (§4). iOS has
the file actions too, and takes files shared in through a share extension (§4).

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
- **Animation:** GIFs play inline, looping, on every platform. The desktop and iOS decode them frame by frame with
  Skia's `Codec` into one working bitmap, and free each frame once a later one is on screen, so memory stays at a few
  frames, with no new dependency. The code is theirs together (`skiaMain`). Link embeds animate there too: once Coil has the image in its disk cache, `WebImage` checks the cached bytes (`isAnimatedSignature`: a GIF, or a
  WebP whose header sets the animation flag) and Skia plays that same cache entry, so nothing is downloaded twice.
  Android uses Coil's `coil-gif`
  decoder (`AnimatedImageDecoder`), registered through `addPlatformDecoders()`. Details in §3.4 and §6.3.

## 3. File state in the GUI

### 3.1 `FilesController`

A shell-scoped controller (it lives as long as the runtime, beside `RoomsController`). It keeps one
`StateFlow<Map<FileId, FileState>>` for the files currently on screen:

```kotlin
class FilesController(scope: CoroutineScope, private val files: FileTransferService) {
    val states: StateFlow<Map<FileId, FileState>>
    fun watch(fileId: FileId)    // ref-counted; the first watch reads fileState
    fun unwatch(fileId: FileId)  // the last unwatch keeps the entry among the 256 most recent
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
- **Recently shown files keep their state.** The last unwatch keeps the file's last state, for up to 256 files, and the
  next watch re-reads it, so a message scrolled back into view shows its media at once instead of a card first. The
  row's height is held by the list itself (§3.3).

### 3.2 What each state renders

The attachment metadata (`MessageAttachment`) is always known; the state decides the rest:

| `FileState`                | Image (`image/png`, `jpeg`, `webp`, `bmp`)                                 | GIF (`image/gif`)                              | Video (`mp4`, `webm`, `quicktime`, `x-matroska`)        | Any other file            |
|----------------------------|----------------------------------------------------------------------------|------------------------------------------------|---------------------------------------------------------|---------------------------|
| `Available`                | inline image (§3.3); click → lightbox                                      | plays inline, looping (§3.4); click → lightbox | poster, then inline player (§3.4); full view → lightbox | card + Open + Save a copy |
| `Receiving(r, t, stalled)` | card + progress bar `r / t` + Cancel; "Waiting for a source…" when stalled | same                                           | same                                                    | same                      |
| `Requesting(false)`        | card + "Requesting…" (indeterminate) + Cancel                              | same                                           | same                                                    | same                      |
| `Requesting(true)`         | card + "No one online has this file yet" + Cancel                          | same                                           | same                                                    | same                      |
| `NotDownloaded`            | card + Download                                                            | same                                           | same                                                    | same                      |
| `NoSpace`                  | card + "Not enough space" + Download                                       | same                                           | same                                                    | same                      |
| `Failed`                   | card + "Download failed" + Download                                        | same                                           | same                                                    | same                      |

The `when` over `FileState` is exhaustive with no `else`, so a new state breaks the GUI build (`gui-boundary.md`).

Every state other than `Available` draws the same card for a GIF or a video as for any other file. `AttachmentView`
picks the kind first: a video is `Other` when `videoPlaybackAvailable()` is false. When an image or GIF cannot be
decoded (corrupt, or a format Skia lacks, such as HEIC), or a video's player reports an error, the kind becomes
`Other` and the Available file card replaces the media: never a broken-image glyph.

### 3.3 Inline images

- The image fits inside a 400 × 300 dp box on the desktop and keeps its aspect ratio. It has radius 8 (`YapRadius`).
  Compact width uses the full column width with the same height cap.
- **The box is reserved from the message.** The sender reads an image's or video's size once, when the file is
  attached (`readMediaSize`, off the UI thread: the image header for PNG, GIF, JPEG, WebP and BMP; the container
  header for videos, with a rotated video's width and height already swapped), and sends it as
  `PickedFile.mediaSize`; `MessageAttachment.mediaSize` carries it to the receiver. `AttachmentView` sizes the
  image or GIF box from it (`reservedImageBox`: natural size at the screen density, scaled down to the caps, aspect
  kept), and the video poster and player take its aspect until their own header is read. The row has its final height
  from the first frame. A failed read or an unreadable format means no size and the old behaviour: the row grows when
  the image loads. The size is the stored pixels (no EXIF turn). The desktop and Android read it (Android through a
file descriptor on the path or the content URI); iOS sends none yet.
  The card shown while the file is not here (§3.2) does not reserve the box.
- **The chat list holds row heights** (`holdRowHeight`, `RowHeights` in `gui/screens/shell/`). A lazy list drops a
  row that scrolls out and composes it afresh when it comes back, and everything the row loads on its own (an image,
  a GIF's first frame, a video's poster, a link preview, a file's state) starts small and grows under the scroll.
  Each message row therefore keeps the last height it had at this width, for 1.5 s after it is composed, until its
  content is that tall again; then it follows the content. The scroll position no longer depends on what loads, for
  any kind of content. A row seen for the first time still grows once.
- On hover (desktop): the file name, the size, and Open and Save a copy buttons in the corner.
- A right-click on an attachment that is on this device opens the message's menu, which then starts with the file's
  Open and Save a copy, and for an image or GIF Copy image (`attachmentMenuItems`, `files/FileActions.kt`).
- On touch, where nothing hovers: a long-press on an attachment opens the message's action sheet, which then starts
  with the file's name and size and the same items; a tap still opens the lightbox, which has them too.
- Several image attachments on one message stack in their order. A grid is deferred.

### 3.4 Inline GIFs and videos

**GIFs** (`MediaKind.Animated`, `image/gif`) play inline on their own, looping, with no controls, in the same box as an
image (§3.3). A click opens the lightbox, which plays them too.

- **Desktop and iOS:** `AnimatedImage` decodes the GIF frame by frame with Skia's `Codec` into one working bitmap and
  frees each frame once a later one is on screen, so memory stays at a few frames. The file is read into memory once, to open the codec. A frame delay under 20 ms is shown as 100 ms. The
  animation stops when the GIF leaves composition.
- **Errors there:** a GIF that cannot be decoded before its first frame falls back to the file card. A decode error
  after that keeps the last frame on screen.
- **Android:** Coil's `coil-gif` decoder, registered by `addPlatformDecoders()`, plays the GIF through the same loader.
- The files page thumbnail is a still image through the loader, so a GIF there does not animate.

**Videos** (`MediaKind.Video`: `video/mp4`, `video/webm`, `video/quicktime`, `video/x-matroska`) get a light inline
player.

- The video's shape comes from its container header, read once per video (`readVideoShape`, §7). MP4 and MOV: the
  first track header with a picture size (`tkhd`), and its matrix's quarter turn. WebM and MKV: the first `Video`
  element's display size, else its pixel size, never turned. The shape is kept in memory beside the posters, 32 at
  most. The header is read in a few small reads. Until it is read, the box is 16:9; only when the header cannot be
  read does the box wait for the poster's shape.
- Before it plays, a video shows its first frame behind a play button (`VideoPoster`). The first time a video is shown,
  a muted player opens it playing (opened paused, the desktop backend never hands over a frame), its picture is drawn
  through a graphics layer and snapshotted as soon as the layer holds a frame (about 0.4 s), then the player is paused
  and released, since even a paused player copies a frame on every tick. A video that draws nothing within 3 s keeps a
  black poster. One capture runs at a time. The player that plays the video is built only on the first click.
- A phone video stored as a landscape frame plus a rotation is turned upright by the GUI (`Modifier.turned`), since
  GStreamer does not apply the rotation. The poster is captured upright.
- Posters are kept in memory only, 32 at most with the oldest dropped, and never written to disk, as §2 rejects
  thumbnail files. A player error during capture shows the file card.
- On the first click, `VideoPlayer` opens the file and starts playback. The poster and the player take the header's
  shape at a fixed height of 300 dp, the width follows the aspect ratio, and only a video too wide for the 400 dp cap
  gets narrower and shorter.
- The player reports its size only once, as it opens, and keeps 16:9 when the decoder has not reported it yet. The
  surface draws with `FillBounds`, so the picture fills the box even while the player's own value is stale. If the
  player's shape differs from the header's frame shape by more than 2 % once open, the player opens the file once more,
  at the same position, so it decodes at the right size.
- The control bar shows while the pointer is over the video and while it is paused. The seek slider has its own
  full-width row above the buttons: play or pause, position and duration, mute, and full view. Below 220 dp wide the
  time text is hidden, so a narrow portrait video keeps a usable bar. A click on the picture toggles play and pause.
  While paused, a play button shows in the centre.
- **On touch** (`touchInput()`) a playing video shows no controls until it is tapped: a tap shows the bar and a pause
  button in the centre for 3 s, each touch on them starts the 3 s again, and a tap while they show hides them. A tap
  on a paused or ended video plays it with the controls showing.
- **Full view** pauses the inline player and opens the lightbox at the same position (§3.5). When the lightbox closes,
  the inline video shows its poster (its first frame) again.
- The hover panel (name, size, Open, Save a copy) shows over a poster. It is hidden while the video plays, which keeps
  its own control bar.
- **Library:** ComposeMediaPlayer 0.10.0 (`io.github.kdroidfilter:composemediaplayer`, MIT). The 0.10.x line is the last
  built on Kotlin 2.3 and Compose 1.10. Backends: GStreamer on Linux, Media Foundation on Windows, AVPlayer on macOS and
  iOS, Media3 on Android.
- **`kotlinx-coroutines-test` is excluded from it:** the library lists it as a runtime dependency by mistake. It
  registers a main dispatcher by name whose class ProGuard strips, so `Dispatchers.Main` failed inside the player and no
  video played in the desktop's release build.
- **Linux needs GStreamer installed on the host, with codecs such as H.264.** Without it, videos show as file cards.
- **Fallback:** `videoPlaybackAvailable()` loads the desktop native bridge class (Linux, macOS or Windows) once per
  process. If that fails, or the OS is none of these, a video shows as the file card (Open, Save a copy). A player error
  after play does the same. Android and iOS report the player as available.

### 3.5 Lightbox (W22)

W22 shows one item: an image, a GIF or a video (`LightboxMedia`, with its kind and, for a video, a start position). The
shell hosts the one lightbox, so media opens over the whole window from the chat, a thread or a search result. It
is fit to the window over a 92 % scrim, with the name and size, Open, Save a copy, and close on Esc or a scrim click.
A long name is cut short, so the buttons stay on a phone's screen. There is still no next or previous.

- An image or GIF zooms, and turns by 90 degrees with the buttons beside the close button, or `R` and Shift+`R`. The turn is
  only for looking: the file, and a copy saved from here, stay as they were.
- An image or GIF has a Copy image button beside the turn buttons.
- A GIF plays looping, as it does inline.
- A video starts at the inline player's position (`startAt`, on the 0 to 1000 scale) once its media is open. It has the
  control bar of §3.4 without the full-view button. A playback error here is not reported; Open still works.
- The lightbox video uses the same `VideoPlayer` as the inline one, so it takes the same header shape, turn and reopen
  rule (§3.4).

### 3.6 Platform actions

These are `expect` functions in `org.yapyap.gui.platform` (`LocalFiles.kt`). Open and save take the file's name and
MIME type, since a stored copy is named by its `fileId` and has no extension to tell a viewer what it is.

- **`openFile(source, name, mimeType)`.** Desktop: `xdg-open` on the path on Linux, which looks at the content. Windows
  and macOS choose the program by the extension, so there a stored copy is opened as a copy of its own under the file's
  name (`namedCopy`), which on Windows is marked as coming from the internet, so that Windows warns before it runs a program.
  Android: `ACTION_VIEW` with a read
  grant, on the original's content URI for a reference, on `StoredFileProvider`'s URI for a stored copy (it reports
  the file's name and type to the viewer).
- **`saveFileCopy(source, suggestedName, mimeType)`.** Desktop: a save dialog, then a copy on `Dispatchers.IO`;
  on Windows the dialog suggests the name without what Windows does not allow in one (`windowsFileName`).
  Android: the system save dialog (`ACTION_CREATE_DOCUMENT` with the file's type), then a copy on `Dispatchers.IO`;
  a copy that fails deletes the new document. iOS: the Files dialog, which copies the file itself.
- **`copyImageToClipboard(source, name, mimeType)`.** Desktop: the decoded pixels, of a GIF the first frame, since that
  is what other programs paste. Android: the URI Open uses, which the system lets the app that pastes it read. iOS:
  the file's bytes under its type.
- **`clipboardHasFiles()`, `readClipboardFiles()`.** What a paste would attach (§4).
- **`pickFiles(): List<LocalFile>`.** Desktop: `FileDialog` (multi-select), the MIME from `Files.probeContentType`.
  Android: the system picker (`ACTION_OPEN_DOCUMENT`, any type, multi-select); each document's read grant is made
  persistent and its source is `FileSource.ContentUri`; one whose grant cannot be kept is copy-only. iOS: the document
  picker (`SystemScreens`); the app gets a copy of its own, so every pick is copy-only.
- **`pickPhotos(): List<LocalFile>`.** The phones only (`Capabilities.photoPicker`), where the composer's `+` opens a
  sheet that asks for Photos or Files. Android: the system photo picker (`PickMultipleVisualMedia`), which needs no
  permission and whose grants persist like a document's. iOS: `PHPickerViewController`, copy-only.

On iOS a file is opened in the system's preview (QuickLook), and is opened and saved under its own name through a
hard link in the temporary directory (`PickedFiles`), which the next launch empties. When no app on an Android device
or a desktop views a file's type, Open shows the open-failed toast; Save a copy still works.

**Android notes.**

- **The activity-result bridge** (`DocumentRequests`, `gui/platform/`): `MainActivity` registers the picker's and
  the save dialog's launchers on every instance, and a request waits in the process for the result. If the activity
  was recreated meanwhile (a configuration change it does not handle in place, such as dark mode) or the process
  died, whoever asked is gone; the result still arrives at the new instance's launcher. Picked documents are then
  offered as a share (§4), so the user picks the room again; a document the save dialog created is deleted, since
  nothing will write it.
- **References and grants.** A referenced original is read through its content URI for as long as the app holds the
  persisted grant. Android keeps at most 512 of them per app and drops the oldest first, so an original attached long
  ago can be lost to YapYap (the files page's "Original missing", §5.2) once hundreds of newer ones were picked.
- **Stored copies** live in `filesDir/yapyap/files/store/`, which `StoredFileProvider` (a `FileProvider` declared in
  `androidApp`'s manifest, paths in `res/xml/file_paths.xml`) serves and nothing else.
- The viewer starts from the activity on screen, so back returns to YapYap.
- `readImageSize` and `readVideoShape` read the header through a file descriptor (`media/ReadHeader.android.kt`). Coil,
  the GIF decoder and Media3 read both kinds of source as they are.

## 4. Sending files

- **Picking.** The composer's `+` opens `pickFiles`. The picked files show as tiles in an **attach tray** above the
  composer, a picture as itself and another file by its name and size, each with a "Keep a copy" checkbox and a remove ×.
  On a Compact window they are one row that scrolls. Files not sent yet wait for the room's chat to open again, while the
  app runs. The core takes
  whatever the GUI passes (`PickedFile.keepCopy`).
- **The "Keep a copy" default** is on for files up to a GUI setting, `FilePrefs.keepCopyMaxBytes`,
  and off above it, so big files are referenced by default. It is the GUI's own setting: the GUI
  does not read the core's config for it. Its default is 250 MB, the same as the core's
  `autoDownloadMaxBytes` default.
- **Drag and drop (W23).** On the desktop, dropping files onto the chat shows W23's overlay (72 %
  scrim, "Drop to attach") and adds the dropped files to the same tray, through Compose's
  `dragAndDropTarget`. `Modifier.fileDropTarget` is `@Composable` and keeps one drop target for the element's
  lifetime. Showing the overlay recomposes the chat mid-drag; a target rebuilt then is not the one the drag entered,
  so the first drop was lost and the overlay stayed until a second drag. Mobile has no drop target.
- **Pasted.** Ctrl+V or Paste in the text menu of the chat's composer attaches a picture, on the desktop also files
  copied in a file manager (`platform/ClipboardFiles.kt`); text is pasted as before, also when a picture of it is on
  the clipboard beside it. Files are attached from where they are. A picture becomes a temporary file, so it is
  copy-only: on the desktop a PNG that is deleted when the app closes; on Android a copy in the cache
  (`PastedPictures`), since the app may read a pasted picture only until the clipboard moves on; on iOS a file of
  `PickedFiles`. Compose offers Paste for text only, so `FilePasteArea` adds it to the menu, and on Android it also
  takes the pictures a keyboard inserts. On Wayland, AWT waits 100 ms for the program that holds the picture, less than
  many need to encode a large screenshot; `platform/WaylandClipboard.kt` then asks again and waits up to
  10 s. A thread's composer takes text only, as it has no attachments. On iOS, Compose's long press in a text field only
  moves the cursor, and its menu opens on a second tap at the cursor; `Modifier.longPressTextMenu`, on every text field,
  opens it with Paste when a long press ends, once the keyboard is up.
- **Shared from another app (Android).** YapYap takes `ACTION_SEND` and `ACTION_SEND_MULTIPLE` of any type
  (`gui/session/ShareReceiver.kt`). The shell asks "Share to which room?" in the quick switcher, opens the room, and
  puts the files in its tray and any shared text in the composer. A shared file is copy-only: the grant lasts only
  while the receiving activity lives, so its tile has no "Keep a copy" checkbox (`LocalFile.copyOnly`). The activity
  is `singleTask`, so a share reaches the running app through `onNewIntent`; a share replayed from recents is ignored,
  as its grant is gone.
- **Shared from another app (iOS).** iOS puts an app in the share sheet through an extension, a process of its own
  without the app's data: `iosApp/ShareExtension` (up to 100 files, or a text or link). It copies the share into the
  app group's `Library/Caches/shares`, which no backup holds, and opens the app with `yapyap://share`. iOS has no
  supported call for that, so when it fails the extension asks the user to open YapYap. `gui/session/IosShares.kt` takes
  what waits there when the app opens that way or becomes active, and the shell asks for the room as on Android.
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
  and "Sent by me" / "Received". Images cover still images and GIFs; videos fall under Other, with all other files.
- **Row:** a 40 dp thumbnail (an Available image or GIF, through the same loader; a GIF thumbnail is a still) or the
  file icon, then:
    - the name and the size;
    - a storage badge, `Copy` or `Linked` for REFERENCE;
    - the origin as "from Alice in #room · 3 Nov", which opens the message (§5.3);
    - the state as on the card: progress, or "Original missing" when a SOURCE_LOST file reads as
      `NotDownloaded`;
    - actions: Open and Save a copy when Available, Cancel while arriving, and Delete.
- **Delete** always goes through `ConfirmDialog`, with copy that depends on the row:
    - our own sent file (`origin.senderAccountId == local`): "Members who haven't downloaded it yet may
      not be able to get it from anyone else";
    - REFERENCE: "Your original file isn't touched; YapYap stops sharing it";
    - a COPY: "Frees {size}".

  The confirmation is drawn through `SettingsDialog`, at settings overlay level. A dialog drawn in place landed below
  the last row of the list, out of sight in a small window.
- **Refresh:** read `storedFiles()` when the page opens, and re-read it on any `fileChanges`
  (debounced 500 ms) while it is open. The core sends one full list; nothing pages.

### 5.3 Jumping to the message

A sent file's origin line is a link: it closes Settings, reads the message (`getMessage`, which says whether it sits
in a thread) and opens it where it lives. A message of the main chat reloads the room's window around it
(`RoomMessageWindow.jumpTo`), one inside a thread opens the Threads panel anchored on it
(`openThread(..., anchor)`); either way it is highlighted for a moment. A message this device cannot show (unknown
here, hidden) is a "not available" toast. The same path opens search hits (`MainShell.openMessage`).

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

- **Image URL:** `WebImage` at the inline size (up to 400 × 300 dp, `ContentScale.Inside`). A click opens the URL in the
  browser. A GIF or animated WebP plays here (§2).
- **Page:** a card with a 4 dp left bar, the site name (12 muted), the title as a link (14 medium),
  the description (3 lines max), and `og:image` as an 80 dp square at the right, or as a large image when
  `og:image:width` is 400 or more. Both page images are `WebImage`, so an animated one plays as §2 says.
- **GIF pages:** a link to a GIF site such as Tenor renders like an image link, not as a card. The rule is that
  `PagePreview.playerCard` is true and the page image's path (query and fragment ignored) ends in `.gif`
  (`PagePreview.isGifPage`). `playerCard` is true for `twitter:card` = `player` (trimmed, any case) or an `og:video`,
  `og:video:url` or `og:video:secure_url` meta. The GIF is the page's image, at the same size caps and animated
  as in the first bullet, and a click opens the page, not the image. If the image fails to load, the normal page
  card shows instead. A stored page preview whose `playerCard` is null (written before the field existed) counts as
  stale and is read from the web again, so old Tenor links turn into GIFs without waiting for the sweep.
  `EmbedPrefs.gifPagesAsGifs` (default true) turns the rule off, which brings back the page card.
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
- "Show GIF links as GIFs": `gifPagesAsGifs` (§6.3).
- "Previews per message": 1 / 3 / 5 / 10 chips, writing `maxPerMessage`.
- "Keep a copy of files up to": the same chip style, writing `FilePrefs.keepCopyMaxBytes` (§4).

### 6.5 Sweep

At startup, on `Dispatchers.IO`, the sweep deletes meta sidecars older than `cacheRetentionDays`.
Coil's disk cache has no age limit, so the sweep also removes Coil entries older than the retention
by their file modification time, through `DiskCache.remove(key)` when the meta names the URL, and
otherwise by mtime. Size stays Coil's LRU. This is §7b's "~80 lines of GC".

## 7. Code layout

- `gui/media/`: `ImageLoading` (the loader, `LocalYapImageLoader` and the `FileSource` mapper),
  `Lightbox` (W22, opened through `LocalOpenLightbox`, takes `LightboxMedia`), `MediaKind` (the MIME to kind mapping),
  `AnimatedImage` (GIFs, §3.4), `VideoPlayer` (the inline and lightbox player), `VideoPoster` (the first-frame poster,
  §3.4), `VideoShape` (`VideoShape`, the `ByteSource` reads, `containerShape` for MP4/MOV and WebM/MKV, and the
  `expect` `readVideoShape`; the desktop actual is `VideoShape.jvm.kt`, §3.4), `WebImage` (the link-embed image,
  `expect`, with `isAnimatedSignature` and `ANIMATED_SIGNATURE_BYTES`; the desktop and iOS actual is `WebImage.skia.kt`, §2),
  `VideoSupport` (`videoPlaybackAvailable`) and
  `PlatformDecoders` (`addPlatformDecoders`).
- `gui/screens/settings/`: `SettingsOverlay` (`SettingsDialog`, the overlay-level dialog slot of §5.2).
- `gui/files/`: `FilesController` (`LocalFilesController`), `AttachmentView` (inline image and file card,
  which replace `FileCard`), `AttachmentPresentation` (the pure §3.2 table), `FileActions` (open and
  save a copy, copy an image, with toasts; `attachmentMenuItems` for the message menu and sheet), `AttachTray`,
  `OutgoingSendRow`, `ByteSizes` (`formatBytes`), and the
  files page: `FilesPane`, `StoredFilesController`, `StorageSummary` (pure; tested).
- `gui/embeds/`: `EmbedExtractor` (pure), `OgParser` (pure), `EmbedHttp` (the client with the rules in
  §6.2), `EmbedPreviews` (one preview per URL, the sidecar JSON, clear and the sweep;
  `LocalEmbedPreviews`), `MessageEmbeds` (`selectEmbeds`, pure; the "+N more previews" button) and
  `EmbedCard` (a GIF page renders as the bare image, §6.3).
- `gui/platform/`: the `expect`/`actual` file functions (`LocalFiles`), plus `Modifier.fileDropTarget` for W23 (§4).
  Android adds `DocumentRequests` (the activity-result bridge) and `StoredFileProvider` (§3.6); `media/ReadHeader.android.kt`
  reads headers for the two `read*` actuals.
- Sharing in (Android, §4): `gui/session/IncomingShare.kt` and `YapSession.incomingShare` (common),
  `gui/session/ShareReceiver.kt` (androidMain), `gui/session/IosShares.kt` (iosMain) with `iosApp/ShareExtension`; the shell's `ShellDialog.ShareTo` asks for the room.
- `Capabilities`: `attachments`, `inlinePreviews` and `embeds` are true.
- `UiPreferences` gains `files: FilePrefs(keepCopyMaxBytes = 250 MB)` and
  `EmbedPrefs.maxPerMessage = 5`. Both have defaults, so old prefs files decode unchanged. Views
  under `MessageBody` reach the prefs through `LocalUiPreferences`.
- **Dependencies** (`libs.versions.toml`): Coil 3.4.0 (`coil-compose`, `coil-network-ktor3`; the
  newest that targets CMP 1.9 and Kotlin 2.3), `ktor-client-core` 3.6.2 and the engines (`ktor-client-okhttp` on the JVM,
  `-okhttp` on Android, `-darwin` on iOS), and `ktor-client-mock`
  for tests.
- **Media** (`libs.versions.toml`): `coil-gif` (Coil's GIF decoders, Android) and `composemediaplayer` 0.10.0 (the
  inline video player, §3.4).
- **Android** (`libs.versions.toml`): `androidx-activity` (the result launchers) and `androidx-core` (its
  `FileProvider`).

## 8. Tests

Common unit tests, all pure or run against a hand-written `FakeFileTransferService` (the interface is
public GUI API):

- **`FilesController`:** conflation (100 changes, few reads); no lost change when one arrives during
  the first read; the last unwatch keeps the last state, re-read on the next watch; ref-counting.
- **The §3.2 state × kind table:** table-driven, over a pure `attachmentPresentation(state, mime)`.
- **`StorageSummary`:** the COPY sum, arriving bytes, the room and kind filters, and a null origin.
- **The `ChatController` preparing row:** `Preparing` → `Sent` acknowledges only once the message
  is in the window; `Failed` → Retry re-sends the picked files.
- **`EmbedExtractor`:** every row of §7b's table, plus the 5-embed cap, `linkIndex` stability, and
  dismissed keys.
- **`OgParser`:** golden files with hostile input: malformed HTML, entities, a missing head, a
  `</head>` past the cap, and huge attribute values.
- **The sweep:** the age cutoff over a fake clock and a temp folder (JVM).
- **`containerShape`** (`VideoShapeTest`, over in-memory bytes the test builds): MP4 and MOV track headers (version 0
  and 1, the matrix's quarter turns, audio tracks skipped, an `mdat` before or after the moov); WebM and MKV `Video`
  sizes (display over pixel size, unknown-size Segment, a Cluster before Tracks); garbage, empty and truncated input.
- **Not unit-tested:** the redirect, content-type and byte-cap rules sit in `EmbedFetcher`. They get a
  JVM test against Ktor's `MockEngine`.

## 9. Owner's decisions (30 November 2026)

1. **The files page** is a Settings section (§5.1).
2. **"Keep a copy" defaults** to on up to a GUI setting, `keepCopyMaxBytes`, and off above it. The GUI
   does not read the core config for it; its default matches `autoDownloadMaxBytes`'s 250 MB (§4).
3. **Image dimensions in `MessageAttachment`** (done): the sender measures when attaching and the message carries
   `mediaSize`; the receiver reserves the box from it (§3.3).
4. **Embeds per message** are a GUI setting (default 5), with a "+N more previews" button on the
   message (§6.1).
5. **Jump to message from the files page** is done (§5.3).
6. **Drag and drop (W23)** is in this pass, on the desktop (§4).
7. **Media like Discord (1 December 2026).** GIFs autoplay inline, looping, with no controls. Videos get a light inline
   player with a poster, a control bar and a full view; both open the lightbox (§3.4, §3.5). The desktop plays GIFs
   with Skia's `Codec` and videos with ComposeMediaPlayer, which needs GStreamer on Linux. A video the native player
   cannot play shows as a file card. The files page counts GIFs as images and videos as Other (§5.2). A video poster is
   the video's first frame, captured
   once and kept in memory only, and link embeds animate GIFs and animated WebPs on the desktop from Coil's cache (§3.4,
   §6.3).
   Like Discord, a link to a GIF site such as Tenor shows as the bare GIF, controlled by a setting that is on by default
   (§6.3).
