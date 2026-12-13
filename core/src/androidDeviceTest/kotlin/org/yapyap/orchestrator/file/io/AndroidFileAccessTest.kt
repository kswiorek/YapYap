package org.yapyap.orchestrator.file.io

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** The file access on Android's own file system and content resolver. */
class AndroidFileAccessTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "file-access-test-${Uuid.random()}").apply { mkdirs() }
    private val access = AndroidFileAccess(context.contentResolver)

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun appendWriter_syncMoveAndSyncDirectory_readsBackAtOffset() = runBlocking {
        val part = Path(directory.path, "part.tmp")
        val final = Path(directory.path, "store", "final.bin")
        val bytes = ByteArray(1000) { it.toByte() }

        access.openAppendWriter(part, truncateToLength = null).use { writer ->
            writer.write(bytes)
            writer.flushAndSync()
        }
        access.move(part, final)
        access.syncDirectory(final)

        assertEquals(1000L, access.fileSize(final))
        val read = ByteArray(10)
        access.openPositionedReader(final).use { reader -> reader.readFully(500, read, 10) }
        assertContentEquals(bytes.copyOfRange(500, 510), read)
    }

    @Test
    fun contentUri_sizeAndPositionedRead_matchTheFile() = runBlocking {
        val file = File(directory, "shared.bin").apply { writeBytes(ByteArray(300) { (it * 3).toByte() }) }
        val source = FileSource.ContentUri(Uri.fromFile(file).toString())

        assertEquals(300L, access.size(source))
        val read = ByteArray(4)
        access.openReader(source).use { reader -> reader.readFully(100, read, 4) }
        assertContentEquals(file.readBytes().copyOfRange(100, 104), read)
    }

    @Test
    fun contentUri_missing_hasNoSizeAndDoesNotOpen() = runBlocking {
        val source = FileSource.ContentUri(Uri.fromFile(File(directory, "gone.bin")).toString())

        assertNull(access.size(source))
        assertFailsWith<IOException> { access.openReader(source) }
        Unit
    }
}
