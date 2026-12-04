package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.ktor.client.webrtc.WebRtcMedia

/**
 * Shows [track]'s frames (docs/av/design.md §8.5), [cropped] to fill the view (a camera) or fitted whole inside
 * it (a screen, whose edges matter), keeping their shape; [mirrored] flips them, as a self-view should. Draws nothing until the first frame, and stops taking frames
 * when it leaves composition.
 */
@Composable
expect fun VideoView(
    track: WebRtcMedia.VideoTrack,
    mirrored: Boolean,
    modifier: Modifier = Modifier,
    cropped: Boolean = true,
)
