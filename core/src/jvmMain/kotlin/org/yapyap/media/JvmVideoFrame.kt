package org.yapyap.media

import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.video.VideoBufferConverter
import java.nio.ByteBuffer
import dev.onvoid.webrtc.media.video.VideoFrame as NativeFrame

/**
 * A frame valid while libwebrtc's sink callback runs; converted only when asked. A phone's camera sends its frames as the
 * sensor lies, with the turn they need noted beside them: this one is upright. [scratch] is the sink's, for a frame
 * that has to be turned.
 */
internal class JvmVideoFrame(private val frame: NativeFrame, private val scratch: PixelScratch) : VideoFrame {
    private val sideways = frame.rotation % 180 != 0

    override val width: Int get() = if (sideways) frame.buffer.height else frame.buffer.width
    override val height: Int get() = if (sideways) frame.buffer.width else frame.buffer.height

    override fun writeBgra(into: ByteArray) {
        if (frame.rotation == 0) {
            convert(into)
            return
        }
        val lying = scratch.ofSize(width * height * 4)
        convert(lying)
        turnPixels(lying, frame.buffer.width, frame.buffer.height, frame.rotation, into)
    }

    // libyuv's ARGB is B, G, R, A in memory.
    private fun convert(into: ByteArray) = VideoBufferConverter.convertFromI420(frame.buffer, into, FourCC.ARGB)
}

/** One sink's buffer, kept from frame to frame. */
internal class PixelScratch {
    private var pixels = ByteArray(0)

    fun ofSize(bytes: Int): ByteArray {
        if (pixels.size != bytes) pixels = ByteArray(bytes)
        return pixels
    }
}

/** Writes [from], a picture of [width] by [height] pixels of 4 bytes, to [into] turned clockwise by [degrees]. */
internal fun turnPixels(from: ByteArray, width: Int, height: Int, degrees: Int, into: ByteArray) {
    val source = ByteBuffer.wrap(from).asIntBuffer()
    val target = ByteBuffer.wrap(into).asIntBuffer()
    // Where the first pixel goes, and how far apart two neighbours in a row, and two in a column, end up.
    val (first, right, down) = when (degrees) {
        0 -> Triple(0, 1, width)
        90 -> Triple(height - 1, height, -1)
        180 -> Triple(width * height - 1, -1, -width)
        270 -> Triple((width - 1) * height, -height, 1)
        else -> throw IllegalArgumentException("A frame is turned by quarters: $degrees")
    }
    var read = 0
    for (row in 0 until height) {
        var write = first + row * down
        repeat(width) {
            target.put(write, source.get(read++))
            write += right
        }
    }
}
