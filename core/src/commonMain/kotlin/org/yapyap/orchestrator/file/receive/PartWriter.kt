package org.yapyap.orchestrator.file.receive

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.file.FileIds
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess

/** Result of checking one block against its expected hash. */
internal sealed interface BlockCheck {
    data object Verified : BlockCheck
    data class Mismatch(val blockIndex: Int) : BlockCheck
}

/**
 * The `.part` file (design §8): append at P with one fsync, truncate, and verify a block by
 * re-reading it from disk. No hash state is kept between drains, so a crash between the
 * append and the DB commit leaves nothing to rebuild: the next drain re-appends at P.
 *
 * Append handles are cached per path for the life of a receive: one open per receive instead
 * of one per chunk. The cache is a performance detail, not a durability boundary — P is the
 * durable truth and recovery truncates whatever the unsynced write left past it. The caller
 * must [close] a path before it moves or deletes the file.
 */
internal class PartWriter(
    private val files: FileAccess,
    private val crypto: CryptoProvider,
) {
    private val handlesGuard = Mutex()
    private val handles = mutableMapOf<Path, AppendHandle>()

    /**
     * Append [bytes] at [at], fsyncing when [sync]. A longer `.part` is truncated to [at] first.
     * Without [sync] (fetch frames between checkpoints) P is the durable truth, and recovery
     * truncates whatever the unsynced write left past it.
     */
    suspend fun appendAt(path: Path, at: Long, bytes: ByteArray, sync: Boolean = true) {
        withHandle(path) { writer ->
            val size = writer.size()
            if (size != at) {
                if (size > at) writer.truncate(at)
                else throw IllegalStateException("torn .part shorter than P: size=$size at=$at")
            }
            writer.write(bytes)
            if (sync) writer.flushAndSync()
        }
    }

    /** Fsync [path]: the bytes a checkpoint is about to commit are on disk. */
    suspend fun sync(path: Path) {
        withHandle(path) { it.flushAndSync() }
    }

    /** Truncate [path] to [length] and fsync. */
    suspend fun truncateTo(path: Path, length: Long) {
        withHandle(path) { writer ->
            writer.truncate(length)
            writer.flushAndSync()
        }
    }

    /** Close [path]'s cached handle before the caller moves or deletes the file. Idempotent. */
    suspend fun close(path: Path) {
        handlesGuard.withLock { handles.remove(path) }?.close()
    }

    /** Close every cached handle, as process death would; tests that simulate a crash call this. */
    suspend fun closeAll() {
        val all = handlesGuard.withLock {
            val copy = handles.values.toList()
            handles.clear()
            copy
        }
        all.forEach { it.close() }
    }

    /**
     * Verifies blocks [first]..[last] in order with one open reader. The first block whose read
     * is short or whose hash misses is reported and the rest are skipped: the caller truncates
     * at it, so verifying further would be wasted. Verified also when [first] > [last].
     */
    suspend fun verifyBlocks(
        path: Path,
        first: Int,
        last: Int,
        blockSize: Int,
        totalBytes: Long,
        expected: List<ByteArray>,
    ): BlockCheck {
        if (first > last) return BlockCheck.Verified
        files.openPositionedReader(path).use { reader ->
            for (blockIndex in first..last) {
                val hash = expected.getOrNull(blockIndex) ?: return BlockCheck.Mismatch(blockIndex)
                val blockStart = blockIndex.toLong() * blockSize
                val blockEnd = minOf(blockStart + blockSize, totalBytes)
                val hasher = crypto.sha256Hasher()
                val complete = FileIds.hashRange(reader, blockStart, blockEnd, hasher)
                if (!complete || !hasher.digest().contentEquals(hash)) {
                    return BlockCheck.Mismatch(blockIndex)
                }
            }
        }
        return BlockCheck.Verified
    }

    private suspend fun <T> withHandle(path: Path, block: suspend (AppendHandle) -> T): T {
        val handle = handlesGuard.withLock {
            handles.getOrPut(path) { files.openAppendWriter(path, null) }
        }
        return block(handle)
    }
}
