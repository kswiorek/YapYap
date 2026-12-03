package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.MicrophoneSlash
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_accept
import yapyap.composeapp.generated.resources.call_calling
import yapyap.composeapp.generated.resources.call_connected
import yapyap.composeapp.generated.resources.call_deafen
import yapyap.composeapp.generated.resources.call_decline
import yapyap.composeapp.generated.resources.call_in_progress
import yapyap.composeapp.generated.resources.call_incoming_from
import yapyap.composeapp.generated.resources.call_incoming_title
import yapyap.composeapp.generated.resources.call_join
import yapyap.composeapp.generated.resources.call_join_here
import yapyap.composeapp.generated.resources.call_leave
import yapyap.composeapp.generated.resources.call_mute
import yapyap.composeapp.generated.resources.call_other_device
import yapyap.composeapp.generated.resources.call_start
import yapyap.composeapp.generated.resources.call_undeafen
import yapyap.composeapp.generated.resources.call_unmute
import yapyap.composeapp.generated.resources.call_voice_empty
import yapyap.composeapp.generated.resources.room_unknown_user

private val PARTICIPANT_AVATAR = 48.dp

/**
 * A room's call under its chat header, like Discord's DM call panel: who is in it (with their mute and
 * deafen state) and this device's controls. Shown while the room has a live call, and always in a voice
 * channel, where it is the channel's view of who sits there.
 */
@Composable
fun CallStrip(
    roomId: RoomId,
    call: RoomCall?,
    current: CurrentCall?,
    localId: AccountId?,
    names: Map<AccountId, String>,
    onJoin: () -> Unit,
    onLeave: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val participants = call?.participants.orEmpty()
    val inThisCall = current?.roomId == roomId
    val elsewhere = !inThisCall && participants.any { it.account == localId }
    val status = when {
        inThisCall && participants.all { it.account == localId } -> Res.string.call_calling
        elsewhere -> Res.string.call_other_device
        participants.isEmpty() -> Res.string.call_voice_empty
        else -> Res.string.call_in_progress
    }
    Column(
        modifier.fillMaxWidth().background(colors.bgApp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (participants.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                participants.forEach { ParticipantTile(it, names) }
            }
        }
        BasicText(
            stringResource(status),
            style = yapType.bodySm.copy(color = colors.textSubtle),
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (inThisCall) {
                SelfControls(current.self, onMute, onDeafen)
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.call_leave),
                    onLeave,
                    variant = YapButtonVariant.Danger,
                    compact = true
                )
            } else {
                YapButton(
                    stringResource(if (elsewhere) Res.string.call_join_here else Res.string.call_join),
                    onJoin,
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun ParticipantTile(participant: CallParticipant, names: Map<AccountId, String>) {
    val colors = yapColors
    val name = names[participant.account] ?: stringResource(Res.string.room_unknown_user)
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(72.dp)) {
        Avatar(participant.account, name, size = PARTICIPANT_AVATAR)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (participant.muted) {
                Icon(
                    FontAwesomeIcons.Solid.MicrophoneSlash,
                    stringResource(Res.string.call_unmute),
                    Modifier.size(12.dp),
                    colors.danger
                )
            }
            if (participant.deafened) {
                Icon(
                    FontAwesomeIcons.Solid.Headphones,
                    stringResource(Res.string.call_undeafen),
                    Modifier.size(12.dp),
                    colors.danger
                )
            }
            BasicText(
                name,
                style = yapType.bodyXs.copy(color = colors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
}

/** Mute and deafen toggles; a lit-red icon is on. */
@Composable
private fun SelfControls(self: SelfCallState, onMute: () -> Unit, onDeafen: () -> Unit) {
    val colors = yapColors
    YapIconButton(
        if (self.muted) FontAwesomeIcons.Solid.MicrophoneSlash else FontAwesomeIcons.Solid.Microphone,
        stringResource(if (self.muted) Res.string.call_unmute else Res.string.call_mute),
        onMute,
        tint = if (self.muted) colors.danger else colors.iconDefault,
    )
    YapIconButton(
        FontAwesomeIcons.Solid.Headphones,
        stringResource(if (self.deafened) Res.string.call_undeafen else Res.string.call_deafen),
        onDeafen,
        tint = if (self.deafened) colors.danger else colors.iconDefault,
    )
}

/**
 * The call this device is in, pinned above the user panel like Discord's "Voice Connected" bar: the room,
 * mute and deafen, and hanging up. Clicking the room name opens it.
 */
@Composable
fun CallBar(
    roomTitle: String,
    self: SelfCallState,
    onOpenRoom: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth().background(colors.bgApp).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(
                stringResource(Res.string.call_connected),
                style = yapType.bodySmMedium.copy(color = colors.positive)
            )
            YapButton(
                roomTitle,
                onOpenRoom,
                variant = YapButtonVariant.Ghost,
                compact = true,
                contentPadding = PaddingValues(0.dp),
            )
        }
        SelfControls(self, onMute, onDeafen)
        YapIconButton(
            FontAwesomeIcons.Solid.PhoneSlash,
            stringResource(Res.string.call_leave),
            onLeave,
            tint = colors.danger
        )
    }
}

/**
 * A call ringing on this device (docs/av/design.md §5): accept joins it, decline (or Esc) stops it ringing
 * here only.
 */
@Composable
fun IncomingCallDialog(
    roomTitle: String,
    caller: String,
    callerId: AccountId?,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val colors = yapColors
    ScrimOverlay(onDismiss = onDecline, maxContentWidth = 320.dp, onConfirm = onAccept) {
        YapDialogCard {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (callerId != null) Avatar(callerId, caller, size = 80.dp)
                BasicText(
                    stringResource(Res.string.call_incoming_title),
                    style = yapType.headingMd.copy(color = colors.textStrong),
                    modifier = Modifier.padding(top = 12.dp),
                )
                BasicText(
                    stringResource(Res.string.call_incoming_from, caller),
                    style = yapType.bodySm.copy(color = colors.textSubtle),
                    modifier = Modifier.padding(top = 4.dp),
                )
                BasicText(
                    roomTitle,
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    YapButton(stringResource(Res.string.call_decline), onDecline, variant = YapButtonVariant.Danger)
                    YapButton(stringResource(Res.string.call_accept), onAccept)
                }
            }
        }
    }
}

/** The header's call button: starts the room's call, or joins it when one is live. */
@Composable
fun StartCallButton(onClick: () -> Unit) {
    YapIconButton(FontAwesomeIcons.Solid.Phone, stringResource(Res.string.call_start), onClick, size = 20.dp)
}
