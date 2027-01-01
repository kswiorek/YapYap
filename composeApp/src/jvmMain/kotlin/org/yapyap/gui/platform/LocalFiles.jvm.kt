package org.yapyap.gui.platform

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.file_dialog_attach_files
import yapyap.composeapp.generated.resources.file_dialog_choose_image
import yapyap.composeapp.generated.resources.file_dialog_images_filter
import yapyap.composeapp.generated.resources.file_dialog_save_copy
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.io.files.Path as IoPath

actual suspend fun openFile(source: FileSource, name: String, mimeType: String?) {
    val file = source.localFile()
    withContext(Dispatchers.IO) {
        val opening = xdgOpen(file.absolutePath)
        if (opening == null) {
            Desktop.getDesktop().open(if (file.name == name) file else namedCopy(file, name))
        } else {
            val exit = runInterruptible { opening.waitFor() }
            if (exit != 0) throw IOException("xdg-open failed with $exit")
        }
    }
}

actual suspend fun saveFileCopy(source: FileSource, suggestedName: String, mimeType: String?): Boolean {
    val from = source.localFile()
    val title = getString(Res.string.file_dialog_save_copy)
    val portal = PortalFileDialogs.available
    val target = if (portal != null) {
        portal.save(title, suggestedName)
    } else {
        withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, title, FileDialog.SAVE)
            dialog.file = if (DesktopOs.current == DesktopOs.Windows) windowsFileName(suggestedName) else suggestedName
            dialog.isVisible = true
            dialog.files.firstOrNull()
        }
    } ?: return false
    withContext(Dispatchers.IO) {
        Files.copy(from.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    return true
}

actual suspend fun pickFiles(): List<LocalFile> {
    val title = getString(Res.string.file_dialog_attach_files)
    val portal = PortalFileDialogs.available
    val picked = if (portal != null) {
        portal.open(title)
    } else {
        withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
            dialog.isMultipleMode = true
            dialog.isVisible = true
            dialog.files.toList()
        }
    }
    return withContext(Dispatchers.IO) { picked.map { it.toLocalFile() } }
}

actual suspend fun pickPhotos(): List<LocalFile> =
    throw UnsupportedOperationException("A desktop has no photo picker")

actual suspend fun pickImage(): LocalFile? {
    val picked = pickOneFile(
        title = getString(Res.string.file_dialog_choose_image),
        filterName = getString(Res.string.file_dialog_images_filter),
        extensions = PICKABLE_IMAGE_EXTENSIONS,
    ) ?: return null
    return withContext(Dispatchers.IO) { picked.toLocalFile() }
}

actual suspend fun pickTextFile(title: String, filterName: String, extensions: List<String>, maxBytes: Long): String? {
    val picked = pickOneFile(title, filterName, extensions) ?: return null
    return withContext(Dispatchers.IO) {
        require(picked.length() <= maxBytes) { "${picked.name} is larger than $maxBytes bytes" }
        picked.readText()
    }
}

actual suspend fun copyImageToClipboard(source: FileSource, name: String, mimeType: String?) =
    withContext(Dispatchers.IO) { copyPicture(source.localFile(), Toolkit.getDefaultToolkit().systemClipboard) }

actual fun clipboardHasFiles(): Boolean = hasFiles(Toolkit.getDefaultToolkit().systemClipboard)

actual suspend fun readClipboardFiles(): List<LocalFile> =
    withContext(Dispatchers.IO) { readFiles(Toolkit.getDefaultToolkit().systemClipboard) }

/** One file from the portal's or AWT's open dialog, offering only [extensions]; null when the user cancels. */
private suspend fun pickOneFile(title: String, filterName: String, extensions: List<String>): File? {
    val portal = PortalFileDialogs.available
    return if (portal != null) {
        val globs = extensions.flatMap { listOf("*.$it", "*.${it.uppercase()}") }
        portal.openOne(title, PortalFileFilter(filterName, globs))
    } else {
        withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
            // The name filter is honoured on Linux and macOS, the wildcard file name on Windows.
            dialog.setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in extensions }
            dialog.file = extensions.joinToString(";") { "*.$it" }
            dialog.isVisible = true
            dialog.files.firstOrNull()
        }
    }
}

/**
 * One target for the element's lifetime. Showing the drop overlay recomposes the chat mid-drag; a
 * target rebuilt then is not the one the drag entered, so the first drop was lost and the overlay
 * stayed until a second drag.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier {
    val currentOnHover by rememberUpdatedState(onHover)
    val currentOnDrop by rememberUpdatedState(onDrop)
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = currentOnHover(true)

            override fun onExited(event: DragAndDropEvent) = currentOnHover(false)

            override fun onEnded(event: DragAndDropEvent) = currentOnHover(false)

            override fun onDrop(event: DragAndDropEvent): Boolean {
                currentOnHover(false)
                val files = (event.dragData() as? DragData.FilesList)?.readFiles().orEmpty()
                    .map { File(URI(it)) }
                    .filter { it.isFile }
                    .map { it.toLocalFile() }
                if (files.isEmpty()) return false
                currentOnDrop(files)
                return true
            }
        }
    }
    return dragAndDropTarget(shouldStartDragAndDrop = ::carriesFiles, target = target)
}

@OptIn(ExperimentalComposeUiApi::class)
private fun carriesFiles(event: DragAndDropEvent): Boolean = event.dragData() is DragData.FilesList

private fun FileSource.localFile(): File = when (this) {
    is FileSource.LocalPath -> File(path.toString())
    is FileSource.ContentUri -> throw UnsupportedOperationException("Content URIs exist only on Android")
}

internal fun File.toLocalFile() = LocalFile(
    name = name,
    mimeType = runCatching { Files.probeContentType(toPath()) }.getOrNull(),
    sizeBytes = length(),
    source = FileSource.LocalPath(IoPath(absolutePath)),
)
