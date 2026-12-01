package org.yapyap.gui.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnimatedSignatureTest {
    @Test
    fun isAnimatedSignature_gif89a_isTrue() {
        assertTrue(isAnimatedSignature(ascii("GIF89a")))
    }

    @Test
    fun isAnimatedSignature_gif87a_isTrue() {
        assertTrue(isAnimatedSignature(ascii("GIF87a")))
    }

    @Test
    fun isAnimatedSignature_extendedWebpWithAnimationFlag_isTrue() {
        assertTrue(isAnimatedSignature(extendedWebp(flags = 0x02)))
    }

    @Test
    fun isAnimatedSignature_extendedWebpWithoutAnimationFlag_isFalse() {
        assertFalse(isAnimatedSignature(extendedWebp(flags = 0x00)))
    }

    @Test
    fun isAnimatedSignature_extendedWebpWithAlphaFlagOnly_isFalse() {
        assertFalse(isAnimatedSignature(extendedWebp(flags = 0x10)))
    }

    @Test
    fun isAnimatedSignature_simpleLossyWebp_isFalse() {
        val header = ascii("RIFF") + ByteArray(4) + ascii("WEBP") + ascii("VP8 ") + ByteArray(8)
        assertFalse(isAnimatedSignature(header))
    }

    @Test
    fun isAnimatedSignature_pngSignature_isFalse() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertFalse(isAnimatedSignature(png))
    }

    @Test
    fun isAnimatedSignature_jpegSignature_isFalse() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertFalse(isAnimatedSignature(jpeg))
    }

    @Test
    fun isAnimatedSignature_emptyArray_isFalse() {
        assertFalse(isAnimatedSignature(ByteArray(0)))
    }

    @Test
    fun isAnimatedSignature_truncatedGifPrefix_isFalse() {
        assertFalse(isAnimatedSignature(ascii("GIF")))
    }

    @Test
    fun isAnimatedSignature_webpCutBeforeFlagByte_isFalse() {
        val truncated = ascii("RIFF") + ByteArray(4) + ascii("WEBP") + ascii("VP8X") + ByteArray(4)
        assertFalse(isAnimatedSignature(truncated))
    }

    private fun ascii(text: String): ByteArray = text.encodeToByteArray()

    /** A 21-byte extended WebP header: RIFF, size, WEBP, VP8X, chunk size, then the flags byte at index 20. */
    private fun extendedWebp(flags: Int): ByteArray =
        ascii("RIFF") + ByteArray(4) + ascii("WEBP") + ascii("VP8X") + ByteArray(4) + byteArrayOf(flags.toByte())
}
