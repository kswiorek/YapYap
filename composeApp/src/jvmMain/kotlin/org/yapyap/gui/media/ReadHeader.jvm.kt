package org.yapyap.gui.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import java.io.RandomAccessFile

/**
 * Runs [read] over [source]'s bytes for a desktop file; null when it cannot be opened or [read] fails. A content URI
 * is an Android source; the desktop never stores one.
 */
internal suspend fun <T> readHeader(source: FileSource, read: (ByteSource) -> T?): T? = when (source) {
    is FileSource.LocalPath -> runGuarded {
        withContext(Dispatchers.IO) {
            RandomAccessFile(source.path.toString(), "r").use { file -> read(FileBytes(file)) }
        }
    }.getOrNull()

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
