package org.yapyap.gui.session

import kotlinx.coroutines.runBlocking
import org.yapyap.gui.platform.DesktopOs
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxPackageUpdatesTest {
    private val dir = Files.createTempDirectory("yapyap-packages-test")
    private val repositoryFile = dir.resolve("yapyap.repo")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    /** With a helper that writes its arguments down, says something and exits with [exit]. */
    private fun updates(exit: Int): LinuxPackageUpdates {
        val helper = dir.resolve("helper")
        helper.writeText("printf '%s %s' \"\$1\" \"\$2\" > '${dir.resolve("asked")}'\necho 'no such package'\nexit $exit\n")
        return LinuxPackageUpdates(listOf("/bin/sh", "$helper"), repositoryFile)
    }

    @Test
    fun update_asksForTheChannel() = runBlocking {
        if (DesktopOs.current == DesktopOs.Windows) return@runBlocking
        assertTrue(updates(exit = 0).update(beta = true))
        assertEquals("update beta", dir.resolve("asked").readText())
        assertTrue(updates(exit = 0).setUp(beta = false))
        assertEquals("repository stable", dir.resolve("asked").readText())
    }

    @Test
    fun update_dialogClosed_isNoFailure_butAFailedRunIs() = runBlocking {
        if (DesktopOs.current == DesktopOs.Windows) return@runBlocking
        assertFalse(updates(exit = 126).update(beta = false))
        val failure = assertFailsWith<IOException> { updates(exit = 1).update(beta = false) }
        assertTrue("no such package" in failure.message.orEmpty())
    }

    @Test
    fun isSetUp_followsTheRepositoryFile() = runBlocking {
        assertFalse(updates(exit = 0).isSetUp())
        repositoryFile.writeText("[yapyap]\n")
        assertTrue(updates(exit = 0).isSetUp())
    }
}
