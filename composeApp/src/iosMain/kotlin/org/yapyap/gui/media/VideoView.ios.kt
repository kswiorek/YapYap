package org.yapyap.gui.media

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Media on this platform is not built yet (docs/history/av/plan.md, mobile media): the view stays empty. */
@Composable
actual fun VideoView(
    video: Video,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier,
    cropped: Boolean
) {
    Box(modifier)
}
