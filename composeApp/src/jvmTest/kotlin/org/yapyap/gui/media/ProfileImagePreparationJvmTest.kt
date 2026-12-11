package org.yapyap.gui.media

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileImagePreparationJvmTest {
    private fun png(width: Int, height: Int, alpha: Boolean = false): ByteArray {
        val type = if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val image = BufferedImage(width, height, type)
        for (x in 0 until width) for (y in 0 until height) {
            image.setRGB(x, y, Color(x * 255 / width, y * 255 / height, (x + y) % 256).rgb)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun resizeProfileImage_avatar_isASquareUnderTheBound() {
        val resized = assertNotNull(resizeProfileImage(png(3000, 2000), ProfileImageKind.Avatar))

        assertEquals(512, resized.size.width)
        assertEquals(512, resized.size.height)
        assertEquals("image/jpeg", resized.mimeType)
        assertTrue(resized.bytes.size < 1_000_000)
        val decoded = assertNotNull(ImageIO.read(resized.bytes.inputStream()))
        assertEquals(512, decoded.width)
    }

    @Test
    fun resizeProfileImage_background_keepsTheAspectRatio() {
        val resized = assertNotNull(resizeProfileImage(png(3000, 2000), ProfileImageKind.Background))

        assertEquals(1600, resized.size.width)
        assertTrue(abs(resized.size.height - 1067) <= 1)
        assertTrue(resized.bytes.size < 3_000_000)
    }

    @Test
    fun resizeProfileImage_transparentImage_staysPng() {
        val resized = assertNotNull(resizeProfileImage(png(64, 64, alpha = true), ProfileImageKind.Avatar))

        assertEquals("image/png", resized.mimeType)
        assertEquals(64, resized.size.width)
    }

    @Test
    fun resizeProfileImage_notAnImage_isNullOrThrows() {
        val result = runCatching { resizeProfileImage(byteArrayOf(1, 2, 3), ProfileImageKind.Avatar) }

        assertNull(result.getOrNull())
    }

    @Test
    fun resizeProfileImage_textFile_isNullOrThrows() {
        val text = "hello, this is not a picture\n".repeat(50).encodeToByteArray()

        assertNull(runCatching { resizeProfileImage(text, ProfileImageKind.Avatar) }.getOrNull())
    }

    @Test
    fun resizeProfileImage_truncatedPng_isNullOrThrows() {
        val bytes = png(400, 300)
        val truncated = bytes.copyOf(bytes.size / 3)

        assertNull(runCatching { resizeProfileImage(truncated, ProfileImageKind.Avatar) }.getOrNull())
    }
}
