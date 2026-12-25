package org.yapyap.orchestrator.file.io

import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** iOS's file boundary keeps the semantics of the other platforms' `NioFileAccess`. */
class IosFileAccessTest {
    private val tempDirs = TempDirs()
    private val access = IosFileAccess()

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
        assertFailsWith<FileNotFoundException> { access.openPositionedReader(missing) }
        assertFailsWith<FileNotFoundException> { access.delete(missing, mustExist = true) }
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
