@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.orchestrator.file.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.orchestrator.file.FileSource
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.F_FULLFSYNC
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.SEEK_END
import platform.posix.S_IRUSR
import platform.posix.S_IRWXU
import platform.posix.S_IWUSR
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fsync
import platform.posix.ftruncate
import platform.posix.lseek
import platform.posix.mkdir
import platform.posix.open
import platform.posix.pread
import platform.posix.strerror
import platform.posix.write

/**
 * iOS's [FileAccess] on file descriptors, with the semantics of the other platforms' `NioFileAccess`: positioned
 * reads, append-only writes with an explicit fsync, atomic moves. Every function switches to the IO dispatcher
 * itself. Content URIs do not occur here: one has no size and does not open.
 */
internal class IosFileAccess : FileAccess {
    override suspend fun exists(path: Path): Boolean = io { SystemFileSystem.exists(path) }

    override suspend fun listFileNames(dir: Path): List<String> = io {
        if (!isDirectory(dir)) return@io emptyList()
        SystemFileSystem.list(dir).filter { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }.map { it.name }
    }

    override suspend fun createDirectories(path: Path): Unit = io { makeDirectories(path) }

    override suspend fun fileSize(path: Path): Long? = io { SystemFileSystem.metadataOrNull(path)?.size }

    override suspend fun freeSpaceBytes(directory: Path): Long = io {
        val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(directory.toString(), error = null)
        (attributes?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue ?: 0
    }

    override suspend fun openAppendWriter(path: Path, truncateToLength: Long?): AppendHandle = io {
        path.parent?.let { makeDirectories(it) }
        val handle = DescriptorAppendHandle(openDescriptor(path, O_RDWR or O_CREAT))
        try {
            if (truncateToLength != null && handle.sizeNow() != truncateToLength) handle.truncateNow(truncateToLength)
        } catch (e: IOException) {
            handle.close()
            throw e
        }
        handle
    }

    override suspend fun openPositionedReader(path: Path, startOffset: Long): PositionedHandle = io {
        require(startOffset >= 0) { "startOffset must be >= 0 but was $startOffset" }
        DescriptorPositionedHandle(openDescriptor(path, O_RDONLY), startOffset)
    }

    override suspend fun delete(path: Path, mustExist: Boolean): Unit = io { SystemFileSystem.delete(path, mustExist) }

    override suspend fun size(source: FileSource): Long? = when (source) {
        is FileSource.LocalPath -> fileSize(source.path)
        is FileSource.ContentUri -> null
    }

    override suspend fun openReader(source: FileSource): PositionedHandle = when (source) {
        is FileSource.LocalPath -> openPositionedReader(source.path)
        is FileSource.ContentUri -> throw IOException("Content URIs are not supported on this platform")
    }

    override suspend fun move(source: Path, target: Path): Unit = io {
        target.parent?.let { makeDirectories(it) }
        SystemFileSystem.atomicMove(source, target)
    }

    override suspend fun syncDirectory(path: Path): Unit = io {
        val directory = path.parent ?: return@io
        val descriptor = openDescriptor(directory, O_RDONLY)
        try {
            sync(descriptor)
        } finally {
            close(descriptor)
        }
    }

    override suspend fun cleanTmpFiles(storeDir: Path, prefix: String): Unit = io {
        if (!isDirectory(storeDir)) return@io
        SystemFileSystem.list(storeDir).filter { it.name.startsWith(prefix) }
            .forEach { SystemFileSystem.delete(it, mustExist = false) }
    }
}

private fun isDirectory(path: Path): Boolean = SystemFileSystem.metadataOrNull(path)?.isDirectory == true

/**
 * Creates [path] and its missing parents, for the app only. One that another caller makes meanwhile is fine, which
 * [SystemFileSystem]'s own function refuses: two files imported at once both make the store's directory.
 */
private fun makeDirectories(path: Path) {
    if (isDirectory(path)) return
    path.parent?.let { makeDirectories(it) }
    if (mkdir(path.toString(), S_IRWXU.convert()) == 0) return
    val error = errno
    // While another thread is making the directory, the system can say that it exists and yet find no metadata of it.
    val isThere = SystemFileSystem.metadataOrNull(path)?.isDirectory ?: (error == EEXIST)
    if (!isThere) fail("create directory", error)
}

private class DescriptorAppendHandle(private val descriptor: Int) : AppendHandle {
    private var closed = false

    override suspend fun write(bytes: ByteArray, offset: Int, length: Int): Unit = io {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "offset ($offset) + length ($length) exceeds size ${bytes.size}"
        }
        if (length == 0) return@io
        if (lseek(descriptor, 0, SEEK_END) < 0) fail("seek")
        bytes.usePinned { pinned ->
            var done = 0
            while (done < length) {
                val written = write(descriptor, pinned.addressOf(offset + done), (length - done).convert())
                if (written >= 0) done += written.toInt() else if (errno != EINTR) fail("write")
            }
        }
    }

    override suspend fun flushAndSync(): Unit = io { sync(descriptor) }

    override suspend fun truncate(length: Long): Unit = io {
        require(length >= 0) { "length must be >= 0 but was $length" }
        truncateNow(length)
    }

    override suspend fun size(): Long = io { sizeNow() }

    fun truncateNow(length: Long) {
        if (ftruncate(descriptor, length) != 0) fail("truncate")
    }

    fun sizeNow(): Long = descriptorSize(descriptor)

    override fun close() {
        // Once only: the system may have given the number to another file by a second call.
        if (closed) return
        closed = true
        close(descriptor)
    }
}

private class DescriptorPositionedHandle(
    private val descriptor: Int,
    private val startOffset: Long,
) : PositionedHandle {
    private var closed = false

    override suspend fun size(): Long = io { descriptorSize(descriptor) }

    /** Like a `FileChannel`'s read: the bytes read, -1 at the end of the file. */
    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int = io {
        require(offset >= 0) { "offset must be >= 0 but was $offset" }
        require(bufOffset >= 0 && length >= 0 && bufOffset + length <= buf.size) {
            "bufOffset ($bufOffset) + length ($length) exceeds size ${buf.size}"
        }
        if (length == 0) return@io 0
        val read = buf.usePinned { pinned ->
            var result: Long
            do {
                result = pread(descriptor, pinned.addressOf(bufOffset), length.convert(), startOffset + offset)
            } while (result < 0 && errno == EINTR)
            result
        }
        when {
            read < 0 -> fail("read")
            read == 0L -> -1
            else -> read.toInt()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        close(descriptor)
    }
}

private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/** A file made here is readable and writable by the app only. */
private fun openDescriptor(path: Path, flags: Int): Int {
    val descriptor = open(path.toString(), flags, S_IRUSR or S_IWUSR)
    if (descriptor >= 0) return descriptor
    if (!SystemFileSystem.exists(path)) throw FileNotFoundException("No such file: $path")
    fail("open")
}

private fun descriptorSize(descriptor: Int): Long {
    val size = lseek(descriptor, 0, SEEK_END)
    if (size < 0) fail("size")
    return size
}

/** To the storage itself where the file system can (a plain fsync stops at the drive's cache). */
private fun sync(descriptor: Int) {
    if (fcntl(descriptor, F_FULLFSYNC) != 0 && fsync(descriptor) != 0) fail("fsync")
}

private fun fail(action: String, error: Int = errno): Nothing =
    throw IOException("File $action failed: ${strerror(error)?.toKString()}")
