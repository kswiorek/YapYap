package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.dp
import org.yapyap.gui.media.LocalStreamWindows
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Turn
import org.yapyap.gui.media.Video
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.state.StreamWindowStart
import org.yapyap.gui.theme.YapTheme

/**
 * The screens popped out of the call view, one OS window each. A window's content is its own composition, so it
 * brings the app theme from [appearance]. Closing the window, or Esc outside fullscreen, brings the screen back into the
 * call. Leaving fullscreen goes back to where the user entered it: the window, or the call.
 */
@Composable
internal fun PoppedOutStreams(calls: ShellCalls, appearance: AppearancePrefs) {
    val windows = LocalStreamWindows.current ?: return
    val screens = calls.screens ?: return
    calls.poppedOut.forEach { (stream, start) ->
        key(stream) {
            val settings = streamActions(stream.account, calls.people, screens)
            val bringBack = { calls.controller.bringBack(stream) }
            val fromCall = start == StreamWindowStart.Fullscreen
            windows.StreamWindow(
                title = settings.title,
                startFullscreen = fromCall,
                onCloseRequest = bringBack,
            ) { window ->
                val toggle = if (window.fullscreen && fromCall) bringBack else window.toggleFullscreen
                YapTheme(appearance) {
                    StreamWindowContent(
                        video = videoFor(stream, calls.current, calls.people.localId),
                        show = calls.videos.show,
                        turn = calls.videos.turnOf(stream),
                        settings = settings,
                        buttons = StreamBarButtons(
                            onTurn = { clockwise -> calls.videos.onTurn(stream, clockwise) },
                            onOtherScreen = window.toOtherScreen,
                            onToggleFullscreen = toggle,
                            fullscreen = window.fullscreen,
                        ),
                        hiddenPointer = window.hiddenPointer,
                        onClose = if (window.fullscreen) toggle else bringBack,
                        microphone = calls.current?.self?.let { self ->
                            { MuteControl(self, calls.controller::toggleMute, MICROPHONE) }
                        },
                    )
                }
            }
        }
    }
}

private val MICROPHONE = 32.dp

/**
 * A screen in a window of its own: the video whole on black, and over it a [StreamBar] while the pointer moves; both the bar
 * and the pointer then go. F11 and a double-click on the video change fullscreen too, and the scroll wheel zooms.
 */
@Composable
internal fun StreamWindowContent(
    video: Video?,
    show: ShowVideo,
    turn: Turn,
    settings: StreamActions,
    buttons: StreamBarButtons,
    hiddenPointer: PointerIcon,
    /** Esc: out of fullscreen, or back into the call. */
    onClose: () -> Unit,
    microphone: (@Composable () -> Unit)?,
) {
    val focus = remember { FocusRequester() }
    val controls = rememberPointerControls()
    LaunchedEffect(Unit) {
        focus.requestFocus()
        controls.wake()
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .then(controls.watch())
            .pointerHoverIcon(if (controls.shown) PointerIcon.Default else hiddenPointer)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> true.also { onClose() }
                    Key.F11 -> true.also { buttons.onToggleFullscreen() }
                    // Tab reaches the buttons without a pointer.
                    else -> false.also { controls.wake() }
                }
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        ZoomableVideo(
            video,
            show,
            mirrored = false,
            Modifier.fillMaxSize(),
            turn = turn,
            onDoubleTap = buttons.onToggleFullscreen,
        )
        StreamBar(settings, buttons, controls, Modifier.align(Alignment.BottomCenter), microphone)
    }
}
