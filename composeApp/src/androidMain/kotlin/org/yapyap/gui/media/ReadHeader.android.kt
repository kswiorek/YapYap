package org.yapyap.gui.media

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.platform.appContext
import org.yapyap.gui.platform.openDescriptor
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Runs [read] over [source]'s bytes, a stored file or a picked document alike; null when it cannot be opened (gone,
 * no permission, a provider that streams through a pipe) or [read] fails.
 */
internal suspend fun <T> readHeader(source: FileSource, read: (ByteSource) -> T?): T? = runGuarded {
    withContext(Dispatchers.IO) {
        // Closing the channel closes the stream, and the stream its descriptor.
        ParcelFileDescriptor.AutoCloseInputStream(appContext().contentResolver.openDescriptor(source)).channel.use {
            read(ChannelBytes(it))
        }
    }
}.getOrNull()

/** Positioned reads, so the header parsers can jump around the file. */
private class ChannelBytes(private val channel: FileChannel) : ByteSource {
    override val size: Long = channel.size()

    override fun read(offset: Long, length: Int): ByteArray {
        if (offset >= size || offset < 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(minOf(length.toLong(), size - offset).toInt())
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) break
        }
        return buffer.array().copyOf(buffer.position())
    }
}
