package org.yapyap.gui.desktop

import org.yapyap.gui.desktop.SingleInstance.Claim
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SingleInstanceTest {
    /** Named short: with createTempDirectory's long number a socket's path is at the limit of macOS, some 100 characters. */
    private val sockets: Path =
        Files.createDirectory(Path.of(System.getProperty("java.io.tmpdir"), "yy-${Random.nextInt(0xFFFFFF).toString(16)}"))
    private val data: Path = Files.createTempDirectory("yy-data")
    private val opened = LinkedBlockingQueue<Unit>()

    @AfterTest
    fun cleanUp() {
        sockets.toFile().deleteRecursively()
        data.toFile().deleteRecursively()
    }

    private fun claim(directory: Path = data, hidden: Boolean = false) = SingleInstance.claim(directory, hidden, sockets)

    private fun first(): SingleInstance = assertIs<Claim.First>(claim()).instance.also { it.listen { opened.put(Unit) } }

    @Test
    fun claim_whileTheAppRuns_opensItsWindow() {
        first().use {
            assertEquals(Claim.Running, claim())
            assertNotNull(opened.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun claim_hiddenWhileTheAppRuns_leavesItsWindow() {
        first().use {
            assertEquals(Claim.Running, claim(hidden = true))
            // The next start is answered after it, so a window asked for wrongly would show as a second one.
            assertEquals(Claim.Running, claim())
            assertNotNull(opened.poll(5, TimeUnit.SECONDS))
            assertNull(opened.poll())
        }
    }

    @Test
    fun claim_anotherDataDirectory_isItsOwnApp() {
        first().use {
            assertIs<Claim.First>(claim(directory = sockets)).instance.close()
        }
    }

    @Test
    fun claim_afterTheAppQuit_isFirstAgain() {
        first().close()
        first().close()
    }

    @Test
    fun claim_socketLeftByACrash_isTakenOver() {
        first().close()
        val name = first().use { sockets.toFile().list()!!.single() }
        Files.createFile(sockets.resolve(name))
        first().close()
    }
}
