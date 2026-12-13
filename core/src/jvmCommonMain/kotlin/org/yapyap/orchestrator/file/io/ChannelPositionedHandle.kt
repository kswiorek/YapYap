package org.yapyap.orchestrator.file.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A [PositionedHandle] on [channel], read from [startOffset] on; closing it closes the channel. */
internal class ChannelPositionedHandle(
    private val channel: FileChannel,
    private val startOffset: Long = 0,
) : PositionedHandle {
    override suspend fun size(): Long = withContext(Dispatchers.IO) { channel.size() }

    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int =
        withContext(Dispatchers.IO) {
            require(offset >= 0) { "offset must be >= 0 but was $offset" }
            require(bufOffset >= 0 && length >= 0 && bufOffset + length <= buf.size) {
                "bufOffset ($bufOffset) + length ($length) exceeds size ${buf.size}"
            }
            if (length == 0) return@withContext 0
            val byteBuf = ByteBuffer.wrap(buf, bufOffset, length)
            channel.read(byteBuf, startOffset + offset)
        }

    override suspend fun readFully(offset: Long, buf: ByteArray, length: Int): Int {
        require(offset >= 0) { "offset must be >= 0 but was $offset" }
        require(length >= 0 && length <= buf.size) {
            "length ($length) exceeds buffer size ${buf.size}"
        }
        var got = 0
        while (got < length) {
            val n = readAt(offset + got, buf, got, length - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    override fun close() {
        runCatching { channel.close() }
    }
}
