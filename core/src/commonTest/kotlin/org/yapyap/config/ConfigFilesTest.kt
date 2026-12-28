package org.yapyap.config

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConfigFilesTest {
    private val tempDirs = TempDirs()
    private val directory = tempDirs.create("yapyap-config")
    private val file = Path(directory, "some.toml")

    @AfterTest
    fun cleanUp() = tempDirs.deleteAll()

    @Test
    fun read_noFile_isNull() {
        assertNull(readConfigFile(file))
    }

    @Test
    fun replace_existingFile_writesTheNewText_andLeavesNothingBeside() {
        SystemFileSystem.sink(file).buffered().use { it.writeString("old") }

        replaceConfigFile(file, "new")

        assertEquals("new", readConfigFile(file))
        assertEquals(listOf("some.toml"), SystemFileSystem.list(directory).map { it.name })
    }
}
