package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.yapyap.orchestrator.file.FileSource

/** A file the user picked or dropped, before the attach tray turns it into a `PickedFile`. */
data class LocalFile(
    val name: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val source: FileSource,
)

/** Opens [source] in the system's default app. Throws when the platform cannot open files yet. */
expect suspend fun openFile(source: FileSource)

/**
 * Asks the user where to save a copy of [source], offering [suggestedName], and copies it there.
 * Returns false when the user cancels; throws on an I/O failure or where the platform cannot save.
 */
expect suspend fun saveFileCopy(source: FileSource, suggestedName: String): Boolean

/** The system's multi-select file picker; empty when the user cancels. Throws where unsupported. */
expect suspend fun pickFiles(): List<LocalFile>

/** The file extensions [pickImage] offers: the raster formats a profile image may have. */
val PICKABLE_IMAGE_EXTENSIONS: List<String> = listOf("png", "jpg", "jpeg", "gif", "webp")

/** The system's file picker for one image, offering only [PICKABLE_IMAGE_EXTENSIONS]; null when the user cancels. Throws where unsupported. */
expect suspend fun pickImage(): LocalFile?

/**
 * Makes this element accept dropped files: [onHover] reports a file drag entering and leaving,
 * [onDrop] gets the dropped files. Unchanged where the platform has no file drops. Composable so
 * the drop target outlives recompositions: a drag in progress belongs to the target it entered.
 */
@Composable
expect fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier
