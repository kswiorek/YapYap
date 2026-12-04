package org.yapyap.gui.media

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Frames arrive on the media stack's decode thread. One is converted only once the last one was drawn, into a
 * buffer kept across frames (Skia copies it into the image), so a view that falls behind skips frames instead of
 * converting them.
 */
@Composable
actual fun VideoView(
    video: Video,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier,
    cropped: Boolean
) {
    val latest = remember(video) { MutableStateFlow<ImageBitmap?>(null) }
    val undrawn = remember(video) { AtomicBoolean(false) }
    DisposableEffect(video) {
        var pixels = ByteArray(0)
        val shown = show(video) { frame ->
            if (undrawn.get()) return@show
            val width = frame.width
            val height = frame.height
            if (pixels.size != width * height * 4) pixels = ByteArray(width * height * 4)
            frame.writeBgra(pixels)
            undrawn.set(true)
            latest.value = Image.makeRaster(
                ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                pixels,
                width * 4,
            ).toComposeImageBitmap()
        }
        onDispose { shown?.close() }
    }
    val image by latest.collectAsState()
    image?.let {
        Image(
            it,
            contentDescription = null,
            contentScale = if (cropped) ContentScale.Crop else ContentScale.Fit,
            modifier = modifier
                .graphicsLayer { if (mirrored) scaleX = -1f }
                .drawWithContent {
                    drawContent()
                    undrawn.set(false)
                },
        )
    }
}
