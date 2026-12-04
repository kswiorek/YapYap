package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.yapyap.media.Media
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSubscription
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId

/** A camera or screen to show: one of our sources, or a stream we receive. */
sealed interface Video {
    data class Local(val source: LocalSourceId) : Video

    data class Remote(val stream: RemoteStreamId) : Video
}

/** Starts a video's frames going to a callback, until the subscription closes: `Media.showVideo`. */
typealias ShowVideo = (Video, (VideoFrame) -> Unit) -> VideoSubscription?

/** [ShowVideo] over [Media]. */
fun Media.show(video: Video, frames: (VideoFrame) -> Unit): VideoSubscription? = when (video) {
    is Video.Local -> showVideo(video.source, frames)
    is Video.Remote -> showVideo(video.stream, frames)
}

/**
 * Shows [video]'s frames (docs/av/design.md §8.5), [cropped] to fill the view (a camera) or fitted whole inside it
 * (a screen, whose edges matter), keeping their shape; [mirrored] flips them, as a self-view should. Draws nothing
 * until the first frame (or ever, for a video that is gone), and stops the frames when it leaves composition.
 */
@Composable
expect fun VideoView(
    video: Video,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier = Modifier,
    cropped: Boolean = true,
)
