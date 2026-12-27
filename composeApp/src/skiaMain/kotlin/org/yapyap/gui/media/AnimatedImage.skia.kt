package org.yapyap.gui.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.impl.use
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Browsers treat a frame delay this short as "unset" and show it for 100 ms; so do we. */
private const val MIN_FRAME_MS = 20
private const val DEFAULT_FRAME_MS = 100

@Composable
actual fun AnimatedImage(
    source: FileSource,
    contentDescription: String,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier,
) {
    SkiaAnimation(source, { readSource(source) }, contentDescription, contentScale, onError, modifier)
}

/**
 * Plays the image [read] returns, keyed by [key]. Skia decodes it one frame at a time into one
 * working bitmap, so memory stays at one frame whatever the length. A frame that builds on the one
 * before it is drawn over it; anything else lets Skia rebuild what it needs. A frame is freed once
 * the screen shows a later one: its pixels lie outside the heap, so the garbage collector would let
 * them pile up. A single-frame image is simply shown. The first frame's size is kept in
 * [decodedImageSize] under [key].
 */
@Composable
internal fun SkiaAnimation(
    key: Any,
    read: () -> ByteArray?,
    contentDescription: String?,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier,
) {
    var frame by remember(key) { mutableStateOf<ImageBitmap?>(null) }
    val currentOnError by rememberUpdatedState(onError)
    LaunchedEffect(key) {
        val codec = runGuarded {
            withContext(Dispatchers.IO) { read()?.let { Codec.makeFromData(Data.makeFromBytes(it)) } }
        }.getOrNull()
        if (codec == null || codec.frameCount < 1) {
            currentOnError()
            return@LaunchedEffect
        }
        val durations = codec.framesInfo.map { info ->
            if (info.duration < MIN_FRAME_MS) DEFAULT_FRAME_MS else info.duration
        }
        val work = Bitmap().apply { allocPixels(codec.imageInfo) }
        var index = 0
        var previous = -1
        var replaced: ImageBitmap? = null
        while (true) {
            val decoded = runGuarded {
                withContext(Dispatchers.Default) {
                    val required = codec.getFrameInfo(index).requiredFrame
                    if (required != -1 && required == previous) {
                        codec.readPixels(work, index, previous)
                    } else {
                        codec.readPixels(work, index)
                    }
                    // A mutable bitmap is copied into the image, so the next frame cannot draw over this one.
                    Image.makeFromBitmap(work).use { it.toComposeImageBitmap() }
                }
            }.getOrNull()
            if (decoded == null) {
                if (frame == null) currentOnError()
                return@LaunchedEffect
            }
            if (frame == null) keepDecodedImageSize(key, Size(decoded.width.toFloat(), decoded.height.toFloat()))
            val shown = frame
            frame = decoded
            val shownSince = TimeSource.Monotonic.markNow()
            if (codec.frameCount == 1) return@LaunchedEffect
            // The frame that starts here draws the new image, so nothing draws the one before [shown] any more.
            withFrameNanos { }
            replaced?.asSkiaBitmap()?.close()
            replaced = shown
            delay(durations[index].milliseconds - shownSince.elapsedNow())
            previous = index
            index = (index + 1) % codec.frameCount
            if (index == 0) previous = -1
        }
    }
    // The box is laid out before the first frame decodes, so a size the caller reserved holds meanwhile.
    Box(modifier, propagateMinConstraints = true) {
        frame?.let { Image(it, contentDescription, contentScale = contentScale) }
    }
}

private fun readSource(source: FileSource): ByteArray? = when (source) {
    is FileSource.LocalPath -> SystemFileSystem.source(source.path).buffered().use { it.readByteArray() }
    // Content URIs are an Android source; no other platform stores one.
    is FileSource.ContentUri -> null
}
