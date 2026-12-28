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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.AccountSettingsController
import org.yapyap.gui.state.DEFAULT_REQUEST_COOLDOWN_DAYS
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
import yapyap.composeapp.generated.resources.settings_request_cooldown
import yapyap.composeapp.generated.resources.settings_request_cooldown_days
import yapyap.composeapp.generated.resources.settings_request_cooldown_desc
import yapyap.composeapp.generated.resources.settings_request_cooldown_none
import yapyap.composeapp.generated.resources.settings_status

private const val ACCOUNT_ID_PREVIEW_CHARS = 20

@Composable
fun AccountPane(session: YapSession, runtime: OrchestratorRuntime) {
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
    if (!LocalReadOnly.current) RequestCooldownRow(session, runtime)
}

private val REQUEST_COOLDOWNS = listOf(0, 7, 30, 90)

@Composable
private fun RequestCooldownRow(session: YapSession, runtime: OrchestratorRuntime) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) {
        AccountSettingsController(scope, runtime.accountSettings) { text, kind -> session.showToast(text, kind) }
    }
    val settings by controller.settings.collectAsState()
    val current = settings?.let { it.friendRequestCooldownDays ?: DEFAULT_REQUEST_COOLDOWN_DAYS } ?: return
    SettingsRow(
        stringResource(Res.string.settings_request_cooldown),
        stringResource(Res.string.settings_request_cooldown_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            // One set in an older version may be none of the usual ones.
            options = (REQUEST_COOLDOWNS + current).distinct().sorted().map { days ->
                val label = if (days == 0) {
                    stringResource(Res.string.settings_request_cooldown_none)
                } else {
                    pluralStringResource(Res.plurals.settings_request_cooldown_days, days, days)
                }
                label to days
            },
            selected = current,
            onSelect = controller::setFriendRequestCooldown,
        )
    }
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
