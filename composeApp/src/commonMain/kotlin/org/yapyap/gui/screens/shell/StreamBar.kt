package org.yapyap.gui.screens.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Compress
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.ExternalLinkAlt
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.TurnButtons
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapFilledIconButton
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.readAsPercent
import org.yapyap.gui.components.rememberDraggedGain
import org.yapyap.gui.components.swallowTaps
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_own_window
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_stream_mute
import yapyap.composeapp.generated.resources.call_stream_unmute
import yapyap.composeapp.generated.resources.call_video_bring_back
import yapyap.composeapp.generated.resources.call_video_exit_fullscreen
import yapyap.composeapp.generated.resources.call_video_fullscreen
import yapyap.composeapp.generated.resources.call_video_other_screen
import yapyap.composeapp.generated.resources.call_video_pop_out
import yapyap.composeapp.generated.resources.call_volume_percent

/** Under this width the bar has no room for the volume's percentage, and under the second none for its slider. */
private val PERCENT_WIDTH = 560.dp
private val SLIDER_WIDTH = 420.dp
private val SLIDER = 96.dp
private val THUMB = 12.dp

/** What the bar's buttons do with the video; null leaves a button out. */
class StreamBarButtons(
    /** Turns it by 90 degrees, clockwise or the other way. */
    val onTurn: (clockwise: Boolean) -> Unit,
    val onPopOut: (() -> Unit)? = null,
    /** Moves a fullscreen video to the next screen. */
    val onOtherScreen: (() -> Unit)? = null,
    val onToggleFullscreen: () -> Unit,
    val fullscreen: Boolean = false,
)

/**
 * The controls of a watched screen, over the lower edge of its video while [controls] show: what it is, its volume and
 * [buttons]. For a pointer; a phone has its own.
 */
@Composable
internal fun StreamBar(
    stream: StreamActions,
    buttons: StreamBarButtons,
    controls: PointerControls,
    modifier: Modifier = Modifier,
    /** The microphone's button, where the call's own are out of sight. */
    microphone: (@Composable () -> Unit)? = null,
) {
    AnimatedVisibility(controls.shown, modifier.fillMaxWidth(), enter = fadeIn(), exit = fadeOut()) {
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        DisposableEffect(hovered) {
            controls.resting = hovered
            onDispose { controls.resting = false }
        }
        BoxWithConstraints(
            Modifier.background(Brush.verticalGradient(listOf(Color.Transparent, yapColors.scrim))).padding(top = 32.dp),
        ) {
            val width = maxWidth
            Row(
                Modifier.fillMaxWidth().hoverable(interaction).swallowTaps()
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LiveBadge()
                    BasicText(
                        stream.title,
                        style = yapType.bodySmMedium.copy(color = Color.White),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(horizontal = 8.dp),
                    )
                    StreamVolume(stream, Color.White, slider = width >= SLIDER_WIDTH, percent = width >= PERCENT_WIDTH)
                }
                microphone?.invoke()
                TurnButtons(buttons.onTurn, size = 16.dp, tint = Color.White)
                stream.onStopWatching?.let {
                    BarButton(FontAwesomeIcons.Solid.EyeSlash, stringResource(Res.string.call_share_stop_watching), it)
                }
                buttons.onPopOut?.let {
                    BarButton(FontAwesomeIcons.Solid.ExternalLinkAlt, stringResource(Res.string.call_video_pop_out), it)
                }
                buttons.onOtherScreen?.let {
                    BarButton(FontAwesomeIcons.Solid.Desktop, stringResource(Res.string.call_video_other_screen), it)
                }
                BarButton(
                    if (buttons.fullscreen) FontAwesomeIcons.Solid.Compress else FontAwesomeIcons.Solid.Expand,
                    stringResource(
                        if (buttons.fullscreen) Res.string.call_video_exit_fullscreen else Res.string.call_video_fullscreen,
                    ),
                    buttons.onToggleFullscreen,
                )
            }
        }
    }
}

@Composable
private fun BarButton(icon: ImageVector, label: String, onClick: () -> Unit) =
    YapIconButton(icon, label, onClick, size = 16.dp, tint = Color.White)

/** The stream's volume on one line: a button that mutes it, and a small slider. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun StreamVolume(stream: StreamActions, tint: Color, slider: Boolean, percent: Boolean) {
    val volume = rememberDraggedGain(stream.volume, stream.maxVolume, stream.onVolume)
    // What unmuting goes back to.
    var audible by remember { mutableDoubleStateOf(1.0) }
    val muted = volume.percent == 0
    YapIconButton(
        if (muted) FontAwesomeIcons.Solid.VolumeMute else FontAwesomeIcons.Solid.VolumeUp,
        stringResource(if (muted) Res.string.call_stream_unmute else Res.string.call_stream_mute),
        {
            if (!muted) audible = stream.volume
            stream.onVolume(if (muted) audible else 0.0)
        },
        size = 16.dp,
        tint = tint,
    )
    if (!slider) return
    Slider(
        value = volume.position.shown,
        onValueChange = volume.position.drag,
        onValueChangeFinished = volume.position.drop,
        thumb = { Box(Modifier.size(THUMB).clip(CircleShape).background(tint)) },
        track = { VolumeTrack(volume.position.shown, tint, SLIDER) },
        modifier = Modifier.width(SLIDER).height(28.dp).readAsPercent(volume.percent),
    )
    if (percent) {
        BasicText(
            stringResource(Res.string.call_volume_percent, volume.percent),
            style = yapType.bodyXsMedium.copy(color = tint),
            modifier = Modifier.padding(start = 4.dp).width(44.dp),
        )
    }
}

@Composable
private fun VolumeTrack(part: Float, tint: Color, width: Dp) {
    // As high as the thumb, so both are centred on the same pixel.
    Box(Modifier.width(width).height(THUMB), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(tint.copy(alpha = 0.3f))) {
            Box(Modifier.fillMaxWidth(part).fillMaxHeight().background(yapColors.brand))
        }
    }
}

/** In the call's place of a screen that shows in a window of its own: its volume, and buttons to bring it back or stop. */
@Composable
internal fun PoppedOutStrip(stream: StreamActions, onBringBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    BoxWithConstraints(modifier) {
        val slider = maxWidth >= SLIDER_WIDTH
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.md)).background(colors.bgRaised)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LiveBadge()
            BasicText(
                stringResource(Res.string.call_share_own_window, stream.title),
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            StreamVolume(stream, colors.textDefault, slider, percent = false)
            YapButton(stringResource(Res.string.call_video_bring_back), onBringBack, compact = true)
            stream.onStopWatching?.let {
                YapFilledIconButton(
                    FontAwesomeIcons.Solid.EyeSlash,
                    stringResource(Res.string.call_share_stop_watching),
                    it,
                )
            }
        }
    }
}
