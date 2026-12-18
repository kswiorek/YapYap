package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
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
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapCopyField
import org.yapyap.gui.components.YapDialogFrame
import org.yapyap.gui.screens.setup.copyToClipboard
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
import yapyap.composeapp.generated.resources.invite_syncing
import yapyap.composeapp.generated.resources.invite_title
import yapyap.composeapp.generated.resources.invite_waiting

private val QR_SLOT_SIZE = 280.dp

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
    val compact = LocalWidthClass.current == WidthClass.Compact
    var copied by remember(inviteCode) { mutableStateOf(false) }
    val copyInvite = {
        copyToClipboard(inviteCode)
        copied = true
        onCopied()
    }
    // Explicit buttons only: Done merely hides (the banner reopens), so neither
    // scrim-click nor Esc dismisses.
    YapDialogFrame(
        title = stringResource(Res.string.invite_title),
        onDismiss = null,
        maxContentWidth = WIDE_DIALOG_WIDTH,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            BasicText(
                stringResource(Res.string.invite_body),
                style = yapType.bodySm.copy(color = colors.textSubtle),
                modifier = Modifier.fillMaxWidth(),
            )
            // The invite text as a QR code; QR codes are scanned on white in either theme. The slot shrinks below
            // 280 dp when the window is narrow (150 % interface zoom), keeping the square code in view.
            Box(
                Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp)
                    .widthIn(max = QR_SLOT_SIZE).fillMaxWidth().aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White),
            ) {
                InviteQr(inviteCode, Modifier.fillMaxSize())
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
            // The code is a one-line masked copy field on every window size: tapping it (or Copy invite) puts the full
            // code on the clipboard without displaying it or letting the dialog grow with the code's length.
            YapCopyField(
                copied = copied,
                copyLabel = stringResource(Res.string.invite_copy),
                onCopy = copyInvite,
                modifier = Modifier.padding(top = 12.dp),
            )
            if (compact) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (newcomerState.inProgress) {
                        YapButton(
                            stringResource(Res.string.invite_cancel_onboarding),
                            onClick = onCancelOnboarding,
                            variant = YapButtonVariant.Danger,
                            icon = FontAwesomeIcons.Solid.Ban,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    YapButton(
                        stringResource(if (copied) Res.string.invite_copied else Res.string.invite_copy),
                        onClick = copyInvite,
                        variant = YapButtonVariant.Secondary,
                        icon = FontAwesomeIcons.Solid.Copy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    YapButton(
                        stringResource(Res.string.common_done),
                        onClick = onDismiss,
                        icon = FontAwesomeIcons.Solid.Check,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(top = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (newcomerState.inProgress) {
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
                        onClick = copyInvite,
                        variant = YapButtonVariant.Secondary,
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
}
