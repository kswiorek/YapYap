package org.yapyap.gui.media

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    image?.let { frame ->
        // Drawn here rather than by Image, which keeps its picture in a layer of its own: a new frame would redraw only
        // that layer, never this draw, which lets the next frame in, and the view would keep its first frame. The draw
        // reads the frame, so each new one runs it again.
        Spacer(
            modifier.drawBehind {
                val fit = size.width / frame.width to size.height / frame.height
                val scale = if (cropped) max(fit.first, fit.second) else min(fit.first, fit.second)
                val width = frame.width * scale
                val height = frame.height * scale
                clipRect {
                    scale(scaleX = if (mirrored) -1f else 1f, scaleY = 1f) {
                        drawImage(
                            frame,
                            dstOffset = IntOffset(
                                ((size.width - width) / 2).roundToInt(),
                                ((size.height - height) / 2).roundToInt()
                            ),
                            dstSize = IntSize(width.roundToInt(), height.roundToInt()),
                        )
                    }
                }
                undrawn.set(false)
            },
        )
    }
}
