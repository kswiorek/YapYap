package org.yapyap.gui.media

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.nio.ByteBuffer

/** Frames come as BGRA, while a bitmap's bytes are RGBA: drawing swaps the two, on the GPU. */
private val swapRedAndBlue = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            0f, 0f, 1f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            1f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)

internal actual fun videoPixels(): VideoPixels = BitmapVideoPixels()

/** Two bitmaps in turn: one is written while the renderer may still read the other. */
private class BitmapVideoPixels : VideoPixels {
    private var pixels = ByteArray(0)
    private var bitmaps = emptyList<Bitmap>()
    private var next = 0

    override val filter: ColorFilter? = swapRedAndBlue

    override fun picture(width: Int, height: Int, read: (ByteArray) -> Unit): ImageBitmap {
        if (bitmaps.firstOrNull()?.let { it.width == width && it.height == height } != true) {
            pixels = ByteArray(width * height * 4)
            bitmaps = List(2) { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
        }
        read(pixels)
        val bitmap = bitmaps[next]
        next = 1 - next
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
        return bitmap.asImageBitmap()
    }

    /** Its bitmap is written again. */
    override fun release(picture: ImageBitmap) = Unit
}
