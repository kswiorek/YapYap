package org.yapyap.logging

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class FileAppLoggerTest {

    private val tempDirs = TempDirs()
    private val directory = tempDirs.create("yapyap-log")
    private val console = mutableListOf<String>()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    private fun logger(config: LogConfig) =
        FileAppLogger(directory, config) { _, line -> console += line }

    private fun line(log: AppLogger, text: String) =
        log.info(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = text)

    private fun names() = SystemFileSystem.list(directory).map { it.name }.toSet()

    private fun read(name: String): String =
        SystemFileSystem.source(Path(directory, name)).buffered().use { it.readString() }

    @Test
    fun log_overMaxFileBytes_rotatesAndDeletesOldest() {
        val log = logger(LogConfig(maxFileBytes = 200, fileCount = 3, toConsole = false))
        repeat(20) { line(log, "line number $it with some padding to fill the file") }
        log.close()

        assertEquals(setOf("yapyap.log", "yapyap.log.1", "yapyap.log.2"), names())
        for (name in names()) assertTrue(read(name).length <= 200, "$name is over the limit")
        assertTrue("line number 19" in read("yapyap.log"))
        assertFalse(names().any { "line number 0 " in read(it) })
    }

    @Test
    fun copy_afterRotation_holdsEveryKeptFileOldestFirst_andLoggingGoesOn() {
        val log = logger(LogConfig(maxFileBytes = 200, fileCount = 3, toConsole = false))
        repeat(20) { line(log, "line number $it with some padding to fill the file") }

        val copy = assertNotNull(log.copy())
        line(log, "after the copy")
        log.close()

        val text = SystemFileSystem.source(copy).buffered().use { it.readString() }
        val numbers = Regex("line number (\\d+)").findAll(text).map { it.groupValues[1].toInt() }.toList()
        assertTrue(numbers.size > 2, "Only $numbers")
        assertEquals((20 - numbers.size until 20).toList(), numbers)
        assertFalse("after the copy" in text)
        assertTrue("after the copy" in read("yapyap.log"))
    }

    @Test
    fun copy_consoleOnly_isNull() {
        assertNull(logger(LogConfig(toFile = false)).copy())
    }

    @Test
    fun log_oneFileOverMaxFileBytes_startsItAgain() {
        val log = logger(LogConfig(maxFileBytes = 100, fileCount = 1, toConsole = false))
        repeat(4) { line(log, "line $it") }
        log.close()

        assertEquals(setOf("yapyap.log"), names())
        assertTrue("line 3" in read("yapyap.log"))
        assertFalse("line 0" in read("yapyap.log"))
    }

    @Test
    fun log_existingFile_appends() {
        repeat(2) { run -> logger(LogConfig()).also { line(it, "run $run") }.close() }

        assertEquals(2, read("yapyap.log").trim().lines().size)
    }

    @Test
    fun log_fields_followTheMessage() {
        val log = logger(LogConfig())
        log.info(LogComponent.DATABASE, LogEvent.DATABASE_INITIALIZED, "opened", mapOf("rows" to 3, "name" to null))
        log.close()

        assertTrue(console.single().endsWith("[DATABASE][INFO][DATABASE_INITIALIZED] opened | rows=3, name=null"))
    }

    @Test
    fun logTimestamp_anyInstant_hasThreeFractionDigits() {
        assertEquals("2026-12-25T13:01:59.000Z", logTimestamp(Instant.parse("2026-12-25T13:01:59Z")))
        assertEquals("2026-12-25T13:01:59.120Z", logTimestamp(Instant.parse("2026-12-25T13:01:59.120Z")))
        assertEquals("2026-12-25T13:01:59.123Z", logTimestamp(Instant.parse("2026-12-25T13:01:59.123456789Z")))
    }

    @Test
    fun log_belowMinLevel_dropped() {
        val log = logger(LogConfig(minLevel = LogLevel.WARN))
        line(log, "info line")
        log.warn(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = "warn line")
        log.close()

        val text = read("yapyap.log")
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
        assertTrue(read("yapyap.log").contains("only in the file"))
    }

    @Test
    fun log_fileOff_writesConsoleOnly() {
        val log = logger(LogConfig(toFile = false))
        line(log, "only on the console")
        log.close()

        assertEquals(1, console.size)
        assertFalse("yapyap.log" in names())
    }
}
