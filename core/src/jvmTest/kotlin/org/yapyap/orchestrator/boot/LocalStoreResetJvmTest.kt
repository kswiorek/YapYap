package org.yapyap.orchestrator.boot

import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFiles
import java.io.File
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
        // A read-only directory refuses to give up its children, like an open file on Windows.
        File(tor.toString()).setWritable(false)
        try {
            val failure = assertFailsWith<IOException> { LocalStoreReset(dir, InMemoryKeyStore()).wipe() }
            assertTrue("tor" in failure.message.orEmpty(), "names the file: ${failure.message}")
            assertEquals(listOf("tor"), TestFiles.names(dir), "everything else was deleted")
        } finally {
            File(tor.toString()).setWritable(true)
        }
    }
}
