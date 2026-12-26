package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Compress
import compose.icons.fontawesomeicons.solid.Expand
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapFilledIconButton
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.StreamWindows
import org.yapyap.gui.media.Video
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.theme.YapTheme
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.call.CurrentCall
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_video_exit_fullscreen
import yapyap.composeapp.generated.resources.call_video_fullscreen

/**
 * The screens popped out of the call view, one OS window each. A window's content is its own composition, so it
 * brings the app theme from [appearance]. Closing the window, or Esc outside fullscreen, brings the screen back into the
 * call through [onBringBack].
 */
@Composable
fun PoppedOutStreams(
    windows: StreamWindows,
    keys: Set<CallVideoKey>,
    appearance: AppearancePrefs,
    current: CurrentCall?,
    people: CallPeople,
    screens: CallScreens,
    show: ShowVideo,
    onBringBack: (CallVideoKey) -> Unit,
) {
    keys.forEach { stream ->
        key(stream) {
            val settings = streamActions(stream.account, people, screens)
            windows.StreamWindow(
                title = settings.title,
                onCloseRequest = { onBringBack(stream) },
            ) { fullscreen, toggleFullscreen ->
                YapTheme(appearance) {
                    StreamWindowContent(
                        video = videoFor(stream, current, people.localId),
                        show = show,
                        settings = settings,
                        fullscreen = fullscreen,
                        onToggleFullscreen = toggleFullscreen,
                        onClose = { if (fullscreen) toggleFullscreen() else onBringBack(stream) },
                    )
                }
            }
        }
    }
}

/**
 * A screen in a window of its own: the video whole on black, and under it its settings with the fullscreen button. F11
 * and a double-click on the video change fullscreen too.
 */
@Composable
private fun StreamWindowContent(
    video: Video?,
    show: ShowVideo,
    settings: StreamActions,
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = yapColors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val currentToggle by rememberUpdatedState(onToggleFullscreen)
    Column(
        Modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent { event ->
                when {
                    event.type != KeyEventType.KeyDown -> false
                    event.key == Key.Escape -> true.also { onClose() }
                    event.key == Key.F11 -> true.also { onToggleFullscreen() }
                    else -> false
                }
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        BareVideo(
            video,
            show,
            mirrored = false,
            Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures(onDoubleTap = { currentToggle() }) },
        )
        Row(
            Modifier.fillMaxWidth().background(colors.bgApp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LiveBadge()
            StreamSettings(settings, Modifier.weight(1f))
            YapFilledIconButton(
                if (fullscreen) FontAwesomeIcons.Solid.Compress else FontAwesomeIcons.Solid.Expand,
                stringResource(
                    if (fullscreen) Res.string.call_video_exit_fullscreen else Res.string.call_video_fullscreen,
                ),
                onToggleFullscreen,
            )
        }
    }
}
