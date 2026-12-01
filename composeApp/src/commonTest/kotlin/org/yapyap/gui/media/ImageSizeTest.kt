package org.yapyap.gui.media

import org.yapyap.orchestrator.runtime.message.MediaSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ImageSizeTest {
    @Test
    fun containerImageSize_png_readsIhdr() {
        val png = byteArrayOf(0x89.toByte()) + "PNG".encodeToByteArray() + byteArrayOf(0x0D, 0x0A, 0x1A, 0x0A) +
                be32(13) + "IHDR".encodeToByteArray() + be32(640) + be32(480) + ByteArray(5)

        assertEquals(MediaSize(640, 480), sizeOf(png))
    }

    @Test
    fun containerImageSize_gif_readsLogicalScreen() {
        val gif = "GIF89a".encodeToByteArray() + le16(320) + le16(200) + ByteArray(3)

        assertEquals(MediaSize(320, 200), sizeOf(gif))
    }

    @Test
    fun containerImageSize_bmpTopDown_readsAbsoluteHeight() {
        val bmp = "BM".encodeToByteArray() + ByteArray(16) + le32(100) + le32(-50) + ByteArray(4)

        assertEquals(MediaSize(100, 50), sizeOf(bmp))
    }

    @Test
    fun containerImageSize_webpLossy_readsFrameSize() {
        val webp = riff("VP8 ") + ByteArray(3) + byteArrayOf(0x9D.toByte(), 0x01, 0x2A) + le16(800) + le16(600)

        assertEquals(MediaSize(800, 600), sizeOf(webp))
    }

    @Test
    fun containerImageSize_webpLossless_readsPackedSize() {
        val bits = (1000 - 1) or ((700 - 1) shl 14)
        val webp = riff("VP8L") + byteArrayOf(0x2F) + le32(bits)

        assertEquals(MediaSize(1000, 700), sizeOf(webp))
    }

    @Test
    fun containerImageSize_webpExtended_readsCanvasSize() {
        val webp = riff("VP8X") + ByteArray(4) + le24(1920 - 1) + le24(1080 - 1)

        assertEquals(MediaSize(1920, 1080), sizeOf(webp))
    }

    @Test
    fun containerImageSize_jpegAfterAppSegment_readsFrameHeaderSize() {
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte()) + be16(2 + 14) + ByteArray(14)
        val sof = byteArrayOf(0xFF.toByte(), 0xC0.toByte()) + be16(11) + byteArrayOf(8) + be16(768) + be16(1024)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + sof + ByteArray(8)

        assertEquals(MediaSize(1024, 768), sizeOf(jpeg))
    }

    @Test
    fun containerImageSize_jpegWithoutFrameHeader_isNull() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0, 4, 0, 0)

        assertNull(containerImageSize(MemoryBytes(jpeg)))
    }

    @Test
    fun containerImageSize_truncatedPng_isNull() {
        val png = byteArrayOf(0x89.toByte()) + "PNG".encodeToByteArray() + ByteArray(10)

        assertNull(containerImageSize(MemoryBytes(png)))
    }

    @Test
    fun containerImageSize_zeroWidth_isNull() {
        assertNull(containerImageSize(MemoryBytes("GIF89a".encodeToByteArray() + le16(0) + le16(5))))
    }

    @Test
    fun containerImageSize_unknownBytes_isNull() {
        assertNull(containerImageSize(MemoryBytes(ByteArray(40) { it.toByte() })))
    }

    @Test
    fun containerImageSize_empty_isNull() {
        assertNull(containerImageSize(MemoryBytes(ByteArray(0))))
    }

    private fun sizeOf(bytes: ByteArray) = containerImageSize(MemoryBytes(bytes))

    private fun riff(chunk: String) =
        "RIFF".encodeToByteArray() + le32(0) + "WEBP".encodeToByteArray() + chunk.encodeToByteArray() + le32(0)

    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun be32(v: Int) = be16(v ushr 16) + be16(v)
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun le24(v: Int) = le16(v) + byteArrayOf((v ushr 16).toByte())
    private fun le32(v: Int) = le16(v) + le16(v ushr 16)

    private class MemoryBytes(private val data: ByteArray) : ByteSource {
        override val size: Long = data.size.toLong()

        override fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset >= size) return ByteArray(0)
            return data.copyOfRange(offset.toInt(), minOf(size, offset + length).toInt())
        }
    }
}
