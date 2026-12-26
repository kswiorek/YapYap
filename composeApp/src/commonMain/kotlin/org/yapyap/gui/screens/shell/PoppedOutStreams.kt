package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import org.yapyap.gui.media.StreamWindows
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.theme.YapTheme

/**
 * The screens popped out of the call view, one OS window each. A window's content is its own composition, so it
 * brings the app theme from [appearance] and draws [fullView]. Closing the window, or Esc outside fullscreen, brings the
 * screen back into the call through [onBringBack].
 */
@Composable
fun PoppedOutStreams(
    windows: StreamWindows,
    keys: Set<CallVideoKey>,
    appearance: AppearancePrefs,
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
                YapTheme(appearance) {
                    fullView(stream, fullscreen, toggleFullscreen) {
                        if (fullscreen) toggleFullscreen() else onBringBack(stream)
                    }
                }
            }
        }
    }
}
