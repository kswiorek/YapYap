package org.yapyap.orchestrator.boot

import kotlinx.io.files.Path
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

/**
 * The one byte that is locked, far past the PID: Windows lets nobody else read a locked part of a file. Older versions
 * lock the whole file, which this byte is part of, so an old and a new version still keep each other out.
 */
private const val LOCKED_BYTE = 1L shl 40

internal actual fun acquireDataDirLock(directory: Path): DataDirLock? {
    val raf = RandomAccessFile(directory.toString() + "/" + DATA_DIR_LOCK_FILE, "rw")
    val channel = raf.channel
    fun release() {
        runCatching { channel.close() }
        runCatching { raf.close() }
    }
    return try {
        val lock = channel.tryLock(LOCKED_BYTE, 1, false) ?: run {
            release()
            return null
        }
        runCatching {
            raf.setLength(0)
            raf.writeBytes("${ProcessHandle.current().pid()}\n")
        }
        object : DataDirLock {
            override fun close() {
                runCatching { lock.release() }
                release()
            }
        }
    } catch (e: OverlappingFileLockException) {
        // Same-process overlap: our own orchestrator already holds it.
        release()
        null
    }
}

internal actual fun readDataDirLockHolder(directory: Path): Long? = runCatching {
    RandomAccessFile(directory.toString() + "/" + DATA_DIR_LOCK_FILE, "r").use { raf ->
        raf.readLine()?.trim()?.toLongOrNull()
    }
}.getOrNull()

internal actual fun currentProcessPid(): Long = ProcessHandle.current().pid()
