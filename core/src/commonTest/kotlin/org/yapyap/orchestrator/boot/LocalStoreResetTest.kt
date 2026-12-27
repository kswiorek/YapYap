package org.yapyap.orchestrator.boot

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFiles
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The wipe leaves the held lock file: Windows refuses to delete an open file. */
class LocalStoreResetTest {

    private val dirs = TempDirs()

    @AfterTest
    fun cleanUp() = dirs.deleteAll()

    @Test
    fun wipe_keepsTheLockFile_andDeletesTheRest() = runTest {
        val dir = dirs.create("yapyap-reset")
        for (sub in listOf("logs", "tor")) SystemFileSystem.createDirectories(Path(dir, sub))
        for (name in listOf("vault.db", "logs/yapyap.log", "tor/state", "userSettings.toml", "services.toml")) {
            TestFiles.writeText(Path(dir, name), name)
        }
        val lock = checkNotNull(acquireDataDirLock(dir))
        try {
            LocalStoreReset(dir, InMemoryKeyStore()).wipe()
            assertEquals(listOf(DATA_DIR_LOCK_FILE), TestFiles.names(dir))
        } finally {
            lock.close()
        }
    }
}
