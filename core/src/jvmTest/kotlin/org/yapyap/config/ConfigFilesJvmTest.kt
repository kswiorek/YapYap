package org.yapyap.config

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

class ConfigFilesJvmTest {
    private val dir = Files.createTempDirectory("yapyap-config").toFile()
    private val file = File(dir, "some.toml")

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun replace_aFileOthersCanRead_closesItToThem_andLeavesNothingBeside() {
        file.writeText("old")
        val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        if (posix) Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r--r--"))

        replaceConfigFile(Path(file.path), "new")

        assertEquals("new", readConfigFile(Path(file.path)))
        assertEquals(listOf("some.toml"), dir.list()!!.toList())
        if (posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
    }

    @Test
    fun replace_thatFails_leavesTheOldFile() {
        file.mkdirs()
        File(file, "child").writeText("x")

        assertFails { replaceConfigFile(Path(file.path), "new") }

        assertEquals(listOf("some.toml"), dir.list()!!.toList())
        assertEquals("x", File(file, "child").readText())
    }

    @Test
    fun changes_systemGivesNoEvents_looksAtTheFileInstead() = runBlocking {
        val watcher = JvmConfigFileWatcher(Path(file.path), openWatchService = { throw IOException("too many watches") })
        var emitted = 0
        withTimeout(30.seconds) {
            watcher.changes().onEach {
                emitted++
                if (emitted == 1) launch { file.writeText("edited") }
            }.first { emitted == 2 }
        }
        Unit
    }
}
