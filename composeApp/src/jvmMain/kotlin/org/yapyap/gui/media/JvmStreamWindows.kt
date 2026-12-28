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
import androidx.compose.ui.input.pointer.PointerIcon
import org.yapyap.gui.platform.keepScreenAwake
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.platform.windowFullScreen
import java.awt.Dimension
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.JFrame
import javax.swing.WindowConstants

/**
 * Stream windows on the desktop: a [JFrame] with native decorations holding a [ComposePanel]. The same frame serves
 * X11 and Wayland, so the main window's host does not matter. Composition runs on the AWT event thread, so the frame
 * is created and disposed there.
 */
class JvmStreamWindows(
    /** The app's window; a stream opens on its screen. */
    private val app: Window,
    /** The screen fullscreen opens on in place of the app's ([screenKey]), while that screen is there. */
    private val savedScreen: () -> String?,
    private val onScreen: (String) -> Unit,
) : StreamWindows {
    @Composable
    @OptIn(ExperimentalComposeUiApi::class)
    override fun StreamWindow(
        title: String,
        startFullscreen: Boolean,
        onCloseRequest: () -> Unit,
        content: @Composable (StreamWindowControls) -> Unit,
    ) {
        val latestClose by rememberUpdatedState(onCloseRequest)
        val latestContent by rememberUpdatedState(content)
        val frame = remember { JFrame() }
        val fullscreenOn = remember { mutableStateOf<GraphicsDevice?>(null) }
        DisposableEffect(Unit) {
            val fullScreen = windowFullScreen(frame) { fullscreenOn.value = it }
            fun toggleFullscreen() =
                if (fullscreenOn.value == null) fullScreen.enter(frame.graphicsConfiguration.device) else fullScreen.leave()

            fun firstScreen(): GraphicsDevice =
                screens().firstOrNull { screenKey(it) == savedScreen() }
                    ?: app.graphicsConfiguration.device

            fun nextScreen(): GraphicsDevice? {
                val screens = screens()
                val current = fullscreenOn.value ?: return null
                return screens[(screens.indexOf(current) + 1) % screens.size].takeIf { it != current }
            }

            fun moveToNextScreen() {
                val next = nextScreen() ?: return
                fullScreen.enter(next)
                onScreen(screenKey(next))
            }
            frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
            frame.minimumSize = Dimension(MIN_WIDTH, MIN_HEIGHT)
            loadAppIcon()?.let { frame.iconImage = it }
            frame.addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) = latestClose()

                // Not before: a window manager ignores the wish of a window it does not show yet.
                override fun windowOpened(e: WindowEvent) {
                    if (startFullscreen) fullScreen.enter(firstScreen())
                }
            })
            val panel = ComposePanel()
            // Leaving fullscreen may give the frame a new native window, and the video goes on in it.
            panel.isDisposeOnRemove = false
            panel.preferredSize = Dimension(WIDTH, HEIGHT)
            panel.setContent {
                val on = fullscreenOn.value
                latestContent(
                    StreamWindowControls(
                        fullscreen = on != null,
                        toggleFullscreen = ::toggleFullscreen,
                        toOtherScreen = if (fullScreen.choosesScreen && nextScreen() != null) ::moveToNextScreen else null,
                        hiddenPointer = hiddenPointer,
                    ),
                )
            }
            frame.contentPane.add(panel)
            frame.pack()
            frame.setLocationRelativeTo(app)
            frame.isVisible = true
            onDispose {
                fullScreen.close()
                panel.dispose()
                frame.dispose()
            }
        }
        LaunchedEffect(title) { frame.title = title }
        val watching = fullscreenOn.value != null
        LaunchedEffect(watching) { if (watching) keepScreenAwake() }
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val MIN_WIDTH = 480
        const val MIN_HEIGHT = 270

        val hiddenPointer: PointerIcon by lazy {
            val clear = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
            PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(clear, Point(0, 0), "hidden"))
        }

        fun screens(): List<GraphicsDevice> = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.toList()

        /** Names a screen across restarts: its id, which some systems leave empty, and where it stands. */
        fun screenKey(device: GraphicsDevice): String {
            val bounds = device.defaultConfiguration.bounds
            return "${device.iDstring.trim()}@${bounds.x},${bounds.y} ${bounds.width}x${bounds.height}"
        }
    }
}
