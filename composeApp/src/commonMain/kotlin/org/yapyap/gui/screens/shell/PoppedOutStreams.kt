package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import org.yapyap.gui.media.StreamWindows
import org.yapyap.gui.prefs.ThemeMode
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.theme.YapTheme
import org.yapyap.gui.theme.resolveDarkTheme

/**
 * The screens popped out of the call view, one OS window each. A window's content is its own composition, so it
 * brings the app theme from [theme] and draws [fullView]. Closing the window, or Esc outside fullscreen, brings the
 * screen back into the call through [onBringBack].
 */
@Composable
fun PoppedOutStreams(
    windows: StreamWindows,
    keys: Set<CallVideoKey>,
    theme: ThemeMode,
    title: @Composable (CallVideoKey) -> String,
    onBringBack: (CallVideoKey) -> Unit,
    fullView: @Composable (key: CallVideoKey, fullscreen: Boolean, onToggleFullscreen: () -> Unit, onClose: () -> Unit) -> Unit,
) {
    keys.forEach { stream ->
        key(stream) {
            windows.StreamWindow(
                title = title(stream),
                onCloseRequest = { onBringBack(stream) },
            ) { fullscreen, toggleFullscreen ->
                YapTheme(darkTheme = resolveDarkTheme(theme)) {
                    fullView(stream, fullscreen, toggleFullscreen) {
                        if (fullscreen) toggleFullscreen() else onBringBack(stream)
                    }
                }
            }
        }
    }
}
