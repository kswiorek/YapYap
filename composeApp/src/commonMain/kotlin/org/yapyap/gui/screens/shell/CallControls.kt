package org.yapyap.gui.screens.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.MicrophoneSlash
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import compose.icons.fontawesomeicons.solid.Video
import compose.icons.fontawesomeicons.solid.VideoSlash
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.envelopes.SourceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_camera_off
import yapyap.composeapp.generated.resources.call_camera_on
import yapyap.composeapp.generated.resources.call_deafen
import yapyap.composeapp.generated.resources.call_deafened
import yapyap.composeapp.generated.resources.call_leave
import yapyap.composeapp.generated.resources.call_microphone_none
import yapyap.composeapp.generated.resources.call_mute
import yapyap.composeapp.generated.resources.call_share_start
import yapyap.composeapp.generated.resources.call_share_stop
import yapyap.composeapp.generated.resources.call_undeafen
import yapyap.composeapp.generated.resources.call_unmute

/** A call control's size on a Compact window: a full touch target. */
internal val TOUCH_CONTROL = 48.dp
private val DEAFENED_MARK = 18.dp

/** How a round call control looks: [Toggled] is a muted mic or deafened headphones. */
enum class CallControlStyle { Neutral, Active, Toggled, Danger, Positive }

/** What the buttons of a call do. */
class CallActions(
    val join: () -> Unit,
    val leave: () -> Unit,
    val mute: () -> Unit,
    val deafen: () -> Unit,
    /** Null hides the camera button (no `video` capability). */
    val camera: (() -> Unit)?,
)

/**
 * A call's buttons in one row: mute, deafen, camera, share and leave. With an [outputControl] (a phone, which picks where
 * the sound goes) that takes deafen's place, deafen is in the tray, and the mute button carries a mark while deafened. On
 * a Compact window they are touch targets that share the width evenly.
 */
@Composable
fun CallControls(
    self: SelfCallState,
    actions: CallActions,
    /** Null hides screen sharing (no `screenShare` capability). */
    screens: CallScreens?,
    /** The phone's output control ([AudioOutputControl]); null on the desktop, which picks its speaker in settings. */
    outputControl: (@Composable (Dp) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val compact = LocalWidthClass.current == WidthClass.Compact
    val size = if (compact) TOUCH_CONTROL else 44.dp
    Row(
        if (compact) modifier.fillMaxWidth() else modifier,
        horizontalArrangement = if (compact) Arrangement.SpaceEvenly else Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            MuteControl(self, actions.mute, size)
            if (outputControl != null && self.deafened) {
                CallBadge(
                    FontAwesomeIcons.Solid.Headphones,
                    stringResource(Res.string.call_deafened),
                    yapColors.danger,
                    Modifier.align(Alignment.BottomEnd),
                    size = DEAFENED_MARK,
                    slashed = true,
                )
            }
        }
        if (outputControl == null) DeafenControl(self, actions.deafen, size)
        actions.camera?.let { CameraControl(self, it, size) }
        outputControl?.invoke(size)
        screens?.let { ShareControl(self, it, size) }
        CallControl(
            FontAwesomeIcons.Solid.PhoneSlash,
            stringResource(Res.string.call_leave),
            actions.leave,
            CallControlStyle.Danger,
            size,
        )
    }
}

/** Nobody hears us: muted, or without a microphone. */
internal fun unheard(self: SelfCallState): Boolean = self.muted || !self.microphone

/** Mutes and unmutes; without a microphone it shows as muted and says that nobody hears us. */
@Composable
fun MuteControl(self: SelfCallState, onMute: () -> Unit, size: Dp) {
    val silent = unheard(self)
    val label = when {
        !self.microphone -> Res.string.call_microphone_none
        self.muted -> Res.string.call_unmute
        else -> Res.string.call_mute
    }
    CallControl(
        if (silent) FontAwesomeIcons.Solid.MicrophoneSlash else FontAwesomeIcons.Solid.Microphone,
        stringResource(label),
        onMute,
        if (silent) CallControlStyle.Toggled else CallControlStyle.Neutral,
        size = size,
    )
}

@Composable
fun CameraControl(self: SelfCallState, onCamera: () -> Unit, size: Dp) {
    val on = SourceKind.CAMERA in self.published
    CallControl(
        if (on) FontAwesomeIcons.Solid.Video else FontAwesomeIcons.Solid.VideoSlash,
        stringResource(if (on) Res.string.call_camera_off else Res.string.call_camera_on),
        onCamera,
        if (on) CallControlStyle.Active else CallControlStyle.Neutral,
        size = size,
    )
}

@Composable
fun DeafenControl(self: SelfCallState, onDeafen: () -> Unit, size: Dp) {
    CallControl(
        FontAwesomeIcons.Solid.Headphones,
        stringResource(if (self.deafened) Res.string.call_undeafen else Res.string.call_deafen),
        onDeafen,
        if (self.deafened) CallControlStyle.Toggled else CallControlStyle.Neutral,
        size = size,
        slashed = self.deafened,
    )
}

/** A round call button that lightens on hover; [style] carries its meaning, so it needs no label. */
@Composable
fun CallControl(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    style: CallControlStyle,
    size: Dp,
    slashed: Boolean = false,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val (background, hoverBackground, tint) = when (style) {
        CallControlStyle.Neutral -> Triple(colors.bgSurfaceHighest, colors.bgAccent, colors.textDefault)
        CallControlStyle.Active -> Triple(colors.textStrong, colors.textSubtle, colors.bgApp)
        CallControlStyle.Toggled -> Triple(
            // Solid, since a button may be over a video.
            colors.danger.copy(alpha = 0.18f).compositeOver(colors.bgRaised),
            colors.danger.copy(alpha = 0.28f).compositeOver(colors.bgRaised),
            colors.danger,
        )

        CallControlStyle.Danger -> Triple(colors.danger, colors.dangerHover, Color.White)
        CallControlStyle.Positive -> Triple(colors.statusOnline, colors.statusOnline.copy(alpha = 0.85f), Color.White)
    }
    val fill by animateColorAsState(if (hovered) hoverBackground else background)
    YapTooltip(description) {
        Box(
            Modifier.size(size).clip(CircleShape).background(fill)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, description, Modifier.size(size * 0.4f).slash(slashed, tint), tint)
        }
    }
}

/** Opens the share dialog, or stops our share. */
@Composable
fun ShareControl(self: SelfCallState, screens: CallScreens, size: Dp) {
    val sharing = SourceKind.SCREEN in self.published
    CallControl(
        FontAwesomeIcons.Solid.Desktop,
        stringResource(if (sharing) Res.string.call_share_stop else Res.string.call_share_start),
        if (sharing) screens.stop else screens.share,
        if (sharing) CallControlStyle.Active else CallControlStyle.Neutral,
        size,
    )
}

/** The green "Join call" pill. */
@Composable
internal fun JoinPill(label: String, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val fill by animateColorAsState(if (hovered) colors.statusOnline.copy(alpha = 0.85f) else colors.statusOnline)
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(fill)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(FontAwesomeIcons.Solid.Phone, null, Modifier.size(14.dp), Color.White)
        Spacer(Modifier.width(8.dp))
        BasicText(label, style = yapType.bodySmMedium.copy(color = Color.White))
    }
}

/** Strikes the content through, top-left to bottom-right, when [on]; Font Awesome has no slashed headphones. */
internal fun Modifier.slash(on: Boolean, color: Color): Modifier =
    if (!on) {
        this
    } else {
        drawWithContent {
            drawContent()
            drawLine(
                color,
                Offset(size.width * 0.05f, size.height * 0.05f),
                Offset(size.width * 0.95f, size.height * 0.95f),
                strokeWidth = size.minDimension * 0.14f,
                cap = StrokeCap.Round,
            )
        }
    }

