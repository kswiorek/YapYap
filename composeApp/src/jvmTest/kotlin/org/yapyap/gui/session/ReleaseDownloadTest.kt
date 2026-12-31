package org.yapyap.gui.session

import org.yapyap.config.ReleaseAsset
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReleaseDownloadTest {
    private val content = ByteArray(200_000) { it.toByte() }
    private val source = Files.createTempFile("yapyap-release", ".apk").also { it.writeBytes(content) }

    @AfterTest
    fun cleanUp() = source.deleteExisting()

    @Test
    fun download_writesTheReleasesFile_withItsProgress() {
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        val digest = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
        downloadRelease(ReleaseAsset(source.toUri().toString(), digest), output, progress::add)
        assertContentEquals(content, output.toByteArray())
        assertEquals(100, progress.last())
    }

    @Test
    fun download_refusesAnotherFile() {
        assertFailsWith<IOException> {
            downloadRelease(ReleaseAsset(source.toUri().toString(), "00".repeat(32)), ByteArrayOutputStream()) {}
        }
    }
}
