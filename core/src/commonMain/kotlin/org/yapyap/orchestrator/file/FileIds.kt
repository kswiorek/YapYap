package org.yapyap.orchestrator.file

import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.Sha256Hasher
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.protocol.FileId
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.buildFileIdPreimage

/**
 * Block-hashed `fileId` construction (design §2).
 * Hashing lives here, outside `protocol` (the `RoomIds` pattern).
 */
internal object FileIds {
    suspend fun fileIdForBlocks(
        crypto: CryptoProvider,
        totalBytes: Long,
        blockSize: Int,
        blockHashes: List<ByteArray>,
    ): FileId {
        val preimage = buildFileIdPreimage(totalBytes, blockSize, blockHashes)
        return FileId(crypto.toHex(crypto.sha256(preimage)))
    }

    /**
     * Checks a block list against a `fileId`: size/count must match the
     * `blockSizeFor` rule and the recomputed hash must equal [fileId].
     */
    suspend fun checkBlockList(
        crypto: CryptoProvider,
        fileId: FileId,
        totalBytes: Long,
        blockSize: Int,
        blockHashes: List<ByteArray>,
    ): Boolean {
        if (blockSize != blockSizeFor(totalBytes)) return false
        val expectedBlocks = if (totalBytes == 0L) 0 else ((totalBytes + blockSize - 1) / blockSize).toInt()
        if (blockHashes.size != expectedBlocks) return false
        if (blockHashes.any { it.size != 32 }) return false
        return fileIdForBlocks(crypto, totalBytes, blockSize, blockHashes) == fileId
    }

    /**
     * Feeds `[from, until)` from [reader] into [hasher] in bounded chunks, handing each chunk to
     * [onChunk] (the store's copy, progress accounting). The buffer is reused, so a chunk must be
     * consumed before the callback returns. False when the source ended before [until].
     */
    suspend fun hashRange(
        reader: PositionedHandle,
        from: Long,
        until: Long,
        hasher: Sha256Hasher,
        buffer: ByteArray = ByteArray(HASH_BUFFER_BYTES),
        onChunk: suspend (ByteArray, Int) -> Unit = { _, _ -> },
    ): Boolean {
        var offset = from
        while (offset < until) {
            val want = minOf(buffer.size.toLong(), until - offset).toInt()
            val got = reader.readFully(offset, buffer, want)
            if (got <= 0) return false
            hasher.update(buffer, 0, got)
            onChunk(buffer, got)
            offset += got
        }
        return true
    }

    private const val HASH_BUFFER_BYTES = 128 * 1024
}
