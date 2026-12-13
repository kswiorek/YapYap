package org.yapyap.gui.screens.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowRight
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Copy
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_continue
import yapyap.composeapp.generated.resources.invite_copied
import yapyap.composeapp.generated.resources.recovery_body
import yapyap.composeapp.generated.resources.recovery_copy
import yapyap.composeapp.generated.resources.recovery_title
import yapyap.composeapp.generated.resources.setup_stored
import yapyap.composeapp.generated.resources.setup_stored_done

/**
 * W4 — recovery key modal. Shown once after account-founding setup (genesis,
 * new account); explicit ack, no dismiss: the key is unrecoverable otherwise.
 * Rendered at App root so it survives the SetupScreen → MainShell navigation
 * (the orchestrator is already Running when the setup result arrives).
 */
@Composable
fun RecoveryKeyModal(
    recoveryKey: String,
    onAcknowledge: () -> Unit,
    modifier: Modifier = Modifier,
    onCopied: () -> Unit = {},
) {
    val colors = yapColors
    var ack by remember(recoveryKey) { mutableStateOf(false) }
    var copied by remember(recoveryKey) { mutableStateOf(false) }
    ScrimOverlay(onDismiss = null, modifier = modifier, maxContentWidth = 602.dp) {
        YapDialogCard(Modifier.verticalScroll(rememberScrollState())) {
            BasicText(
                stringResource(Res.string.recovery_title),
                style = yapType.headingXl.copy(color = colors.textStrong),
            )
            BasicText(
                stringResource(Res.string.recovery_body),
                style = yapType.bodySm.copy(color = colors.warning),
                modifier = Modifier.padding(top = 8.dp),
            )
            SelectionContainer(Modifier.padding(top = 12.dp)) {
                BasicText(
                    recoveryKey,
                    style = yapType.bodySm.copy(color = colors.textDefault),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.bgApp, RoundedCornerShape(YapRadius.sm))
                        .padding(12.dp),
                )
            }
            // Wraps on a phone-width screen; the spacer keeps Continue apart from the others on one line.
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                YapButton(
                    if (ack) stringResource(Res.string.setup_stored_done) else stringResource(Res.string.setup_stored),
                    onClick = { ack = !ack },
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Check,
                )
                YapButton(
                    if (copied) stringResource(Res.string.invite_copied) else stringResource(Res.string.recovery_copy),
                    onClick = {
                        copyToClipboard(recoveryKey)
                        copied = true
                        onCopied()
                    },
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Copy,
                )
                Spacer(Modifier.weight(1f))
                YapButton(
                    stringResource(Res.string.common_continue),
                    onClick = onAcknowledge,
                    enabled = ack,
                    icon = FontAwesomeIcons.Solid.ArrowRight,
                )
            }
        }
    }
}
