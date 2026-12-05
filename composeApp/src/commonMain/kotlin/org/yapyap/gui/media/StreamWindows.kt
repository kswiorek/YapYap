package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

/** Shows a stream in an OS window of its own; null where the platform has no windows (mobile), which hides pop-out. */
interface StreamWindows {
    /**
     * An OS window titled [title] while this is in composition; [onCloseRequest] when the user closes it. [content]
     * gets whether the window is fullscreen and a toggle for it. The window's content is its own composition:
     * [content] brings its own theme.
     */
    @Composable
    fun StreamWindow(
        title: String,
        onCloseRequest: () -> Unit,
        content: @Composable (fullscreen: Boolean, toggleFullscreen: () -> Unit) -> Unit,
    )
}

val LocalStreamWindows = staticCompositionLocalOf<StreamWindows?> { null }
