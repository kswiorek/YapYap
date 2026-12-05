package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import org.yapyap.gui.platform.loadAppIcon
import java.awt.Dimension
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame
import javax.swing.WindowConstants

/**
 * Stream windows on the desktop: a [JFrame] with native decorations holding a [ComposePanel]. The same frame serves
 * X11 and Wayland, so the main window's host does not matter. Composition runs on the AWT event thread, so the frame
 * is created and disposed there.
 */
class JvmStreamWindows : StreamWindows {
    @Composable
    @OptIn(ExperimentalComposeUiApi::class)
    override fun StreamWindow(
        title: String,
        onCloseRequest: () -> Unit,
        content: @Composable (fullscreen: Boolean, toggleFullscreen: () -> Unit) -> Unit,
    ) {
        val latestClose by rememberUpdatedState(onCloseRequest)
        val latestContent by rememberUpdatedState(content)
        val frame = remember { JFrame() }
        val fullscreen = remember { mutableStateOf(false) }
        DisposableEffect(Unit) {
            fun toggleFullscreen() {
                fullscreen.value = !fullscreen.value
                applyFullscreen(frame, fullscreen.value)
            }
            frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
            frame.minimumSize = Dimension(MIN_WIDTH, MIN_HEIGHT)
            frame.setSize(WIDTH, HEIGHT)
            loadAppIcon()?.let { frame.iconImage = it }
            frame.addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) = latestClose()
            })
            val panel = ComposePanel()
            panel.setContent { latestContent(fullscreen.value, ::toggleFullscreen) }
            frame.contentPane.add(panel)
            frame.setLocationRelativeTo(null)
            frame.isVisible = true
            onDispose {
                if (fullscreen.value) applyFullscreen(frame, false)
                panel.dispose()
                frame.dispose()
            }
        }
        LaunchedEffect(title) { frame.title = title }
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val MIN_WIDTH = 480
        const val MIN_HEIGHT = 270
    }
}

/** Exclusive fullscreen where the display supports it, else the window maximized over its screen. */
private fun applyFullscreen(frame: JFrame, on: Boolean) {
    val device = frame.graphicsConfiguration.device
    if (device.isFullScreenSupported) {
        device.fullScreenWindow = if (on) frame else null
    } else {
        frame.extendedState = if (on) Frame.MAXIMIZED_BOTH else Frame.NORMAL
    }
}
