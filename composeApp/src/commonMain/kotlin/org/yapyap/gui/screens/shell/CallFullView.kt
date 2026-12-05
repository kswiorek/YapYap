package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Compress
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.ExternalLinkAlt
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.SourceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_share_waiting
import yapyap.composeapp.generated.resources.call_stream_volume
import yapyap.composeapp.generated.resources.call_video_close
import yapyap.composeapp.generated.resources.call_video_exit_fullscreen
import yapyap.composeapp.generated.resources.call_video_fullscreen
import yapyap.composeapp.generated.resources.call_video_pop_out

/**
 * A video over the whole window: the video fit in the middle, and a top bar with the LIVE badge (for a screen), the
 * title, the stream volume, the stop and pop-out buttons when given, and a close button. Esc closes it too.
 *
 * With [overlay] it sits on the lightbox's scrim, over the window. Without it, it fills its parent on plain black, so
 * the same content can stand in a window of its own.
 */
@Composable
fun CallFullView(
    key: CallVideoKey,
    title: String,
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    /** The stream volume the slider shows and saves; null hides the slider. */
    streamVolume: Double?,
    onStreamVolume: (Double) -> Unit,
    onStopWatching: (() -> Unit)?,
    onPopOut: (() -> Unit)?,
    onClose: () -> Unit,
    /** Whether the view fills a fullscreen window; the toggle button shows the matching icon. */
    fullscreen: Boolean = false,
    /** Toggles fullscreen by the button, F11 and a double-click on the video; null hides the button. */
    onToggleFullscreen: (() -> Unit)? = null,
    overlay: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        modifier
            .fillMaxSize()
            .background(if (overlay) colors.scrimStrong else Color.Black)
            .onPreviewKeyEvent { event ->
                when {
                    event.key == Key.Escape -> true.also { onClose() }
                    event.key == Key.F11 && onToggleFullscreen != null && event.type == KeyEventType.KeyDown ->
                        true.also { onToggleFullscreen() }
                    else -> false
                }
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        Box(
            Modifier.fillMaxSize().padding(start = 24.dp, top = 80.dp, end = 24.dp, bottom = 24.dp)
                .pointerInput(onToggleFullscreen) {
                    detectTapGestures(onDoubleTap = { onToggleFullscreen?.invoke() })
                },
            contentAlignment = Alignment.Center,
        ) {
            if (video != null) {
                VideoView(video, show, mirrored, Modifier.fillMaxSize(), cropped = false)
            } else {
                BasicText(
                    stringResource(Res.string.call_share_waiting),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                )
            }
        }
        Row(
            Modifier.align(Alignment.TopStart).fillMaxWidth().padding(16.dp)
                .clip(RoundedCornerShape(YapRadius.md)).background(colors.scrim)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (key.kind == SourceKind.SCREEN) LiveBadge()
            BasicText(
                title,
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            streamVolume?.let { volume ->
                Box(Modifier.width(200.dp)) {
                    VolumeSlider(stringResource(Res.string.call_stream_volume), volume, onStreamVolume)
                }
                Spacer(Modifier.width(12.dp))
            }
            onStopWatching?.let { stop ->
                YapButton(
                    stringResource(Res.string.call_share_stop_watching),
                    stop,
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                    icon = FontAwesomeIcons.Solid.EyeSlash,
                )
                Spacer(Modifier.width(8.dp))
            }
            onPopOut?.let { popOut ->
                YapButton(
                    stringResource(Res.string.call_video_pop_out),
                    popOut,
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                    icon = FontAwesomeIcons.Solid.ExternalLinkAlt,
                )
                Spacer(Modifier.width(8.dp))
            }
            onToggleFullscreen?.let { toggle ->
                YapIconButton(
                    if (fullscreen) FontAwesomeIcons.Solid.Compress else FontAwesomeIcons.Solid.Expand,
                    stringResource(
                        if (fullscreen) Res.string.call_video_exit_fullscreen else Res.string.call_video_fullscreen,
                    ),
                    toggle,
                    size = 20.dp,
                    tint = colors.textStrong,
                )
                Spacer(Modifier.width(8.dp))
            }
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.call_video_close),
                onClose,
                size = 20.dp,
                tint = colors.textStrong,
            )
        }
    }
}
