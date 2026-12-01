package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize

/**
 * How a video's picture is stored and shown. [frameWidth] and [frameHeight] are the decoded frame's
 * pixels; [quarterTurns] (0..3) turns it clockwise for display, as phones record portrait video as a
 * landscape frame plus a rotation the player does not apply.
 */
data class VideoShape(val frameWidth: Int, val frameHeight: Int, val quarterTurns: Int) {
    /** The decoded frame's width / height. */
    val frameAspect: Float get() = frameWidth.toFloat() / frameHeight

    /** Width / height as shown, after the turn. */
    val displayAspect: Float get() = if (quarterTurns % 2 == 1) 1f / frameAspect else frameAspect

    /** The size in pixels as shown, after the turn. */
    val displaySize: MediaSize
        get() = if (quarterTurns % 2 == 1) MediaSize(frameHeight, frameWidth) else MediaSize(frameWidth, frameHeight)
}

/**
 * The video's shape read from its container header, or null when it cannot be read. The player
 * reads the size only once, as it opens, and keeps 16:9 when the decoder has not reported it yet;
 * the header is always there, so the box takes its shape from it.
 */
expect suspend fun readVideoShape(source: FileSource): VideoShape?

/** Random access to a file's bytes: [read] returns fewer bytes only at the end of the file. */
interface ByteSource {
    val size: Long
    fun read(offset: Long, length: Int): ByteArray
}

/** The shape from an MP4/MOV `tkhd` or a WebM/MKV `Video` element; null when neither is found. */
fun containerShape(bytes: ByteSource): VideoShape? {
    val head = bytes.read(0, 8)
    if (head.size < 8) return null
    return if (head.u32(0) == EBML_HEADER) Mkv(bytes).shape() else Mp4(bytes).shape()
}

private const val EBML_HEADER = 0x1A45DFA3L

/** ISO base media (MP4, MOV, 3GP): the first track header with a picture size, and its matrix's turn. */
private class Mp4(private val bytes: ByteSource) {
    private var boxesLeft = MAX_BOXES

    fun shape(): VideoShape? = scan(0, bytes.size, depth = 0)

    private fun scan(from: Long, to: Long, depth: Int): VideoShape? {
        var offset = from
        while (offset + 8 <= to && boxesLeft-- > 0) {
            val header = bytes.read(offset, 16)
            if (header.size < 8) return null
            var size = header.u32(0)
            val type = header.decodeToString(4, 8)
            var payload = offset + 8
            when (size) {
                1L -> {
                    if (header.size < 16) return null
                    size = header.u64(8)
                    payload = offset + 16
                }

                0L -> size = to - offset
            }
            if (size < payload - offset) return null
            val end = minOf(offset + size, to)
            when (type) {
                "moov", "trak" -> if (depth < 2) scan(payload, end, depth + 1)?.let { return it }
                "tkhd" -> trackSize(payload)?.let { return it }
            }
            offset = offset + size
        }
        return null
    }

    /**
     * A track header's 16.16 width and height and the turn its matrix applies. With the matrix's
     * `b = 1, c = -1` a point to the right lands below: a quarter turn clockwise on screen.
     */
    private fun trackSize(payload: Long): VideoShape? {
        val box = bytes.read(payload, TKHD_V1_BYTES)
        if (box.isEmpty()) return null
        val matrix = if (box[0].toInt() == 1) 52 else 40
        if (box.size < matrix + 44) return null
        val width = box.u32(matrix + 36) ushr 16
        val height = box.u32(matrix + 40) ushr 16
        if (width == 0L || height == 0L) return null
        val a = box.u32(matrix).toInt()
        val b = box.u32(matrix + 4).toInt()
        val turns = when {
            a == 0 && b > 0 -> 1
            a == 0 && b < 0 -> 3
            a < 0 -> 2
            else -> 0
        }
        return VideoShape(width.toInt(), height.toInt(), turns)
    }

    private companion object {
        const val MAX_BOXES = 4096
        const val TKHD_V1_BYTES = 96
    }
}

/** Matroska and WebM: the first `Video` element's display size, else its pixel size; never turned. */
private class Mkv(private val bytes: ByteSource) {
    private var elementsLeft = MAX_ELEMENTS

    fun shape(): VideoShape? = scan(0, bytes.size)

    private fun scan(from: Long, to: Long): VideoShape? {
        var offset = from
        while (offset < to && elementsLeft-- > 0) {
            val header = bytes.read(offset, 12)
            val id = readVint(header, 0, keepMarker = true) ?: return null
            val size = readVint(header, id.length, keepMarker = false) ?: return null
            val payload = offset + id.length + size.length
            val unknownSize = size.value == (1L shl (7 * size.length)) - 1
            val end = if (unknownSize) to else minOf(payload + size.value, to)
            when (id.value) {
                SEGMENT, TRACKS, TRACK_ENTRY -> scan(payload, end)?.let { return it }
                VIDEO -> return videoSize(payload, end)
                // Tracks come before the media; past the first cluster there is nothing to find.
                CLUSTER -> return null
            }
            if (unknownSize) return null
            offset = end
        }
        return null
    }

    private fun videoSize(from: Long, to: Long): VideoShape? {
        val values = mutableMapOf<Long, Long>()
        var offset = from
        while (offset < to && elementsLeft-- > 0) {
            val header = bytes.read(offset, 12)
            val id = readVint(header, 0, keepMarker = true) ?: break
            val size = readVint(header, id.length, keepMarker = false) ?: break
            val payload = offset + id.length + size.length
            if (id.value in SIZE_IDS && size.value in 1..8) {
                values[id.value] = bytes.read(payload, size.value.toInt())
                    .fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xFF) }
            }
            offset = payload + size.value
        }
        val display = values[DISPLAY_WIDTH]?.let { w -> values[DISPLAY_HEIGHT]?.let { h -> w to h } }
        val (width, height) = display ?: values[PIXEL_WIDTH]?.let { w -> values[PIXEL_HEIGHT]?.let { h -> w to h } }
        ?: return null
        if (width <= 0 || height <= 0) return null
        if (width > Int.MAX_VALUE || height > Int.MAX_VALUE) return null
        return VideoShape(width.toInt(), height.toInt(), quarterTurns = 0)
    }

    private class Vint(val value: Long, val length: Int)

    /** An EBML variable-length integer: the leading zero bits say how many bytes follow. */
    private fun readVint(buffer: ByteArray, at: Int, keepMarker: Boolean): Vint? {
        if (at >= buffer.size) return null
        val first = buffer[at].toInt() and 0xFF
        if (first == 0) return null
        val length = first.countLeadingZeroBits() - 24 + 1
        if (at + length > buffer.size) return null
        var value = if (keepMarker) first.toLong() else (first and (0xFF ushr length)).toLong()
        for (i in 1 until length) value = (value shl 8) or (buffer[at + i].toLong() and 0xFF)
        return Vint(value, length)
    }

    private companion object {
        const val MAX_ELEMENTS = 4096
        const val SEGMENT = 0x18538067L
        const val TRACKS = 0x1654AE6BL
        const val TRACK_ENTRY = 0xAEL
        const val VIDEO = 0xE0L
        const val CLUSTER = 0x1F43B675L
        const val PIXEL_WIDTH = 0xB0L
        const val PIXEL_HEIGHT = 0xBAL
        const val DISPLAY_WIDTH = 0x54B0L
        const val DISPLAY_HEIGHT = 0x54BAL
        val SIZE_IDS = setOf(PIXEL_WIDTH, PIXEL_HEIGHT, DISPLAY_WIDTH, DISPLAY_HEIGHT)
    }
}

private fun ByteArray.u32(at: Int): Long =
    ((this[at].toLong() and 0xFF) shl 24) or ((this[at + 1].toLong() and 0xFF) shl 16) or
            ((this[at + 2].toLong() and 0xFF) shl 8) or (this[at + 3].toLong() and 0xFF)

private fun ByteArray.u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)
