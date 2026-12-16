package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.yapyap.orchestrator.file.FileSource

// Mobile file actions are not built yet (the core has no mobile FileAccess either).

actual suspend fun openFile(source: FileSource): Unit = unsupported()

actual suspend fun saveFileCopy(source: FileSource, suggestedName: String): Boolean = unsupported()

actual suspend fun pickFiles(): List<LocalFile> = unsupported()

actual suspend fun pickImage(): LocalFile? = unsupported()

@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier = this

private fun unsupported(): Nothing = throw UnsupportedOperationException("Files are not available on this device yet")
