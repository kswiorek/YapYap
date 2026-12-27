package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import compose.icons.fontawesomeicons.solid.Signal
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RingOut
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_connected
import yapyap.composeapp.generated.resources.call_connecting
import yapyap.composeapp.generated.resources.call_connection_failed
import yapyap.composeapp.generated.resources.call_leave
import yapyap.composeapp.generated.resources.call_ringing
import yapyap.composeapp.generated.resources.call_start
import yapyap.composeapp.generated.resources.call_unanswered

/**
 * The call this device is in, pinned above the user panel like Discord's "Voice Connected" card: how the
 * connections stand, the room (clicking it opens the room), mute, deafen, a phone's output and hanging up. Its
 * controls take a full touch target on a Compact window.
 */
@Composable
fun CallBar(
    roomTitle: String,
    call: CurrentCall,
    onOpenRoom: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    /** Null hides the camera button (no `video` capability). */
    onCamera: (() -> Unit)?,
    onLeave: () -> Unit,
    /** Shows a button to stop our share while there is one; null without screen sharing. */
    screens: CallScreens?,
    /** Null hides the phone's output control ([AudioOutputControl]); the desktop picks its speaker in settings. */
    outputControl: (@Composable (Dp) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val compact = LocalWidthClass.current == WidthClass.Compact
    val controlSize = if (compact) TOUCH_CONTROL else 34.dp
    val states = call.peers.map { it.connection }
    val ringOut = call.ringOut
    val (status, statusColor) = when {
        ringOut != null -> ringOutLabel(ringOut) to if (ringOut == RingOut.RINGING) colors.positive else colors.warning
        PeerConnectionState.FAILED in states -> Res.string.call_connection_failed to colors.danger
        PeerConnectionState.CONNECTING in states -> Res.string.call_connecting to colors.warning
        else -> Res.string.call_connected to colors.positive
    }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(FontAwesomeIcons.Solid.Signal, null, Modifier.size(14.dp), statusColor)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                BasicText(
                    stringResource(status),
                    style = yapType.bodySmMedium.copy(color = statusColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                RoomLink(roomTitle, onOpenRoom)
            }
            YapIconButton(
                FontAwesomeIcons.Solid.PhoneSlash,
                stringResource(Res.string.call_leave),
                onLeave,
                size = 16.dp,
                tint = colors.danger,
                padding = if (compact) (TOUCH_CONTROL - 16.dp) / 2 else 6.dp,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            MuteControl(call.self, onMute, size = controlSize)
            DeafenControl(call.self, onDeafen, size = controlSize)
            onCamera?.let { CameraControl(call.self, it, size = controlSize) }
            outputControl?.invoke(controlSize)
            screens?.takeIf { SourceKind.SCREEN in call.self.published }?.let {
                ShareControl(call.self, it, size = controlSize)
            }
        }
    }
}

/** The call's room, muted until hovered; clicking opens it. */
@Composable
private fun RoomLink(title: String, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    BasicText(
        title,
        style = yapType.bodyXs.copy(
            color = if (hovered) colors.textDefault else colors.textMuted,
            textDecoration = if (hovered) TextDecoration.Underline else null,
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
    )
}

/** The header's call button: starts the room's call, or joins it when one is live. */
@Composable
fun StartCallButton(onClick: () -> Unit, padding: Dp = 6.dp) {
    YapIconButton(
        FontAwesomeIcons.Solid.Phone,
        stringResource(Res.string.call_start),
        onClick,
        size = 20.dp,
        padding = padding,
    )
}

/** How calling the others goes, in words. */
internal fun ringOutLabel(ringOut: RingOut): StringResource = when (ringOut) {
    RingOut.CONNECTING -> Res.string.call_connecting
    RingOut.RINGING -> Res.string.call_ringing
    RingOut.UNANSWERED -> Res.string.call_unanswered
}
