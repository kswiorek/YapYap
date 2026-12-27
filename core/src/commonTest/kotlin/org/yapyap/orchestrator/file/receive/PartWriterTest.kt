package org.yapyap.orchestrator.file.receive

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.file.HookedFileAccess
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import org.yapyap.testfixtures.testFileAccess

class PartWriterTest {
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    private val crypto = DefaultCryptoProvider()
    private val files = testFileAccess()
    private val writer = PartWriter(files, crypto)

    private fun sha256(bytes: ByteArray): ByteArray =
        crypto.sha256Hasher().apply { update(bytes, 0, bytes.size) }.digest()

    @Test
    fun appendAndVerify_roundTrip() = runTest {
        val dir = tempDirs.create("yapyap-part")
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
        val dir = tempDirs.create("yapyap-part-blocks")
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
        val dir = tempDirs.create("yapyap-part")
        val part = Path(dir.toString(), "g.part")
        writer.appendAt(part, 0, ByteArray(1000) { 7 })
        writer.truncateTo(part, 400)
        assertEquals(400L, files.fileSize(part))
    }

    @Test
    fun appendAt_reusesOneHandleUntilClosed() = runTest {
        val access = HookedFileAccess()
        val caching = PartWriter(access, crypto)
        val dir = tempDirs.create("yapyap-part-handles")
        val part = Path(dir.toString(), "i.part")
        caching.appendAt(part, 0, ByteArray(1000))
        caching.appendAt(part, 1000, ByteArray(1000))
        caching.sync(part)
        assertEquals(1, access.writerOpens.size, "one handle serves every append and the checkpoint fsync")
        caching.close(part)
        caching.appendAt(part, 2000, ByteArray(1000))
        assertEquals(2, access.writerOpens.size, "a close drops the handle, so the next append reopens")
    }
}
