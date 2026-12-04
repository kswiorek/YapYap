package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.ktor.client.webrtc.*

/**
 * Shows [track]'s frames (docs/av/design.md §8.5), [cropped] to fill the view (a camera) or fitted whole inside
 * it (a screen, whose edges matter), keeping their shape; [mirrored] flips them, as a self-view should. Draws nothing until the first frame, and stops taking frames
 * when it leaves composition. Its sink is added and removed through [changeSinks] (`Media.changeSinks`), never on
 * the GUI thread straight into the native track.
 */
@Composable
expect fun VideoView(
    track: WebRtcMedia.VideoTrack,
    changeSinks: SinkChanges,
    mirrored: Boolean,
    modifier: Modifier = Modifier,
    cropped: Boolean = true,
)

/** Runs a change to a track's sinks in order with its native calls: `Media.changeSinks`. */
typealias SinkChanges = (WebRtcMedia.Track, () -> Unit) -> Unit
