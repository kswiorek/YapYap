package org.yapyap.gui.screens.shell

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_accept
import yapyap.composeapp.generated.resources.call_decline
import yapyap.composeapp.generated.resources.call_incoming_from
import yapyap.composeapp.generated.resources.call_incoming_title

/**
 * A call ringing on this device (docs/av/design.md §5): accept joins it, decline (or Esc) stops it ringing
 * here only. The caller's avatar pulses while it rings.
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
                if (callerId != null) {
                    Box(Modifier.padding(top = 8.dp).ringPulse(colors.statusOnline)) {
                        Avatar(callerId, caller, size = 88.dp)
                    }
                }
                BasicText(
                    stringResource(Res.string.call_incoming_title),
                    style = yapType.headingMd.copy(color = colors.textStrong),
                    modifier = Modifier.padding(top = 20.dp),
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
                Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                    LabelledControl(stringResource(Res.string.call_decline)) {
                        CallControl(
                            FontAwesomeIcons.Solid.PhoneSlash,
                            stringResource(Res.string.call_decline),
                            onDecline,
                            CallControlStyle.Danger,
                            size = 52.dp,
                        )
                    }
                    LabelledControl(stringResource(Res.string.call_accept)) {
                        CallControl(
                            FontAwesomeIcons.Solid.Phone,
                            stringResource(Res.string.call_accept),
                            onAccept,
                            CallControlStyle.Positive,
                            size = 52.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LabelledControl(label: String, control: @Composable () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        control()
        BasicText(
            label,
            style = yapType.bodyXs.copy(color = yapColors.textSubtle),
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** Rings of [color] spreading out from behind the content and fading, over and over, like a phone ringing. */
@Composable
private fun Modifier.ringPulse(color: Color): Modifier {
    val transition = rememberInfiniteTransition()
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
    )
    return drawBehind {
        val base = size.minDimension / 2
        for (offset in listOf(0f, 0.5f)) {
            val p = (progress + offset) % 1f
            drawCircle(color.copy(alpha = 0.35f * (1f - p)), radius = base * (1f + 0.45f * p))
        }
    }
}
