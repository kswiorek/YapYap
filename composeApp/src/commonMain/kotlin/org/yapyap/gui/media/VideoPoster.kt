package org.yapyap.gui.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Play
import io.github.kdroidfilter.composemediaplayer.InitialPlayerState
import io.github.kdroidfilter.composemediaplayer.VideoPlayerSurface
import io.github.kdroidfilter.composemediaplayer.createVideoPlayerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.orchestrator.file.FileSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The shape a video takes until its first frame is known. */
const val DEFAULT_VIDEO_ASPECT = 16f / 9f

/** Posters kept in memory, newest last; a few hundred KB each at inline size. Never written to disk. */
private const val POSTER_CACHE_SIZE = 32

/** How often the capture looks for a drawn frame, and how long it waits for one. */
private val FRAME_POLL = 40.milliseconds
private val FRAME_WAIT = 3.seconds

/**
 * First frames of videos, captured once per process. Only touched from composition and effects,
 * which run on the UI thread. Kept in memory only: a poster file of a private video would outlive
 * `deleteFile` (docs/modules/gui/11-files-and-embeds.md §2 rejects thumbnail files for that reason).
 */
private val posters = mutableStateMapOf<FileSource, ImageBitmap>()

/** Shapes read from the container header, the one source that never reports a stale 16:9. */
private val shapes = mutableStateMapOf<FileSource, VideoShape>()

/** One capture at a time: each one opens a native player, and a history can hold many videos. */
private val captureLock = Mutex()

private fun keepPoster(source: FileSource, poster: ImageBitmap) {
    posters.remove(source)
    posters[source] = poster
    while (posters.size > POSTER_CACHE_SIZE) posters.remove(posters.keys.first())
}

private fun keepShape(source: FileSource, shape: VideoShape) {
    shapes.remove(source)
    shapes[source] = shape
    while (shapes.size > POSTER_CACHE_SIZE) shapes.remove(shapes.keys.first())
}

/** The video's header shape; null until read, or when the header could not be read. */
fun videoShape(source: FileSource): VideoShape? = shapes[source]

/** The video's shape as shown, from its header, else from its poster; null until either is known. */
fun videoAspect(source: FileSource): Float? =
    shapes[source]?.displayAspect ?: posters[source]?.let { it.width.toFloat() / it.height }

/** Reads [source]'s header shape once, so the poster and player boxes take it. */
@Composable
fun RememberVideoShape(source: FileSource) {
    LaunchedEffect(source) {
        if (source !in shapes) readVideoShape(source)?.let { keepShape(source, it) }
    }
}

/**
 * A video before it plays: its first frame with a play button, at the video's own shape. The
 * first time a video is shown, a muted player opens it, its first drawn frame is snapshotted, and
 * the player is released, since even a paused player copies a frame on every tick. [onError] fires
 * if the player cannot open it; a video that draws nothing in time keeps a black poster.
 * [fallbackAspect] is the shape the message gave, used until the header is read.
 */
@Composable
fun VideoPoster(
    source: FileSource,
    contentDescription: String,
    onPlay: () -> Unit,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackAspect: Float? = null,
) {
    RememberVideoShape(source)
    val poster = posters[source]
    val aspect = videoAspect(source) ?: fallbackAspect ?: DEFAULT_VIDEO_ASPECT
    Box(
        modifier
            .aspectRatio(aspect, matchHeightConstraintsFirst = true)
            .background(Color.Black)
            .clickable(onClick = onPlay),
        contentAlignment = Alignment.Center,
    ) {
        if (poster != null) {
            Image(poster, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        } else {
            FirstFrameCapture(source, onCaptured = { keepPoster(source, it) }, onError = onError)
        }
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(FontAwesomeIcons.Solid.Play, contentDescription, Modifier.size(22.dp), Color.White)
        }
    }
}

/**
 * Opens [source] muted and playing (opened paused, the desktop backend never hands over a frame),
 * draws it through a graphics layer, and hands the layer's image to [onCaptured] as soon as it
 * holds a frame. The player leaves with this composable.
 */
/** The surface draws nothing until a frame arrives; any frame, black ones included, is opaque. */
private fun ImageBitmap.holdsFrame(): Boolean =
    width > 0 && height > 0 && toPixelMap(width / 2, height / 2, 1, 1)[0, 0].alpha > 0f

@Composable
private fun FirstFrameCapture(source: FileSource, onCaptured: (ImageBitmap) -> Unit, onError: () -> Unit) {
    val state = remember(source) { createVideoPlayerState() }
    DisposableEffect(state) { onDispose { state.dispose() } }
    val layer = rememberGraphicsLayer()
    val currentOnCaptured by rememberUpdatedState(onCaptured)
    val currentOnError by rememberUpdatedState(onError)
    LaunchedEffect(state) {
        captureLock.withLock {
            state.volume = 0f
            state.openUri(source.location, InitialPlayerState.PLAY)
            // An error is reported by the effect below; this only has to release the lock.
            val frame = withTimeoutOrNull(FRAME_WAIT) {
                var image: ImageBitmap? = null
                while (image == null && state.error == null) {
                    delay(FRAME_POLL)
                    if (state.hasMedia) image = layer.toImageBitmap().takeIf { it.holdsFrame() }
                }
                image
            }
            state.pause()
            frame?.let(currentOnCaptured)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.error }.first { it != null }
        currentOnError()
    }
    // The layer records the upright picture: the surface inside is turned as the header says.
    Box(
        Modifier.fillMaxSize().drawWithContent {
            layer.record { this@drawWithContent.drawContent() }
            drawLayer(layer)
        },
    ) {
        // FillBounds: the surface fills the poster box, which has the header's shape, even while the
        // player still reports its 16:9 default.
        VideoPlayerSurface(
            playerState = state,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.turned(videoShape(source)?.turn ?: Turn.None).fillMaxSize(),
        )
    }
}
