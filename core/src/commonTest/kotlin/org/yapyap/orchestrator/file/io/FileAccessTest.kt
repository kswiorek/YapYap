package org.yapyap.orchestrator.file.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.testFileAccess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What every platform's [FileAccess] keeps to. */
class FileAccessTest {
    private val tempDirs = TempDirs()
    private val access = testFileAccess()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    private fun tempPath(vararg parts: String): Path =
        Path(tempDirs.create("yapyap-file-io").toString(), *parts)

    private suspend fun write(path: Path, bytes: ByteArray) = access.openAppendWriter(path, null).use {
        it.write(bytes)
        it.flushAndSync()
    }

    private suspend fun read(path: Path): ByteArray = access.openPositionedReader(path).use { reader ->
        ByteArray(reader.size().toInt()).also { assertEquals(it.size, reader.readFully(0, it, it.size)) }
    }

    @Test
    fun appendWriter_existingFile_appendsAfterTruncatingToLength() = runTest {
        val path = tempPath("new", "directory", "torn.bin")
        write(path, ByteArray(100) { it.toByte() })

        access.openAppendWriter(path, truncateToLength = 40L).use {
            assertEquals(40L, it.size())
            it.write(byteArrayOf(9, 8, 7, 6), offset = 1, length = 2)
        }

        assertContentEquals(ByteArray(40) { it.toByte() } + byteArrayOf(8, 7), read(path))
    }

    @Test
    fun createDirectories_sameOnesFromSeveralThreads_allSucceed() = runTest {
        // Many rounds, since the callers meet inside the check and the creation only now and then.
        repeat(200) { round ->
            val directory = tempPath("a$round", "b", "c")
            List(4) { async(Dispatchers.Default) { access.createDirectories(directory) } }.awaitAll()
            assertTrue(access.exists(directory))
        }
    }

    @Test
    fun createDirectories_whereAFileIs_isRefused() = runTest {
        val path = tempPath("file")
        write(path, byteArrayOf(1))

        assertFailsWith<IOException> { access.createDirectories(path) }
    }

    @Test
    fun truncate_openWriter_cutsTheEndAndAppendsThere() = runTest {
        val path = tempPath("cut.bin")
        access.openAppendWriter(path, null).use {
            it.write(ByteArray(100) { byte -> byte.toByte() })
            it.truncate(40L)
            assertEquals(40L, it.size())
            it.write(byteArrayOf(9))
            it.flushAndSync()
        }

        assertContentEquals(ByteArray(40) { it.toByte() } + byteArrayOf(9), read(path))
    }

    @Test
    fun readAt_farIntoASparseFile_readsThereAndZerosInTheHole() = runTest {
        val path = tempPath("sparse.bin")
        val markerOffset = 9L * 1024L * 1024L + 123L
        val marker = ByteArray(4096) { (it * 7).toByte() }
        access.openAppendWriter(path, null).use {
            it.truncate(markerOffset)
            it.write(marker)
            it.flushAndSync()
        }

        access.openPositionedReader(path).use { reader ->
            assertEquals(markerOffset + marker.size, reader.size())
            val read = ByteArray(marker.size)
            assertEquals(marker.size, reader.readFully(markerOffset, read, read.size))
            assertContentEquals(marker, read)
            val hole = ByteArray(16) { 1 }
            assertEquals(hole.size, reader.readFully(1024L, hole, hole.size))
            assertContentEquals(ByteArray(16), hole)
        }
    }

    @Test
    fun readAt_startOffsetAndEnd_readsFromOffsetAndEndsWithMinusOne() = runTest {
        val path = tempPath("data.bin")
        write(path, ByteArray(10) { it.toByte() })

        access.openPositionedReader(path, startOffset = 4).use { reader ->
            val buffer = ByteArray(8)
            assertEquals(6, reader.readFully(0, buffer, buffer.size))
            assertContentEquals(byteArrayOf(4, 5, 6, 7, 8, 9, 0, 0), buffer)
            assertEquals(-1, reader.readAt(6, buffer, 0, 1))
        }
    }

    @Test
    fun move_existingTarget_replacesItAndCreatesDirectories() = runTest {
        val source = tempPath("source.bin")
        val target = Path(source.parent!!, "store", "target.bin")
        write(source, byteArrayOf(1, 2))
        write(target, byteArrayOf(3))

        access.move(source, target)
        access.syncDirectory(target)

        assertFalse(access.exists(source))
        assertContentEquals(byteArrayOf(1, 2), read(target))
    }

    @Test
    fun listFileNames_listsFilesOnly_andMissingDirectoryIsEmpty() = runTest {
        val file = tempPath("a.bin")
        val directory = file.parent!!
        write(file, byteArrayOf(1))
        write(Path(directory, "tmp-b"), byteArrayOf(1))
        access.createDirectories(Path(directory, "sub"))

        assertEquals(setOf("a.bin", "tmp-b"), access.listFileNames(directory).toSet())
        access.cleanTmpFiles(directory, "tmp-")
        assertEquals(listOf("a.bin"), access.listFileNames(directory))
        assertEquals(emptyList(), access.listFileNames(Path(directory, "missing")))
    }

    @Test
    fun missingFile_hasNoSize_andDoesNotOpenOrDelete() = runTest {
        val missing = tempPath("missing.bin")

        assertNull(access.fileSize(missing))
        assertFailsWith<IOException> { access.openPositionedReader(missing) }
        assertFailsWith<IOException> { access.delete(missing, mustExist = true) }
        access.delete(missing, mustExist = false)
    }

    @Test
    fun contentUri_sizeIsNull_andOpenReaderThrows() = runTest {
        val source = FileSource.ContentUri("content://media/1")

        assertNull(access.size(source))
        assertFailsWith<IOException> { access.openReader(source) }
    }

    @Test
    fun freeSpaceBytes_existingDirectory_isPositive() = runTest {
        assertTrue(access.freeSpaceBytes(tempPath("x").parent!!) > 0)
    }
}
