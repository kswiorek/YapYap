package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow

/** The system's own small window over other apps, into which the app shrinks when the user leaves it. */
interface PictureInPicture {
    /** The app is drawn in that window now. */
    val active: StateFlow<Boolean>

    /**
     * From now on leaving the app shows [picture] in the window; null when there is nothing to show, which also ends a
     * window that is open. Each offer replaces the one before.
     */
    fun offer(picture: OfferedPicture?)
}

/** What the system's window needs to know of the video in it, and what its buttons do. Called on the main thread. */
class OfferedPicture(
    /** Width over height. */
    val shape: Float,
    /** Which of mute and unmute its button offers. */
    val muted: Boolean,
    val onMute: () -> Unit,
    val onLeave: () -> Unit,
    /** The user went back from the window to the app. */
    val onExpand: () -> Unit,
    /** The user closed the window; the app is off screen then. */
    val onClose: () -> Unit,
)

/** Null where the system has no such window for the app (the desktop). */
val LocalPictureInPicture = staticCompositionLocalOf<PictureInPicture?> { null }

/** Whether the app is drawn in the system's small window now. */
@Composable
fun pictureInPictureActive(): Boolean = LocalPictureInPicture.current?.active?.collectAsState()?.value == true
