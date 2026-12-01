package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize

/**
 * The size of the image in [source], read from its header only, or null when it cannot be read
 * (an unknown format, a file this platform cannot open). The pixels are the stored ones: the
 * decoder shows them, with no EXIF turn applied.
 */
expect suspend fun readImageSize(source: FileSource): MediaSize?

/** The size as shown of an image or video that is attached, or null for anything else or on failure. */
suspend fun readMediaSize(source: FileSource, mimeType: String?): MediaSize? = when (mediaKind(mimeType)) {
    MediaKind.Image, MediaKind.Animated -> readImageSize(source)
    MediaKind.Video -> readVideoShape(source)?.displaySize
    MediaKind.Other -> null
}

/** The size from a PNG, GIF, JPEG, WebP or BMP header; null when none matches or the header is cut short. */
fun containerImageSize(bytes: ByteSource): MediaSize? {
    val head = bytes.read(0, HEADER_BYTES)
    val size = when {
        head.startsWith(PNG_SIGNATURE) -> png(head)
        head.startsWith("GIF8".encodeToByteArray()) -> gif(head)
        head.startsWith("BM".encodeToByteArray()) -> bmp(head)
        head.startsWith("RIFF".encodeToByteArray()) && head.hasAt(8, "WEBP") -> webp(head)
        head.startsWith(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) -> jpeg(bytes)
        else -> null
    } ?: return null
    return if (size.first > 0 && size.second > 0) MediaSize(size.first, size.second) else null
}

private const val HEADER_BYTES = 32
private const val MAX_JPEG_SEGMENTS = 256
private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

private fun png(h: ByteArray): Pair<Int, Int>? =
    if (h.size >= 24 && h.hasAt(12, "IHDR")) h.be32(16) to h.be32(20) else null

private fun gif(h: ByteArray): Pair<Int, Int>? = if (h.size >= 10) h.le16(6) to h.le16(8) else null

private fun bmp(h: ByteArray): Pair<Int, Int>? =
    if (h.size >= 26) h.le32(18) to kotlin.math.abs(h.le32(22)) else null

private fun webp(h: ByteArray): Pair<Int, Int>? {
    return when {
        h.size >= 30 && h.hasAt(12, "VP8X") -> (h.le24(24) + 1) to (h.le24(27) + 1)
        h.size >= 25 && h.hasAt(12, "VP8L") && h[20] == 0x2F.toByte() -> {
            val bits = h.le32(21)
            ((bits and 0x3FFF) + 1) to (((bits ushr 14) and 0x3FFF) + 1)
        }

        h.size >= 30 && h.hasAt(12, "VP8 ") -> (h.le16(26) and 0x3FFF) to (h.le16(28) and 0x3FFF)
        else -> null
    }
}

/** Walks the marker segments to the first start-of-frame, which holds the height then the width. */
private fun jpeg(bytes: ByteSource): Pair<Int, Int>? {
    var offset = 2L
    repeat(MAX_JPEG_SEGMENTS) {
        val segment = bytes.read(offset, 9)
        if (segment.size < 4 || segment[0] != 0xFF.toByte()) return null
        val marker = segment[1].toInt() and 0xFF
        when {
            marker == 0xFF -> {
                offset += 1
                return@repeat
            }

            marker == 0x01 || marker in 0xD0..0xD8 -> {
                offset += 2
                return@repeat
            }

            marker == 0xD9 || marker == 0xDA -> return null
            marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC ->
                return if (segment.size >= 9) segment.be16(7) to segment.be16(5) else null
        }
        offset += 2 + segment.be16(2)
    }
    return null
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.hasAt(at: Int, text: String): Boolean =
    size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

private fun ByteArray.byteAt(at: Int): Int = this[at].toInt() and 0xFF
private fun ByteArray.be16(at: Int): Int = (byteAt(at) shl 8) or byteAt(at + 1)
private fun ByteArray.be32(at: Int): Int = (be16(at) shl 16) or be16(at + 2)
private fun ByteArray.le16(at: Int): Int = byteAt(at) or (byteAt(at + 1) shl 8)
private fun ByteArray.le24(at: Int): Int = le16(at) or (byteAt(at + 2) shl 16)
private fun ByteArray.le32(at: Int): Int = le24(at) or (byteAt(at + 3) shl 24)
