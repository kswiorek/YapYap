package org.yapyap.gui.media

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

/**
 * Two bitmaps in turn: one is written while the renderer may still read the other. A frame is converted only once the
 * last one was drawn, so a view that falls behind skips frames instead of converting them.
 */
private class Frames {
    private var pixels = ByteArray(0)
    private var bitmaps = emptyList<Bitmap>()
    private var next = 0

    fun write(width: Int, height: Int, read: (ByteArray) -> Unit): ImageBitmap {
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
}

/** Frames arrive on the media stack's decode or camera thread. */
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
        val frames = Frames()
        val shown = show(video) { frame ->
            if (undrawn.get()) return@show
            val image = frames.write(frame.width, frame.height, frame::writeBgra)
            undrawn.set(true)
            latest.value = image
        }
        onDispose { shown?.close() }
    }
    val image by latest.collectAsState()
    image?.let { frame ->
        // The draw reads the frame, so each new one runs it again and lets the next one in.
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
                            colorFilter = swapRedAndBlue,
                        )
                    }
                }
                undrawn.set(false)
            },
        )
    }
}
