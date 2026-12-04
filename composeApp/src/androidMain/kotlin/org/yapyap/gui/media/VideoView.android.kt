package org.yapyap.gui.media

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.ktor.client.webrtc.*

/** Media on this platform is not built yet (docs/av/plan.md, mobile media): the view stays empty. */
@Composable
actual fun VideoView(
    track: WebRtcMedia.VideoTrack,
    changeSinks: SinkChanges,
    mirrored: Boolean,
    modifier: Modifier,
    cropped: Boolean
) {
    Box(modifier)
}
