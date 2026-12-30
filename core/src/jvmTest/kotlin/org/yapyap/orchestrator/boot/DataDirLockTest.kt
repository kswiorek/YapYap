package org.yapyap.orchestrator.boot

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * The data-dir lock on the JVM. Runs here rather than in common tests: Android local unit tests
 * see a stubbed `android.os.Process`, so the Android actual is only exercised on a device.
 */
class DataDirLockTest {

    @Test
    fun lock_is_exclusive_and_releasable() = runTest {
        val dir = Path(SystemTemporaryDirectory.toString(), "yapyap-locktest-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        try {
            val first = acquireDataDirLock(dir)
            assertNotNull(first, "first acquire must succeed")
            assertNull(acquireDataDirLock(dir), "second acquire while held must fail")
            first.close()
            assertNotNull(
                acquireDataDirLock(dir)?.also { it.close() },
                "acquire after release must succeed",
            )
        } finally {
            SystemFileSystem.delete(Path(dir.toString() + "/app.lock"), mustExist = false)
            SystemFileSystem.delete(dir, mustExist = false)
        }
    }

    @Test
    fun lock_file_reports_holder_pid() = runTest {
        val dir = Path(SystemTemporaryDirectory.toString(), "yapyap-lockpid-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        var held: DataDirLock? = null
        try {
            assertNull(readDataDirLockHolder(dir), "no file yet: holder unknown")
            held = assertNotNull(acquireDataDirLock(dir))
            assertEquals(
                currentProcessPid(),
                readDataDirLockHolder(dir),
                "holder record must be our own PID while held",
            )
        } finally {
            held?.close()
            SystemFileSystem.delete(Path(dir.toString() + "/app.lock"), mustExist = false)
            SystemFileSystem.delete(dir, mustExist = false)
        }
    }

    /** Older versions lock the whole file. */
    @Test
    fun acquire_whileAnOlderVersionHoldsTheDirectory_fails() = runTest {
        val dir = Path(SystemTemporaryDirectory.toString(), "yapyap-lockold-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        try {
            RandomAccessFile("$dir/app.lock", "rw").use { older ->
                assertNotNull(older.channel.tryLock())
                assertNull(acquireDataDirLock(dir))
            }
        } finally {
            SystemFileSystem.delete(Path("$dir/app.lock"), mustExist = false)
            SystemFileSystem.delete(dir, mustExist = false)
        }
    }
}
