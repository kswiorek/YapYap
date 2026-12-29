package org.yapyap.crypto

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FileKeyringSessionFactoryTest {
    private val directory = Files.createTempDirectory("relay-keys")
    private val file = directory.resolve("keyring")

    @Test
    fun setPassword_thenAnotherSession_readsItBack() {
        FileKeyringSessionFactory(file).open().use { it.setPassword("org.yapyap", "account:key", "c2VjcmV0 with spaces") }
        FileKeyringSessionFactory(file).open().use { it.setPassword("org.yapyap", "device:key", "second") }

        FileKeyringSessionFactory(file).open().use { session ->
            assertEquals("c2VjcmV0 with spaces", session.getPassword("org.yapyap", "account:key"))
            assertEquals("second", session.getPassword("org.yapyap", "device:key"))
        }
    }

    @Test
    fun setPassword_existingEntry_replacedWithoutTemporaryFilesLeft() {
        val session = FileKeyringSessionFactory(file).open()
        session.setPassword("s", "a", "one")
        session.setPassword("s", "a", "two")

        assertEquals("two", session.getPassword("s", "a"))
        assertEquals(listOf(file), Files.list(directory).use { it.toList() })
        // Windows has no such permissions.
        if ("posix" !in file.fileSystem.supportedFileAttributeViews()) return
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun deletePassword_removesEntryAndMissingOneIsNoOp() {
        val session = FileKeyringSessionFactory(file).open()
        session.setPassword("s", "a", "one")
        session.deletePassword("s", "a")
        session.deletePassword("s", "never-there")

        assertFailsWith<NoSuchElementException> { session.getPassword("s", "a") }
        assertTrue(Files.readString(file).isBlank())
    }

    @Test
    fun getPassword_noFile_throws() {
        assertFailsWith<NoSuchElementException> { FileKeyringSessionFactory(file).open().getPassword("s", "a") }
    }
}
