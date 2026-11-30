package org.yapyap.gui.platform

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.file_dialog_attach_files
import yapyap.composeapp.generated.resources.file_dialog_save_copy
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.io.files.Path as IoPath

actual suspend fun openFile(source: FileSource) {
    val file = source.localFile()
    withContext(Dispatchers.IO) { Desktop.getDesktop().open(file) }
}

actual suspend fun saveFileCopy(source: FileSource, suggestedName: String): Boolean {
    val from = source.localFile()
    val title = getString(Res.string.file_dialog_save_copy)
    val portal = PortalFileDialogs.available
    val target = if (portal != null) {
        portal.save(title, suggestedName)
    } else {
        withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, title, FileDialog.SAVE)
            dialog.file = suggestedName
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

@OptIn(ExperimentalComposeUiApi::class)
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier =
    dragAndDropTarget(
        shouldStartDragAndDrop = { it.dragData() is DragData.FilesList },
        target = object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = onHover(true)

            override fun onExited(event: DragAndDropEvent) = onHover(false)

            override fun onEnded(event: DragAndDropEvent) = onHover(false)

            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = (event.dragData() as? DragData.FilesList)?.readFiles().orEmpty()
                    .map { File(URI(it)) }
                    .filter { it.isFile }
                    .map { it.toLocalFile() }
                if (files.isEmpty()) return false
                onDrop(files)
                return true
            }
        },
    )

private fun FileSource.localFile(): File = when (this) {
    is FileSource.LocalPath -> File(path.toString())
    is FileSource.ContentUri -> throw UnsupportedOperationException("Content URIs exist only on Android")
}

private fun File.toLocalFile() = LocalFile(
    name = name,
    mimeType = runCatching { Files.probeContentType(toPath()) }.getOrNull(),
    sizeBytes = length(),
    source = FileSource.LocalPath(IoPath(absolutePath)),
)
