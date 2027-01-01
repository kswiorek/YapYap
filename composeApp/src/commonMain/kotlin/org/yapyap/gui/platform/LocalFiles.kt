package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.yapyap.orchestrator.file.FileSource

/**
 * A file the user picked, dropped or shared into the app, before the attach tray turns it into a `PickedFile`.
 * [copyOnly] marks one the app may read only for a while (Android grants a shared file for as long as the activity
 * lives, a pasted picture is a temporary file): it must be sent as a copy, since a reference could not be read later.
 */
data class LocalFile(
    val name: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val source: FileSource,
    val copyOnly: Boolean = false,
)

/**
 * Opens [source] in the system's default app for [mimeType]. [name] is the file's own name, which the app may show:
 * a received file is stored under its id. Throws when nothing can open it or the platform cannot open files yet.
 */
expect suspend fun openFile(source: FileSource, name: String, mimeType: String?)

/**
 * Asks the user where to save a copy of [source], offering [suggestedName], and copies it there.
 * Returns false when the user cancels; throws on an I/O failure or where the platform cannot save.
 */
expect suspend fun saveFileCopy(source: FileSource, suggestedName: String, mimeType: String?): Boolean

/** The system's multi-select file picker; empty when the user cancels. Throws where unsupported. */
expect suspend fun pickFiles(): List<LocalFile>

/**
 * The system's picker of photos and videos, several at once; empty when the user cancels. Throws where unsupported: only
 * a phone has one (`Capabilities.photoPicker`).
 */
expect suspend fun pickPhotos(): List<LocalFile>

/**
 * Puts the picture in [source] on the system clipboard, where other apps and [readClipboardFiles] take it from. The
 * desktop copies its pixels, of a GIF the first frame; a phone hands over the file as it is. Throws when it can't be read.
 */
expect suspend fun copyImageToClipboard(source: FileSource, name: String, mimeType: String?)

/**
 * Whether a paste is about files: a picture, or on the desktop also ones copied in a file manager, unless there is real
 * text beside it (a table copied from an office app brings a picture of itself, and its text is meant).
 */
expect fun clipboardHasFiles(): Boolean

/** The files [clipboardHasFiles] found; a picture becomes a [LocalFile.copyOnly] file. Throws when they can't be read. */
expect suspend fun readClipboardFiles(): List<LocalFile>

/** The file extensions [pickImage] offers: the raster formats a profile image may have. */
val PICKABLE_IMAGE_EXTENSIONS: List<String> = listOf("png", "jpg", "jpeg", "gif", "webp")

/** The system's file picker for one image, offering only [PICKABLE_IMAGE_EXTENSIONS]; null when the user cancels. Throws where unsupported. */
expect suspend fun pickImage(): LocalFile?

/**
 * The system's file picker for one small text file titled [title], offering the files that end in one of [extensions]
 * (filter named [filterName]), and the file's text as UTF-8; null when the user cancels. Throws when the file is larger
 * than [maxBytes] or can't be read, and where unsupported: only the desktop picks files this way, a push gateway's.
 */
expect suspend fun pickTextFile(title: String, filterName: String, extensions: List<String>, maxBytes: Long): String?

/**
 * Makes this element accept dropped files: [onHover] reports a file drag entering and leaving,
 * [onDrop] gets the dropped files. Unchanged where the platform has no file drops. Composable so
 * the drop target outlives recompositions: a drag in progress belongs to the target it entered.
 */
@Composable
expect fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier
