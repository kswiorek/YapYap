package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_account_id
import yapyap.composeapp.generated.resources.settings_display_name
import yapyap.composeapp.generated.resources.settings_nav_account
import yapyap.composeapp.generated.resources.settings_network_role
import yapyap.composeapp.generated.resources.settings_no_account
import yapyap.composeapp.generated.resources.settings_recovery_key
import yapyap.composeapp.generated.resources.settings_recovery_note
import yapyap.composeapp.generated.resources.settings_status

private const val ACCOUNT_ID_PREVIEW_CHARS = 20

@Composable
fun AccountPane(runtime: OrchestratorRuntime) {
    val local by runtime.identity.localAccount.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_account))
    val account = local
    if (account == null) {
        BasicText(
            stringResource(Res.string.settings_no_account),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
        )
        return
    }
    LabelValueRow(stringResource(Res.string.settings_display_name), account.displayName)
    LabelValueRow(
        stringResource(Res.string.settings_account_id),
        account.accountId.id.take(ACCOUNT_ID_PREVIEW_CHARS) + "…",
        selectable = true,
    )
    LabelValueRow(stringResource(Res.string.settings_network_role), roleLabel(account.role))
    LabelValueRow(stringResource(Res.string.settings_status), statusLabel(account.status))
    LabelValueRow(stringResource(Res.string.settings_recovery_key), stringResource(Res.string.settings_recovery_note))
}

/** A label on the left and its value on the right; a [selectable] value can be copied by selection. */
@Composable
fun LabelValueRow(label: String, value: String, selectable: Boolean = false) {
    val colors = yapColors
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(
            label,
            style = yapType.bodySmMedium.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(12.dp))
        val valueText = @Composable {
            BasicText(
                value,
                style = (if (selectable) yapType.bodyXs else yapType.bodySm)
                    .copy(color = if (selectable) colors.textMuted else colors.textSubtle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selectable) SelectionContainer { valueText() } else valueText()
    }
}
