package org.yapyap.gui.media

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

internal actual fun videoPixels(): VideoPixels = SkiaVideoPixels()

/**
 * Skia copies the bytes into each picture and draws BGRA as it is. The copy is native memory: the garbage collector sees
 * only its small handle and would leave gigabytes of old frames lying around, so each is closed when released.
 */
private class SkiaVideoPixels : VideoPixels {
    private var pixels = ByteArray(0)

    override val filter: ColorFilter? = null

    override fun picture(width: Int, height: Int, read: (ByteArray) -> Unit): ImageBitmap {
        if (pixels.size != width * height * 4) pixels = ByteArray(width * height * 4)
        read(pixels)
        val bitmap = Bitmap()
        bitmap.installPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, width * 4)
        // Drawing a bitmap that may still change would copy it each time.
        return bitmap.setImmutable().asComposeImageBitmap()
    }

    /** What was drawn holds its own reference to the pixels. */
    override fun release(picture: ImageBitmap) = picture.asSkiaBitmap().close()
}
