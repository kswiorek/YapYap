package org.yapyap.orchestrator

import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import org.yapyap.logging.AppLog
import org.yapyap.logging.AppLogger
import org.yapyap.logging.FileAppLogger
import org.yapyap.logging.LogConfig
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.testfixtures.TempDirs
import org.yapyap.wiring.Platform
import org.yapyap.wiring.ProcessEnd
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class ExportLogTest {
    private val tempDirs = TempDirs()

    private class LoggingPlatform : Platform by TestPlatform() {
        override fun logger(logDirectory: Path): AppLogger =
            FileAppLogger(logDirectory, LogConfig(toConsole = false)) { _, _ -> }

        override fun processEnds(logDirectory: Path): List<ProcessEnd> =
            listOf(ProcessEnd(Instant.fromEpochSeconds(1), "it froze", mapOf("status" to 6), trace = "\"main\" stuck"))
    }

    private var started: DefaultOrchestrator? = null

    private suspend fun start(): DefaultOrchestrator =
        testOrchestrator(tempDirs.create("export-log"), LoggingPlatform()).also {
            started = it
            it.start()
        }

    @AfterTest
    fun tearDown() {
        // Lets go of its files, which Windows does not delete while they are open.
        runBlocking { started?.resetApp() }
        AppLog.reset()
        tempDirs.deleteAll()
    }

    @Test
    fun exportLog_afterStart_handsOutTheLogWithEarlierEnds_andDeletesTheCopy() = runBlocking {
        val orchestrator = start()
        var copy: Path? = null

        val saved = orchestrator.exportLog { source ->
            val path = (source as FileSource.LocalPath).path
            copy = path
            val text = SystemFileSystem.source(path).buffered().use { it.readString() }
            assertTrue("An earlier run ended: it froze" in text && "\"main\" stuck" in text, text)
            false
        }

        assertFalse(saved)
        assertFalse(SystemFileSystem.exists(checkNotNull(copy)))
    }

    @Test
    fun exportLog_saveFails_throwsItAndDeletesTheCopy() = runBlocking {
        val orchestrator = start()
        var copy: Path? = null

        assertFailsWith<UnsupportedOperationException> {
            orchestrator.exportLog { source ->
                copy = (source as FileSource.LocalPath).path
                throw UnsupportedOperationException()
            }
        }

        assertFalse(SystemFileSystem.exists(checkNotNull(copy)))
    }

    @Test
    fun exportLog_beforeStart_throws() {
        val orchestrator = testOrchestrator(tempDirs.create("export-log"), LoggingPlatform())
        assertFailsWith<IllegalStateException> { runBlocking { orchestrator.exportLog { true } } }
    }
}
