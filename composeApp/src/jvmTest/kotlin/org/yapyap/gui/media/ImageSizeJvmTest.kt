package org.yapyap.gui.media

import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ImageSizeJvmTest {
    private val files = mutableListOf<File>()

    @AfterTest
    fun cleanUp() = files.forEach { it.delete() }

    @Test
    fun readImageSize_generatedPng_isItsSize() = runBlocking {
        assertEquals(MediaSize(37, 21), readImageSize(encoded("png", 37, 21)))
    }

    @Test
    fun readImageSize_generatedGif_isItsSize() = runBlocking {
        assertEquals(MediaSize(30, 50), readImageSize(encoded("gif", 30, 50)))
    }

    @Test
    fun readImageSize_generatedJpeg_isItsSize() = runBlocking {
        assertEquals(MediaSize(64, 48), readImageSize(encoded("jpg", 64, 48)))
    }

    @Test
    fun readImageSize_missingFile_isNull() = runBlocking {
        assertNull(readImageSize(FileSource.LocalPath(Path("/nonexistent/none.png"))))
    }

    @Test
    fun readMediaSize_imageMime_isItsSize() = runBlocking {
        assertEquals(MediaSize(8, 9), readMediaSize(encoded("png", 8, 9), "image/png"))
    }

    @Test
    fun readMediaSize_otherMime_isNull() = runBlocking {
        assertNull(readMediaSize(encoded("png", 8, 9), "application/pdf"))
    }

    private fun encoded(format: String, width: Int, height: Int): FileSource {
        val file = File.createTempFile("size", ".$format").also(files::add)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(image, format, file)
        return FileSource.LocalPath(Path(file.path))
    }
}
