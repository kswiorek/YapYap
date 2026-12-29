package org.yapyap.gui.media

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import org.yapyap.media.Media
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSubscription
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A camera or screen to show: one of our sources, or a stream we receive. */
sealed interface Video {
    /** Starts this video's frames going to [frames] until the subscription closes: [Media.showVideo]. */
    fun subscribe(media: Media, frames: (VideoFrame) -> Unit): VideoSubscription?

    data class Local(val source: LocalSourceId) : Video {
        override fun subscribe(media: Media, frames: (VideoFrame) -> Unit): VideoSubscription? =
            media.showVideo(source, frames)
    }

    data class Remote(val stream: RemoteStreamId) : Video {
        override fun subscribe(media: Media, frames: (VideoFrame) -> Unit): VideoSubscription? =
            media.showVideo(stream, frames)
    }
}

/** How often a view that is not drawn takes a frame. */
private val UNDRAWN_REFRESH = 1.seconds

/** Starts a video's frames going to a callback, until the subscription closes: `Media.showVideo`. */
typealias ShowVideo = (Video, (VideoFrame) -> Unit) -> VideoSubscription?

/**
 * Shows [video]'s frames (docs/modules/av/design.md §8.5), [cropped] to fill the view (a camera) or fitted whole inside it
 * (a screen, whose edges matter), keeping their shape; [mirrored] flips them, as a self-view should, and [turn] turns them. Draws nothing
 * until the first frame (or ever, for a video that is gone), and stops the frames when it leaves composition.
 */
@Composable
fun VideoView(
    video: Video,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier = Modifier,
    cropped: Boolean = true,
    turn: Turn = Turn.None,
    /** Told the shape (width over height) of the picture, as it is turned, each time it changes. */
    onShape: (Float) -> Unit = {},
) {
    val picture = remember(video) { VideoPicture() }
    DisposableEffect(video) {
        val shown = show(video, picture::offer)
        onDispose { shown?.close() }
    }
    val latest by picture.latest.collectAsState()
    latest?.let { frame ->
        val currentOnShape by rememberUpdatedState(onShape)
        LaunchedEffect(frame.width, frame.height, turn) {
            val shape = frame.width / frame.height.toFloat()
            currentOnShape(if (turn.sideways) 1 / shape else shape)
        }
        // Drawn here rather than by Image, which keeps its picture in a layer of its own: a new frame would redraw only
        // that layer, never this draw, which lets the next frame in, and the view would keep its first frame. The draw
        // reads [ShownFrame], which is another one for each frame, so each new one runs it again.
        Spacer(
            modifier.turned(turn).drawBehind {
                val fit = size.width / frame.width to size.height / frame.height
                val scale = if (cropped) max(fit.first, fit.second) else min(fit.first, fit.second)
                val width = frame.width * scale
                val height = frame.height * scale
                clipRect {
                    scale(scaleX = if (mirrored) -1f else 1f, scaleY = 1f) {
                        picture.draw { image ->
                            drawImage(
                                image,
                                dstOffset = IntOffset(
                                    ((size.width - width) / 2).roundToInt(),
                                    ((size.height - height) / 2).roundToInt()
                                ),
                                dstSize = IntSize(width.roundToInt(), height.roundToInt()),
                                colorFilter = picture.filter,
                            )
                        }
                    }
                }
            },
        )
    }
}

/**
 * The frame a view shows. Frames arrive on one of the media stack's threads; one is converted only once the last one was
 * drawn, so a view that falls behind skips frames instead of converting them. A view nobody draws (its window is
 * minimized) still takes one every [UNDRAWN_REFRESH]: a screen that stands still stops sending, and the view would
 * come back with an old picture and nothing to replace it.
 *
 * Each frame's picture is released as soon as the next one is there. Only [draw] hands it out, and no picture is released
 * while it runs, so composition, which may be a frame behind, never holds one.
 */
@OptIn(InternalCoroutinesApi::class)
internal class VideoPicture(private val timeSource: TimeSource = TimeSource.Monotonic) {
    private val pixels = videoPixels()
    private val latestMutable = MutableStateFlow<ShownFrame?>(null)
    private val lock = SynchronizedObject()
    private var image: ImageBitmap? = null

    @Volatile
    private var undrawn = false
    private var taken = timeSource.markNow()
    private var frames = 0L

    /** The frame [draw] draws. */
    val latest: StateFlow<ShownFrame?> = latestMutable.asStateFlow()
    val filter: ColorFilter? = pixels.filter

    fun offer(frame: VideoFrame) {
        if (undrawn && taken.elapsedNow() < UNDRAWN_REFRESH) return
        taken = timeSource.markNow()
        val next = pixels.picture(frame.width, frame.height, frame::writeBgra)
        synchronized(lock) {
            image?.let(pixels::release)
            image = next
            undrawn = true
        }
        latestMutable.value = ShownFrame(++frames, frame.width, frame.height)
    }

    /** Has [onto] draw the newest frame, if there is one, and lets the next one in. */
    fun draw(onto: (ImageBitmap) -> Unit): Unit = synchronized(lock) {
        image?.let(onto)
        undrawn = false
    }
}

/** The [number]th frame a view shows; the number tells two frames of one size apart. */
internal data class ShownFrame(val number: Long, val width: Int, val height: Int)
