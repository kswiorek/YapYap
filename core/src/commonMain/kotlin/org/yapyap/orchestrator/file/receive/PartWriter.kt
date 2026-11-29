package org.yapyap.orchestrator.file.receive

import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.file.FileIds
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
 */
internal class PartWriter(
    private val files: FileAccess,
    private val crypto: CryptoProvider,
) {
    /**
     * Append [bytes] at [at], fsyncing when [sync]. A longer `.part` is truncated to [at] first.
     * Without [sync] (fetch frames between checkpoints) P is the durable truth, and recovery
     * truncates whatever the unsynced write left past it.
     */
    suspend fun appendAt(path: Path, at: Long, bytes: ByteArray, sync: Boolean = true) {
        files.openAppendWriter(path, null).use { writer ->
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
        files.openAppendWriter(path, null).use { it.flushAndSync() }
    }

    /** Truncate [path] to [length] and fsync. */
    suspend fun truncateTo(path: Path, length: Long) {
        files.openAppendWriter(path, null).use { writer ->
            writer.truncate(length)
            writer.flushAndSync()
        }
    }

    /** Read and hash the block at [blockIndex], comparing it to [expected]. */
    suspend fun verifyBlock(
        path: Path,
        blockIndex: Int,
        blockSize: Int,
        totalBytes: Long,
        expected: ByteArray,
    ): BlockCheck {
        val blockStart = blockIndex.toLong() * blockSize
        val blockEnd = minOf(blockStart + blockSize, totalBytes)
        val hasher = crypto.sha256Hasher()
        val complete = files.openPositionedReader(path).use { reader ->
            FileIds.hashRange(reader, blockStart, blockEnd, hasher)
        }
        if (!complete) return BlockCheck.Mismatch(blockIndex)
        return if (hasher.digest().contentEquals(expected)) BlockCheck.Verified
        else BlockCheck.Mismatch(blockIndex)
    }
}
