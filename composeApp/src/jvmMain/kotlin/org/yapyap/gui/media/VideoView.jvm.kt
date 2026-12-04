package org.yapyap.gui.media

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.video.VideoBufferConverter
import dev.onvoid.webrtc.media.video.VideoTrackSink
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * A sink on the native track converts each frame to BGRA on libwebrtc's thread and hands the newest one over;
 * composition draws whichever is newest, so a slow frame never queues up behind others.
 */
@Composable
actual fun VideoView(
    track: WebRtcMedia.VideoTrack,
    changeSinks: SinkChanges,
    mirrored: Boolean,
    modifier: Modifier,
    cropped: Boolean
) {
    val latest = remember(track) { MutableStateFlow<ImageBitmap?>(null) }
    DisposableEffect(track) {
        val native = track.getNative()
        val sink = VideoTrackSink { frame ->
            val buffer = frame.buffer
            val width = buffer.width
            val height = buffer.height
            val pixels = ByteArray(width * height * 4)
            // libyuv's ARGB is B, G, R, A in memory: Skia's BGRA_8888.
            VideoBufferConverter.convertFromI420(buffer, pixels, FourCC.ARGB)
            latest.value = Image.makeRaster(
                ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                pixels,
                width * 4,
            ).toComposeImageBitmap()
        }
        changeSinks(track) { native.addSink(sink) }
        onDispose { changeSinks(track) { native.removeSink(sink) } }
    }
    val image by latest.collectAsState()
    image?.let {
        Image(
            it,
            contentDescription = null,
            contentScale = if (cropped) ContentScale.Crop else ContentScale.Fit,
            modifier = modifier.graphicsLayer { if (mirrored) scaleX = -1f },
        )
    }
}
