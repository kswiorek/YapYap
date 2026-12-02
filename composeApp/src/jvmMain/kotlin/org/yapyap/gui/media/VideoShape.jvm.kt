package org.yapyap.gui.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import java.io.RandomAccessFile

actual suspend fun readVideoShape(source: FileSource): VideoShape? = when (source) {
    is FileSource.LocalPath -> runGuarded {
        withContext(Dispatchers.IO) {
            RandomAccessFile(source.path.toString(), "r").use { file -> containerShape(FileBytes(file)) }
        }
    }.getOrNull()

    // Content URIs are an Android source; the desktop never stores one.
    is FileSource.ContentUri -> null
}

internal class FileBytes(private val file: RandomAccessFile) : ByteSource {
    override val size: Long = file.length()

    override fun read(offset: Long, length: Int): ByteArray {
        if (offset >= size || offset < 0) return ByteArray(0)
        val buffer = ByteArray(minOf(length.toLong(), size - offset).toInt())
        file.seek(offset)
        file.readFully(buffer)
        return buffer
    }
}
