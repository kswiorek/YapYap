package org.yapyap.orchestrator.file

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.protocol.blockSizeFor
import org.yapyap.routing.file.port.PlaintextRead
import org.yapyap.routing.file.port.PlaintextStream
import org.yapyap.testfixtures.TestFiles
import org.yapyap.testfixtures.importHeld
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class FilePlaintextSourceTest {
    private val world = FileWorld()
    private val files = world.files

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun hold(name: String, bytes: ByteArray, keepCopy: Boolean = true) =
        world.store.importHeld(FileSource.LocalPath(world.source(name, bytes)), name, null, keepCopy)

    private suspend fun open(descriptor: FileDescriptor, offset: Long = 0): PlaintextStream =
        assertNotNull(world.plaintext.open(descriptor.manifest.fileId, offset))

    private suspend fun status(descriptor: FileDescriptor) =
        world.stores.fileDescriptors.findById(descriptor.manifest.fileId)?.status

    /** Reads to EOF (or SourceLost), returning the collected bytes and the terminal read. */
    private suspend fun drain(stream: PlaintextStream, maxBytes: Int): Pair<ByteArray, PlaintextRead> {
        val parts = mutableListOf<ByteArray>()
        var total = 0
        while (true) {
            when (val r = stream.read(maxBytes)) {
                is PlaintextRead.Bytes -> {
                    parts += r.bytes
                    total += r.bytes.size
                }

                else -> {
                    val all = ByteArray(total)
                    var p = 0
                    for (part in parts) {
                        part.copyInto(all, p)
                        p += part.size
                    }
                    return all to r
                }
            }
        }
    }

    @Test
    fun sequentialServe_ofManyBlocks_readsEachByteAtMostTwice() = runTest {
        val total = 32L * 1024L * 1024L
        assertEquals(1024 * 1024, blockSizeFor(total))
        // Fully sparse: holes read back as zeros without writing them.
        val src = Path(world.work, "big.bin")
        files.openAppendWriter(src, null).use { w ->
            w.truncate(total)
            w.flushAndSync()
        }
        val descriptor = world.store.importHeld(
            FileSource.LocalPath(src), "big.bin", "application/octet-stream", keepCopy = false,
        )
        assertEquals(total, descriptor.manifest.totalBytes)
        files.resetCounts()
        val stream = open(descriptor)
        var served = 0L
        var maxChunk = 0
        try {
            while (true) {
                when (val r = stream.read(1024 * 1024)) {
                    is PlaintextRead.Bytes -> {
                        served += r.bytes.size
                        if (r.bytes.size > maxChunk) maxChunk = r.bytes.size
                        assertTrue(r.bytes.all { it == 0.toByte() }, "sparse holes must read as zeros")
                    }

                    is PlaintextRead.Eof -> break
                    is PlaintextRead.SourceLost -> fail("unexpected SourceLost at block ${r.blockIndex}")
                }
            }
        } finally {
            stream.close()
        }
        assertEquals(total, served)
        // Two passes per block (hash, then re-read and stream): at most twice the bytes...
        assertTrue(files.reads > 0)
        assertTrue(files.bytesRead <= 2 * total, "read ${files.bytesRead} bytes for $total")
        // ...in bounded internal reads no matter how large the caller's maxBytes is.
        assertTrue(
            files.maxReadLength <= DefaultFilePlaintextSource.BUFFER_BYTES,
            "internal read too large: ${files.maxReadLength}",
        )
        assertTrue(maxChunk <= 1024 * 1024)
    }

    @Test
    fun serve_startingMidBlock_returnsExactSlice() = runTest {
        val bytes = ByteArray(3_000_000) { (it % 251).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        assertEquals(1024 * 1024, blockSize)
        val descriptor = hold("mid.bin", bytes)
        // Start mid-block: the re-hash covers the whole block, the serve hands out the suffix.
        val offset = blockSize / 2L
        val stream = open(descriptor, offset)
        try {
            val (collected, terminal) = drain(stream, 128 * 1024)
            assertIs<PlaintextRead.Eof>(terminal)
            assertEquals(bytes.size - offset.toInt(), collected.size)
            assertContentEquals(bytes.copyOfRange(offset.toInt(), bytes.size), collected)
        } finally {
            stream.close()
        }
    }

    @Test
    fun rottenBlock_stopsAtBlock_andMarksDescriptor() = runTest {
        val bytes = ByteArray(3_000_000) { (it * 3).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        assertEquals(1024 * 1024, blockSize)
        val descriptor = hold("rot.bin", bytes)
        // Rot the stored copy inside block 1.
        TestFiles.overwrite((descriptor.source as FileSource.LocalPath).path, 1_200_000L, 0x00, 0x01)
        val stream = open(descriptor)
        try {
            val (collected, terminal) = drain(stream, 128 * 1024)
            assertEquals(1, assertIs<PlaintextRead.SourceLost>(terminal).blockIndex)
            // Only the verified block 0 was handed out; nothing past it.
            assertEquals(blockSize, collected.size)
            assertContentEquals(bytes.copyOfRange(0, blockSize), collected)
        } finally {
            stream.close()
        }
        assertEquals(FileDescriptorStatus.SOURCE_LOST, status(descriptor))
    }

    @Test
    fun blockChangedBetweenPasses_stopsAtBlock() = runTest {
        val bytes = ByteArray(3_000_000) { (it * 5 + 1).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        assertEquals(1024 * 1024, blockSize)
        val descriptor = hold("flip.bin", bytes)
        // Block 1 reads intact on the first (hashing) pass and changed on the re-read pass, as a referenced original
        // edited between the two would.
        var servedOfBlockOne = 0L
        files.afterRead = { offset, buf, bufOffset, count ->
            val start = maxOf(offset, blockSize.toLong())
            val end = minOf(offset + count, 2L * blockSize)
            if (end > start) {
                if (servedOfBlockOne >= blockSize) {
                    for (i in (start - offset).toInt() until (end - offset).toInt()) {
                        buf[bufOffset + i] = (buf[bufOffset + i].toInt() xor 0xFF).toByte()
                    }
                }
                servedOfBlockOne += end - start
            }
        }
        val stream = open(descriptor)
        try {
            val (collected, terminal) = drain(stream, 128 * 1024)
            assertEquals(1, assertIs<PlaintextRead.SourceLost>(terminal).blockIndex)
            // Block 0 was verified before the flip; its bytes match the original.
            assertTrue(collected.size >= blockSize)
            assertContentEquals(bytes.copyOfRange(0, blockSize), collected.copyOfRange(0, blockSize))
        } finally {
            stream.close()
        }
        assertEquals(FileDescriptorStatus.SOURCE_LOST, status(descriptor))
    }

    @Test
    fun serve_withLargeMaxBytes_staysBounded() = runTest {
        val bytes = ByteArray(1_200_000) { (it % 31).toByte() }
        val descriptor = hold("bounded.bin", bytes)
        files.resetCounts()
        // 1 MiB exceeds the 256 KiB internal buffer: reads still work, nothing unbounded happens.
        val stream = open(descriptor)
        val parts = mutableListOf<ByteArray>()
        var total = 0
        var maxChunk = 0
        try {
            while (true) {
                when (val r = stream.read(1024 * 1024)) {
                    is PlaintextRead.Bytes -> {
                        assertTrue(r.bytes.size <= 1024 * 1024, "read returned ${r.bytes.size}")
                        if (r.bytes.size > maxChunk) maxChunk = r.bytes.size
                        parts += r.bytes
                        total += r.bytes.size
                    }

                    is PlaintextRead.Eof -> break
                    is PlaintextRead.SourceLost -> fail("unexpected SourceLost at block ${r.blockIndex}")
                }
            }
        } finally {
            stream.close()
        }
        val collected = ByteArray(total)
        var p = 0
        for (part in parts) {
            part.copyInto(collected, p)
            p += part.size
        }
        assertContentEquals(bytes, collected)
        assertTrue(maxChunk <= 1024 * 1024)
        assertTrue(maxChunk > 0)
        assertTrue(files.reads > 0)
        assertTrue(
            files.maxReadLength <= DefaultFilePlaintextSource.BUFFER_BYTES,
            "internal read too large: ${files.maxReadLength}",
        )
    }
}
