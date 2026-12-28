package org.yapyap.gui.media

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

internal actual fun videoPixels(): VideoPixels = SkiaVideoPixels()

/** Skia copies the bytes into each picture and draws BGRA as it is. */
private class SkiaVideoPixels : VideoPixels {
    private var pixels = ByteArray(0)

    override val filter: ColorFilter? = null

    override fun picture(width: Int, height: Int, read: (ByteArray) -> Unit): ImageBitmap {
        if (pixels.size != width * height * 4) pixels = ByteArray(width * height * 4)
        read(pixels)
        return Image.makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, width * 4)
            .toComposeImageBitmap()
    }
}
