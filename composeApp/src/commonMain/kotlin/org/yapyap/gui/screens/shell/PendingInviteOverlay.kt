package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Copy
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.OnboardingState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_done
import yapyap.composeapp.generated.resources.invite_body
import yapyap.composeapp.generated.resources.invite_cancel_onboarding
import yapyap.composeapp.generated.resources.invite_copied
import yapyap.composeapp.generated.resources.invite_copy
import yapyap.composeapp.generated.resources.invite_not_published
import yapyap.composeapp.generated.resources.invite_qr_soon
import yapyap.composeapp.generated.resources.invite_syncing
import yapyap.composeapp.generated.resources.invite_title
import yapyap.composeapp.generated.resources.invite_waiting

private val INVITE_MAX_WIDTH = 480.dp
private val QR_SLOT_SIZE = 240.dp

/** The join invite of a newcomer or added device: code, progress hint, and the cancel/copy/done actions. */
@Composable
fun PendingInviteOverlay(
    inviteCode: String,
    newcomerState: OnboardingState,
    addressPublished: Boolean,
    onCancelOnboarding: () -> Unit,
    onDismiss: () -> Unit,
    onCopied: () -> Unit,
) {
    val colors = yapColors
    var copied by remember(inviteCode) { mutableStateOf(false) }
    // Explicit buttons only: Done merely hides (the banner reopens), so neither
    // scrim-click nor Esc dismisses.
    ScrimOverlay(onDismiss = null, maxContentWidth = INVITE_MAX_WIDTH) {
        YapDialogCard {
            BasicText(
                stringResource(Res.string.invite_title),
                style = yapType.headingXl.copy(color = colors.textStrong),
                modifier = Modifier.fillMaxWidth(),
            )
            BasicText(
                stringResource(Res.string.invite_body),
                style = yapType.bodySm.copy(color = colors.textSubtle),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            // Placeholder for the QR code of the same bytes; QR codes are scanned on white in either theme.
            Box(
                Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp).size(QR_SLOT_SIZE)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SoonChip()
                    BasicText(
                        stringResource(Res.string.invite_qr_soon),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            when (newcomerState) {
                OnboardingState.AWAITING_INTRO -> {
                    BasicText(
                        stringResource(Res.string.invite_waiting),
                        style = yapType.bodySmMedium.copy(color = colors.info),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    if (!addressPublished) {
                        BasicText(
                            stringResource(Res.string.invite_not_published),
                            style = yapType.bodyXs.copy(color = colors.textMuted),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                OnboardingState.SYNCING -> BasicText(
                    stringResource(Res.string.invite_syncing),
                    style = yapType.bodySmMedium.copy(color = colors.positive),
                    modifier = Modifier.padding(top = 8.dp),
                )

                OnboardingState.IDLE,
                OnboardingState.REQUEST_SENT,
                OnboardingState.REQUEST_DELIVERED,
                OnboardingState.COMPLETE,
                OnboardingState.TIMED_OUT,
                    -> Unit
            }
            SelectionContainer(Modifier.padding(top = 12.dp)) {
                BasicText(
                    inviteCode,
                    style = yapType.bodyXs.copy(color = colors.textSubtle),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.bgApp, RoundedCornerShape(YapRadius.sm))
                        .padding(12.dp),
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                if (newcomerState.isCancellable()) {
                    YapButton(
                        stringResource(Res.string.invite_cancel_onboarding),
                        onClick = onCancelOnboarding,
                        variant = YapButtonVariant.Danger,
                        icon = FontAwesomeIcons.Solid.Ban,
                    )
                }
                Spacer(Modifier.weight(1f))
                YapButton(
                    stringResource(if (copied) Res.string.invite_copied else Res.string.invite_copy),
                    onClick = {
                        copyToClipboard(inviteCode)
                        copied = true
                        onCopied()
                    },
                    variant = YapButtonVariant.Secondary,
                    modifier = Modifier.padding(end = 8.dp),
                    icon = FontAwesomeIcons.Solid.Copy,
                )
                YapButton(
                    stringResource(Res.string.common_done),
                    onClick = onDismiss,
                    icon = FontAwesomeIcons.Solid.Check,
                )
            }
        }
    }
}

private fun OnboardingState.isCancellable(): Boolean = when (this) {
    OnboardingState.AWAITING_INTRO,
    OnboardingState.REQUEST_SENT,
    OnboardingState.REQUEST_DELIVERED,
    OnboardingState.SYNCING,
        -> true

    OnboardingState.IDLE,
    OnboardingState.COMPLETE,
    OnboardingState.TIMED_OUT,
        -> false
}
