package org.yapyap.gui.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize
import java.io.RandomAccessFile

actual suspend fun readImageSize(source: FileSource): MediaSize? = when (source) {
    is FileSource.LocalPath -> runGuarded {
        withContext(Dispatchers.IO) {
            RandomAccessFile(source.path.toString(), "r").use { file -> containerImageSize(FileBytes(file)) }
        }
    }.getOrNull()

    is FileSource.ContentUri -> null
}
