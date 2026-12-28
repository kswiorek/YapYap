package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.pointer.PointerIcon

/** Shows a stream in an OS window of its own; null where the platform has no windows (mobile), which hides pop-out. */
interface StreamWindows {
    /**
     * An OS window titled [title] while this is in composition, opened over a whole screen when [startFullscreen];
     * [onCloseRequest] when the user closes it. The window's content is its own composition: [content] brings its own
     * theme.
     */
    @Composable
    fun StreamWindow(
        title: String,
        startFullscreen: Boolean,
        onCloseRequest: () -> Unit,
        content: @Composable (StreamWindowControls) -> Unit,
    )
}

/** What a stream's window can do. Fullscreen stays while the user works on another screen, and keeps the screen awake. */
class StreamWindowControls(
    val fullscreen: Boolean,
    val toggleFullscreen: () -> Unit,
    /** Moves the fullscreen window to the next screen, where fullscreen opens from then on; null when it can't. */
    val toOtherScreen: (() -> Unit)?,
    /** An invisible pointer, for while the controls are away. */
    val hiddenPointer: PointerIcon,
)

val LocalStreamWindows = staticCompositionLocalOf<StreamWindows?> { null }
