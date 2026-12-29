package org.yapyap.orchestrator.file

import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.testfixtures.testFileAccess

/**
 * The platform's real [FileAccess] with a hook at each operation a test watches or disturbs: a hook that throws fails
 * the operation and one that suspends holds it there. Like Windows, it always refuses to move or delete a file whose
 * append handle is still open.
 */
internal class HookedFileAccess(private val real: FileAccess = testFileAccess()) : FileAccess by real {
    var sourceSize: suspend (FileSource) -> Long? = { real.size(it) }
    var onOpenReader: suspend (FileSource) -> Unit = {}

    /** Before each read of a source opened with [openReader]. */
    var onRead: suspend (source: FileSource, offset: Long) -> Unit = { _, _ -> }

    /** After such a read: may change the [count] bytes read into `buf` at `bufOffset`. */
    var afterRead: (offset: Long, buf: ByteArray, bufOffset: Int, count: Int) -> Unit = { _, _, _, _ -> }

    /** After an fsync through an append handle. */
    var afterSync: (Path) -> Unit = {}
    var onMove: suspend (source: Path, target: Path) -> Unit = { _, _ -> }
    var onDelete: suspend (Path) -> Unit = {}

    /** What [freeSpaceBytes] answers, or null for the real volume's. */
    var freeSpace: Long? = null

    /** The bytes appends may still write before failing with [writeError], or null for no limit. */
    var writeBudget: Long? = null
    var writeError = "No space left on device"

    /** The path of every [openAppendWriter]. */
    val writerOpens = mutableListOf<Path>()
    private val openWriters = mutableMapOf<AppendHandle, Path>()
    var syncs = 0
    var reads = 0
    var bytesRead = 0L
    var maxReadLength = 0
    var openReaders = 0
        private set
    var maxOpenReaders = 0
        private set

    fun resetCounts() {
        syncs = 0
        reads = 0
        bytesRead = 0
        maxReadLength = 0
    }

    override suspend fun size(source: FileSource): Long? = sourceSize(source)

    override suspend fun freeSpaceBytes(directory: Path): Long = freeSpace ?: real.freeSpaceBytes(directory)

    override suspend fun openReader(source: FileSource): PositionedHandle {
        onOpenReader(source)
        val inner = real.openReader(source)
        openReaders++
        maxOpenReaders = maxOf(maxOpenReaders, openReaders)
        // readFully is left to the interface, so it goes through the hooked readAt.
        return object : PositionedHandle {
            private var closed = false

            override suspend fun size(): Long = inner.size()

            override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int {
                onRead(source, offset)
                reads++
                maxReadLength = maxOf(maxReadLength, length)
                val count = inner.readAt(offset, buf, bufOffset, length)
                if (count > 0) {
                    bytesRead += count
                    afterRead(offset, buf, bufOffset, count)
                }
                return count
            }

            override fun close() {
                if (!closed) {
                    closed = true
                    openReaders--
                }
                inner.close()
            }
        }
    }

    override suspend fun openAppendWriter(path: Path, truncateToLength: Long?): AppendHandle {
        writerOpens += path
        val inner = real.openAppendWriter(path, truncateToLength)
        openWriters[inner] = path
        return object : AppendHandle by inner {
            override suspend fun write(bytes: ByteArray, offset: Int, length: Int) {
                val budget = writeBudget ?: return inner.write(bytes, offset, length)
                val allowed = minOf(length.toLong(), budget).toInt()
                if (allowed > 0) inner.write(bytes, offset, allowed)
                writeBudget = budget - allowed
                if (allowed < length) throw IOException(writeError)
            }

            override suspend fun flushAndSync() {
                inner.flushAndSync()
                syncs++
                afterSync(path)
            }

            override fun close() {
                openWriters.remove(inner)
                inner.close()
            }
        }
    }

    /** Closes the append handles left open, as the process's end would: Windows keeps their files until then. */
    fun closeWriters() {
        openWriters.keys.forEach { it.close() }
        openWriters.clear()
    }

    override suspend fun move(source: Path, target: Path) {
        check(source !in openWriters.values) { "move of $source while its append handle is open" }
        onMove(source, target)
        real.move(source, target)
    }

    override suspend fun delete(path: Path, mustExist: Boolean) {
        check(path !in openWriters.values) { "delete of $path while its append handle is open" }
        onDelete(path)
        real.delete(path, mustExist)
    }
}
