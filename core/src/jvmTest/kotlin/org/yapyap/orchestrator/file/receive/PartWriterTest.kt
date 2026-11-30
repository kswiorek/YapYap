package org.yapyap.orchestrator.file.receive

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

/** Counts append-handle opens, so handle reuse is observable. */
private class CountingOpens(private val delegate: FileAccess = JvmFileAccess()) : FileAccess by delegate {
    val opens = mutableListOf<Path>()

    override suspend fun openAppendWriter(path: Path, truncateToLength: Long?): AppendHandle {
        opens += path
        return delegate.openAppendWriter(path, truncateToLength)
    }
}

class PartWriterTest {
    private val crypto = DefaultCryptoProvider()
    private val files = JvmFileAccess()
    private val writer = PartWriter(files, crypto)

    private fun tempDir(prefix: String): Path =
        Path(SystemTemporaryDirectory.toString(), "$prefix-${Uuid.random()}")

    private fun sha256(bytes: ByteArray): ByteArray =
        crypto.sha256Hasher().apply { update(bytes, 0, bytes.size) }.digest()

    @Test
    fun appendAndVerify_roundTrip() = runTest {
        val dir = tempDir("yapyap-part")
        files.createDirectories(dir)
        val part = Path(dir.toString(), "f.part")
        val bytes = ByteArray(3000) { (it * 3).toByte() }
        writer.appendAt(part, 0, bytes.copyOfRange(0, 1000))
        writer.appendAt(part, 1000, bytes.copyOfRange(1000, 3000))
        // One block of 1 MiB covering all bytes: hash must verify.
        val blockSize = 1024 * 1024
        val expected = sha256(bytes)
        assertIs<BlockCheck.Verified>(
            writer.verifyBlocks(part, 0, 0, blockSize, bytes.size.toLong(), listOf(expected)),
        )
        val bad = expected.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() }
        assertIs<BlockCheck.Mismatch>(
            writer.verifyBlocks(part, 0, 0, blockSize, bytes.size.toLong(), listOf(bad)),
        )
    }

    @Test
    fun verifyBlocks_reportsTheFirstBadBlock() = runTest {
        val dir = tempDir("yapyap-part-blocks")
        files.createDirectories(dir)
        val part = Path(dir.toString(), "h.part")
        val blockSize = 1000
        val first = ByteArray(blockSize) { 1 }
        val second = ByteArray(blockSize) { 2 }
        writer.appendAt(part, 0, first)
        writer.appendAt(part, blockSize.toLong(), second)
        val total = (blockSize * 2).toLong()
        val hashes = listOf(sha256(first), sha256(second))
        assertIs<BlockCheck.Verified>(writer.verifyBlocks(part, 0, 1, blockSize, total, hashes))
        val badSecond = listOf(hashes[0], sha256(ByteArray(blockSize) { 3 }))
        val mismatch = assertIs<BlockCheck.Mismatch>(
            writer.verifyBlocks(part, 0, 1, blockSize, total, badSecond),
        )
        assertEquals(1, mismatch.blockIndex)
        // Nothing completes at a checkpoint whose range is empty.
        assertIs<BlockCheck.Verified>(writer.verifyBlocks(part, 1, 0, blockSize, total, hashes))
    }

    @Test
    fun truncateTo_dropsTail() = runTest {
        val dir = tempDir("yapyap-part")
        files.createDirectories(dir)
        val part = Path(dir.toString(), "g.part")
        writer.appendAt(part, 0, ByteArray(1000) { 7 })
        writer.truncateTo(part, 400)
        assertEquals(400L, files.fileSize(part))
    }

    @Test
    fun appendAt_reusesOneHandleUntilClosed() = runTest {
        val access = CountingOpens()
        val caching = PartWriter(access, crypto)
        val dir = tempDir("yapyap-part-handles")
        files.createDirectories(dir)
        val part = Path(dir.toString(), "i.part")
        caching.appendAt(part, 0, ByteArray(1000))
        caching.appendAt(part, 1000, ByteArray(1000))
        caching.sync(part)
        assertEquals(1, access.opens.size, "one handle serves every append and the checkpoint fsync")
        caching.close(part)
        caching.appendAt(part, 2000, ByteArray(1000))
        assertEquals(2, access.opens.size, "a close drops the handle, so the next append reopens")
    }
}
