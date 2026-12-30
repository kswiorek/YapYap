package org.yapyap.orchestrator.boot

import com.sun.nio.file.ExtendedOpenOption
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.config.DesktopOs
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFiles
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The wipe tries every entry even when one fails, and names what it could not delete. */
class LocalStoreResetJvmTest {

    private val dirs = TempDirs()

    @AfterTest
    fun cleanUp() = dirs.deleteAll()

    @Test
    fun undeletableEntry_isNamed_andTheOthersStillGo() = runTest {
        val dir = dirs.create("yapyap-reset")
        val tor = Path(dir, "tor")
        SystemFileSystem.createDirectories(tor)
        TestFiles.writeText(Path(tor, "state"), "tor")
        TestFiles.writeText(Path(dir, "vault.db"), "db")
        // Linux and macOS delete nothing in a read-only directory, and Windows no file that is open without leave to.
        val state = File(tor.toString(), "state").toPath()
        val open = if (DesktopOs.current == DesktopOs.WINDOWS) {
            FileChannel.open(state, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)
        } else {
            null
        }
        File(tor.toString()).setWritable(false)
        try {
            val failure = assertFailsWith<IOException> { LocalStoreReset(dir, InMemoryKeyStore()).wipe() }
            assertTrue("tor" in failure.message.orEmpty(), "names the file: ${failure.message}")
            assertEquals(listOf("tor"), TestFiles.names(dir), "everything else was deleted")
        } finally {
            open?.close()
            File(tor.toString()).setWritable(true)
        }
    }
}
