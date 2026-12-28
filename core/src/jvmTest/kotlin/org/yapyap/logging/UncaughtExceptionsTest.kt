package org.yapyap.logging

import org.yapyap.testfixtures.TempDirs
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UncaughtExceptionsTest {
    private val tempDirs = TempDirs()
    private val before = Thread.getDefaultUncaughtExceptionHandler()

    @AfterTest
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(before)
        AppLog.reset()
        tempDirs.deleteAll()
    }

    @Test
    fun logUncaughtExceptions_calledTwice_logsACrashOnceThenHandsItOn() {
        val lines = mutableListOf<String>()
        val handedOn = mutableListOf<Throwable>()
        AppLog.init(FileAppLogger(tempDirs.create("uncaught"), LogConfig(toFile = false)) { _, line -> lines += line })
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            assertEquals(1, lines.size, "Logged before the platform ends the app")
            handedOn += error
        }

        logUncaughtExceptions()
        logUncaughtExceptions()
        val error = IllegalStateException("boom")
        thread(name = "worker") { throw error }.join()

        assertEquals(listOf<Throwable>(error), handedOn)
        assertTrue("UNCAUGHT_EXCEPTION" in lines.single() && "where=worker" in lines.single() && "boom" in lines.single())
    }
}
