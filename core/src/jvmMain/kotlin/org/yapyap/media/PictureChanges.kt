package org.yapyap.media

import dev.onvoid.webrtc.media.video.I420Buffer
import java.nio.ByteBuffer
import java.util.zip.CRC32C

/**
 * Tells whether a frame shows another picture than the one before it. The desktop's capturer hands over a screen that
 * stands still again and again, the same to the last pixel, so its planes' checksums tell; no frame is kept or copied.
 */
internal class PictureChanges {
    private var last = emptyList<Long>()

    fun changed(picture: I420Buffer): Boolean {
        val (width, height) = picture.width to picture.height
        val (chromaWidth, chromaHeight) = (width + 1) / 2 to (height + 1) / 2
        val now = listOf(
            width.toLong(),
            height.toLong(),
            checksum(picture.dataY, picture.strideY, width, height),
            checksum(picture.dataU, picture.strideU, chromaWidth, chromaHeight),
            checksum(picture.dataV, picture.strideV, chromaWidth, chromaHeight),
        )
        return (now != last).also { last = now }
    }

    /** Of the picture's own bytes: a row may be padded with whatever was there. */
    private fun checksum(plane: ByteBuffer, stride: Int, width: Int, height: Int): Long {
        val bytes = plane.duplicate()
        val sum = CRC32C()
        val (runs, length) = if (stride == width) 1 to width * height else height to width
        for (run in 0 until runs) {
            bytes.limit(run * stride + length).position(run * stride)
            sum.update(bytes)
        }
        return sum.value
    }
}
