package org.yapyap.logging

import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosAppLoggerTest {
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    private fun read(directory: Path, name: String): String =
        SystemFileSystem.source(Path(directory, name)).buffered().use { it.readString() }

    @Test
    fun info_writesLineWithFields_andDebugIsDropped() = runTest {
        val directory = tempDirs.create("yapyap-log")
        val logger = IosAppLogger(directory)
        logger.debug(LogComponent.DATABASE, LogEvent.DATABASE_INITIALIZED, "hidden")
        logger.info(LogComponent.DATABASE, LogEvent.DATABASE_INITIALIZED, "opened", mapOf("rows" to 3))
        logger.close()

        val line = read(directory, "yapyap.log").lines().single { it.isNotEmpty() }
        assertTrue(line.endsWith("[DATABASE][INFO][DATABASE_INITIALIZED] opened | rows=3"), line)
    }

    @Test
    fun info_overMaxBytes_rotatesAndKeepsFileCount() = runTest {
        val directory = tempDirs.create("yapyap-log")
        val logger = IosAppLogger(directory, maxFileBytes = 100, fileCount = 2)
        repeat(4) { logger.info(LogComponent.DATABASE, LogEvent.DATABASE_INITIALIZED, "line $it") }
        logger.close()

        assertEquals(setOf("yapyap.log", "yapyap.log.1"), SystemFileSystem.list(directory).map { it.name }.toSet())
        assertTrue("line 3" in read(directory, "yapyap.log"))
        assertTrue("line 2" in read(directory, "yapyap.log.1"))
    }
}
