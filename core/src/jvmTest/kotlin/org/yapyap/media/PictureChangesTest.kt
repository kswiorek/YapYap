package org.yapyap.media

import dev.onvoid.webrtc.media.video.I420Buffer
import dev.onvoid.webrtc.media.video.VideoFrameBuffer
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class PictureChangesTest {

    /** A picture of 3 by 3 pixels in rows of [stride] bytes, what is past a row's pixels filled with [padding]. */
    private class Picture(private val stride: Int, private val padding: Byte = 0) : I420Buffer {
        private val planes = listOf(3, 2, 2).map { side ->
            ByteBuffer.allocateDirect(stride * side).also { plane ->
                for (at in 0 until plane.capacity()) plane.put(at, if (at % stride < side) 7 else padding)
            }
        }

        fun with(plane: Int, at: Int): Picture = apply { planes[plane].put(at, 8) }

        override fun getDataY(): ByteBuffer = planes[0]
        override fun getDataU(): ByteBuffer = planes[1]
        override fun getDataV(): ByteBuffer = planes[2]
        override fun getStrideY(): Int = stride
        override fun getStrideU(): Int = stride
        override fun getStrideV(): Int = stride
        override fun getWidth(): Int = 3
        override fun getHeight(): Int = 3
        override fun toI420(): I420Buffer = this
        override fun cropAndScale(x: Int, y: Int, width: Int, height: Int, toWidth: Int, toHeight: Int): VideoFrameBuffer =
            error("not used")

        override fun retain() = Unit
        override fun release() = Unit
    }

    @Test
    fun changed_onePixelOfAnyPlane_isAnotherPicture() {
        val changes = PictureChanges()
        val stride = 8
        val pictures = listOf(
            Picture(stride),
            Picture(stride),
            Picture(stride).with(plane = 0, at = 2 * stride + 2),
            Picture(stride).with(plane = 0, at = 2 * stride + 2),
            Picture(stride).with(plane = 1, at = stride + 1),
            Picture(stride).with(plane = 2, at = 0),
        )

        assertEquals(listOf(true, false, true, false, true, true), pictures.map(changes::changed))
    }

    @Test
    fun changed_onlyThePaddingDiffers_isTheSamePicture() {
        val changes = PictureChanges()

        assertEquals(listOf(true, false), listOf(Picture(8, padding = 1), Picture(8, padding = 2)).map(changes::changed))
    }
}
