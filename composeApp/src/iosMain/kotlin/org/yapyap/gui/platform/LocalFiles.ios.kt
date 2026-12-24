package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.yapyap.orchestrator.file.FileSource

// The iOS file actions are not built yet (mobile plan, phase 12).

actual suspend fun openFile(source: FileSource, name: String, mimeType: String?): Unit = unsupported()

actual suspend fun saveFileCopy(source: FileSource, suggestedName: String, mimeType: String?): Boolean =
    unsupported()

actual suspend fun pickFiles(): List<LocalFile> = unsupported()

actual suspend fun pickImage(): LocalFile? = unsupported()

actual suspend fun pickTextFile(title: String, filterName: String, extensions: List<String>, maxBytes: Long): String? =
    unsupported()

@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier = this

private fun unsupported(): Nothing = throw UnsupportedOperationException("Files are not available on this device yet")
