package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * The settings overlay's dialog slot. A pane sits inside scrolling content of unbounded height,
 * where a full-size scrim cannot fill the window: a dialog drawn there lands below the pane's last
 * row. [SettingsDialog] hands the dialog to this slot, which [SettingsModal] draws above the panel.
 */
class SettingsOverlayHost {
    var dialog: (@Composable () -> Unit)? by mutableStateOf(null)
        private set

    fun show(content: @Composable () -> Unit) {
        dialog = content
    }

    fun clear(content: @Composable () -> Unit) {
        if (dialog === content) dialog = null
    }
}

val LocalSettingsOverlay = staticCompositionLocalOf<SettingsOverlayHost> {
    error("No settings overlay provided")
}

/** Draws [content] at settings overlay level for as long as this call stays in composition. */
@Composable
fun SettingsDialog(content: @Composable () -> Unit) {
    val host = LocalSettingsOverlay.current
    val latest by rememberUpdatedState(content)
    DisposableEffect(host) {
        val shown: @Composable () -> Unit = { latest() }
        host.show(shown)
        onDispose { host.clear(shown) }
    }
}
