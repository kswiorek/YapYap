package org.yapyap.logging

import kotlinx.io.files.Path
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileAppLoggerTest {

    private val directory: File = Files.createTempDirectory("yapyap-log").toFile()
    private val console = mutableListOf<String>()

    private fun logger(config: LogConfig) =
        FileAppLogger(Path(directory.path), config) { _, line -> console += line }

    private fun line(log: AppLogger, text: String) =
        log.info(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = text)

    private fun file(name: String) = File(directory, name)

    @Test
    fun log_overMaxFileBytes_rotatesAndDeletesOldest() {
        val log = logger(LogConfig(maxFileBytes = 200, fileCount = 3, toConsole = false))
        repeat(20) { line(log, "line number $it with some padding to fill the file") }
        log.close()

        assertTrue(file("yapyap.log").exists())
        assertTrue(file("yapyap.log.1").exists())
        assertTrue(file("yapyap.log.2").exists())
        assertFalse(file("yapyap.log.3").exists())
        for (name in listOf("yapyap.log", "yapyap.log.1", "yapyap.log.2")) {
            assertTrue(file(name).length() <= 200, "$name is over the limit")
        }
        assertTrue(file("yapyap.log").readText().contains("line number 19"))
        assertFalse(directory.listFiles()!!.any { f -> f.readText().contains("line number 0 ") })
    }

    @Test
    fun log_belowMinLevel_dropped() {
        val log = logger(LogConfig(minLevel = LogLevel.WARN))
        line(log, "info line")
        log.warn(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = "warn line")
        log.close()

        val text = file("yapyap.log").readText()
        assertFalse(text.contains("info line"))
        assertTrue(text.contains("warn line"))
        assertEquals(1, console.size)
    }

    @Test
    fun log_consoleOff_writesFileOnly() {
        val log = logger(LogConfig(toConsole = false))
        line(log, "only in the file")
        log.close()

        assertTrue(console.isEmpty())
        assertTrue(file("yapyap.log").readText().contains("only in the file"))
    }

    @Test
    fun log_fileOff_writesConsoleOnly() {
        val log = logger(LogConfig(toFile = false))
        line(log, "only on the console")
        log.close()

        assertEquals(1, console.size)
        assertFalse(file("yapyap.log").exists())
    }
}
