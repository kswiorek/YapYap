package org.yapyap.gui.platform

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class NamedCopiesTest {
    private val directory = Files.createTempDirectory("yapyap-named-copies").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun windowsFileName_ordinaryName_staysAsItIs() {
        assertEquals("Zażółć gęślą (1).tar.gz", windowsFileName("Zażółć gęślą (1).tar.gz"))
    }

    @Test
    fun windowsFileName_whatWindowsRefuses_isReplaced() {
        assertEquals("12_30_ why_.txt", windowsFileName("12:30? why*.txt"))
        assertEquals(".._.._evil.exe", windowsFileName("../..\\evil.exe"))
        assertEquals("trailing", windowsFileName("trailing. ."))
        assertEquals("_nul.txt", windowsFileName("nul.txt"))
        assertEquals("_", windowsFileName(".."))
    }

    @Test
    fun namedCopy_ofAStoredFile_hasTheNameAndTheContent() {
        val stored = File(directory, "0a1b2c3d").apply { writeText("hello") }

        val copy = namedCopy(stored, "a/b: c.txt")

        assertEquals("a_b_ c.txt", copy.name)
        assertEquals("hello", copy.readText())
        copy.parentFile.deleteRecursively()
    }
}
